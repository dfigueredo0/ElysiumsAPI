package studio.elysium.api.render.sky;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import net.minecraft.client.Minecraft;
import org.joml.Vector3f;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.post.DUGpuTrash;

/**
 * P3-2 atmosphere LUT set (Hillaire 2020, the Unreal formulation — see the vault's
 * [[Atmospheric Scattering]]): transmittance (256x64, Bruneton parameterization), multi-scatter
 * (32x32, the geometric-series closed form that makes every parameter a live slider), and the
 * per-frame sky-view LUT (192x108 lat/long, horizon-pinned latitude warp). One system feeding
 * sky now and — later slices — aerial perspective, cloud lighting and god rays.
 *
 * <p>All three generate in fragment passes (GL 4.1 floor — no compute). Transmittance and
 * multi-scatter rebuild only when a parameter changes; the sky-view LUT rebuilds every frame
 * (sun moves, camera altitude changes) at ~20k texels x 40 steps — trivially cheap.</p>
 *
 * <p>Units are kilometres; the sun's top-of-atmosphere illuminance is 1, and {@link #exposure}
 * scales the result into the scene's range (auto-exposure is roadmap 3.4). Earth defaults are
 * the literature values (RGB point samples at 680/550/440 nm). Fail-soft: any failure trips a
 * latch and the atmosphere sky layer simply stops drawing.</p>
 */
public final class DUAtmosphereLuts {

    private DUAtmosphereLuts() {}

    // --- Parameters (public statics: preset round-trip + ImGui). Editing any requires
    // markDirty(); the panel's sliders call it. ---
    /** Ground / atmosphere-top radius, km. */
    public static float groundRadiusKm = 6360.0F;
    public static float topRadiusKm = 6460.0F;
    /** Rayleigh scattering /km at 680/550/440 nm and its density scale height (km). */
    public static float[] rayleighScatter = { 5.802e-3F, 13.558e-3F, 33.1e-3F };
    public static float rayleighHeightKm = 8.0F;
    /** Mie scattering + absorption /km, scale height (km), Cornette-Shanks phase g. */
    public static float mieScatter = 3.996e-3F;
    public static float mieAbsorb = 4.4e-3F;
    public static float mieHeightKm = 1.2F;
    public static float mieG = 0.8F;
    /** Ozone absorption /km (absorbs, never scatters — shapes sunset color) + tent profile. */
    public static float[] ozoneAbsorb = { 0.650e-3F, 1.881e-3F, 0.085e-3F };
    public static float ozoneCenterKm = 25.0F;
    public static float ozoneHalfWidthKm = 15.0F;
    /** Overall density multiplier (thin/thick atmosphere without retuning coefficients). */
    public static float densityScale = 1.0F;
    /** Radiance -> scene scale (sun illuminance is 1 in the LUTs). */
    public static float exposure = 20.0F;
    /** World blocks -> km for the camera altitude (1 block = 1 m), anchored at sea level y=63. */
    public static float blocksToKm = 0.001F;
    /** Aerial perspective (slice 2). kmPerBlock is deliberately ~10x real scale — at true MC
     *  distances (render distance ~0.5 km) a clear atmosphere shows no visible haze. */
    public static boolean apEnabled = true;
    public static float apMaxKm = 8.0F;
    public static float apKmPerBlock = 0.01F;

    private static final int TRANS_W = 256;
    private static final int TRANS_H = 64;
    private static final int MS_SIZE = 32;
    private static final int SKYVIEW_W = 192;
    private static final int SKYVIEW_H = 108;
    /** AP froxel volume flattened to a 2D atlas: 32 depth tiles of 32x32, laid out horizontally
     *  (GL 4.1 floor — one fragment pass, no 3D texture / layered FBO plumbing). */
    private static final int AP_W = 1024;
    private static final int AP_H = 32;

    private static final int GL_TEXTURE_2D = 3553;
    private static final int GL_RGBA16F = 0x881A;
    private static final int GL_RGBA = 6408;
    private static final int GL_FLOAT = 5126;

    private static final int UBO_SIZE = 96;   // 6 x vec4 std140

    private static boolean dirty = true;
    private static boolean failed = false;
    private static boolean warnedOnce = false;
    private static float lastCamR = 6360.02F;

    private static Lut trans;
    private static Lut multiScatter;
    private static Lut skyView;
    private static Lut aerial;
    private static GpuBuffer ubo;
    private static ByteBuffer cpu;

    /** Re-generate the static LUTs on the next frame (call after editing any parameter). */
    public static void markDirty() {
        dirty = true;
    }

    /** The sun's transmittance through the atmosphere at the camera, refreshed each
     *  {@link #prepare}; (1,1,1) while the LUT system is off/failed. CPU-side consumers (sun
     *  disc, god rays) multiply their sun color by this — white at noon, deep red at sunset,
     *  black once the sun is under the horizon. */
    public static final Vector3f sunTransmittance = new Vector3f(1.0F);

    /**
     * CPU mirror of the transmittance march — KEEP IN SYNC with {@code du_media} +
     * {@code du_atmo_transmittance.fsh} (medium model and step scheme). Exists so CPU-side sun
     * colors need no GPU readback. 40 steps, once per frame.
     */
    private static Vector3f transmittanceCpu(float camR, float mu, Vector3f out) {
        float rg = groundRadiusKm;
        float rt = topRadiusKm;
        // Ray-sphere (same as du_raySphere): ground hit -> the planet shadows the sun entirely.
        float b = camR * mu;
        float discG = b * b - (camR * camR - rg * rg);
        if (discG >= 0.0F && (-b - (float) Math.sqrt(discG) >= 0.0F || -b + (float) Math.sqrt(discG) >= 0.0F)) {
            return out.set(0.0F);
        }
        float discT = b * b - (camR * camR - rt * rt);
        float sq = (float) Math.sqrt(Math.max(0.0F, discT));
        float tMax = -b + sq;                       // camera is inside the atmosphere
        float d = densityScale;
        float odR = 0.0F;
        float odMO = 0.0F;                          // Mie + per-channel-free part
        float odO = 0.0F;
        float dt = tMax / 40.0F;
        for (int i = 0; i < 40; i++) {
            float t = (i + 0.5F) * dt;
            float rTt = (float) Math.sqrt(camR * camR + t * t + 2.0F * camR * t * mu);
            float h = rTt - rg;
            odR += (float) Math.exp(-h / rayleighHeightKm) * dt;
            odMO += (float) Math.exp(-h / mieHeightKm) * dt;
            odO += Math.max(0.0F, 1.0F - Math.abs(h - ozoneCenterKm) / ozoneHalfWidthKm) * dt;
        }
        float mie = (mieScatter + mieAbsorb) * d * odMO;
        return out.set(
                (float) Math.exp(-(rayleighScatter[0] * d * odR + mie + ozoneAbsorb[0] * d * odO)),
                (float) Math.exp(-(rayleighScatter[1] * d * odR + mie + ozoneAbsorb[1] * d * odO)),
                (float) Math.exp(-(rayleighScatter[2] * d * odR + mie + ozoneAbsorb[2] * d * odO)));
    }

    public static boolean ready() {
        return !failed && skyView != null;
    }

    public static GpuTextureView transmittanceView() {
        return trans == null ? null : trans.view;
    }

    public static GpuTextureView multiScatterView() {
        return multiScatter == null ? null : multiScatter.view;
    }

    public static GpuTextureView skyViewView() {
        return skyView == null ? null : skyView.view;
    }

    public static GpuTextureView aerialView() {
        return aerial == null ? null : aerial.view;
    }

    public static GpuBufferSlice uboSlice() {
        return ubo.slice(0, UBO_SIZE);
    }

    /**
     * Per-frame LUT prep: upload the parameter UBO (camera radius moves every frame), rebuild
     * the static LUTs if a parameter changed, then rebuild the sky-view LUT. Call once per frame
     * before the sky draws (the sky renderer's encoder scope). Fail-soft: trips the latch.
     */
    public static void prepare(CommandEncoder encoder, Vector3f sunDir) {
        if (failed) {
            return;
        }
        try {
            refreshDimension();
            ensureTargets();
            uploadUbo(sunDir);
            transmittanceCpu(lastCamR, Math.clamp(sunDir.y, -1.0F, 1.0F), sunTransmittance);
            if (dirty) {
                dirty = false;
                runLutPass(encoder, "DU atmo transmittance", trans, DUSkyPipelines.ATMO_TRANSMITTANCE, null, null);
                runLutPass(encoder, "DU atmo multiscatter", multiScatter, DUSkyPipelines.ATMO_MULTISCATTER, trans, null);
            }
            runLutPass(encoder, "DU atmo skyview", skyView, DUSkyPipelines.ATMO_SKYVIEW, trans, multiScatter);
            if (apEnabled) {
                // Needs the frame's ray-reconstruction matrix — DUSkyView is uploaded just
                // before this hook runs (see DUSkyRenderer).
                try (RenderPass pass = encoder.createRenderPass(
                        () -> "DU atmo aerial", aerial.view, OptionalInt.empty(), null, OptionalDouble.empty())) {
                    pass.setPipeline(DUSkyPipelines.ATMO_AERIAL);
                    pass.setUniform("DUAtmo", uboSlice());
                    pass.setUniform("DUSkyView", DUSkyData.viewSlice());
                    var clamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
                    pass.bindTexture("TransSampler", trans.view, clamp);
                    pass.bindTexture("MsSampler", multiScatter.view, clamp);
                    pass.draw(0, 3);
                }
            }
        } catch (Throwable t) {
            failed = true;
            sunTransmittance.set(1.0F);   // CPU consumers fall back to their untinted colors
            if (!warnedOnce) {
                warnedOnce = true;
                ElysiumAPI.LOGGER.warn("[Elysium's API] Atmosphere LUT generation failed; "
                        + "physical sky disabled (sky layer stops drawing).", t);
            }
        }
    }

    private static net.minecraft.resources.Identifier lastDim = null;

    /**
     * Per-dimension atmosphere (the {@link studio.elysium.api.planet.PlanetDef#surface()}
     * reserved hook — DUAtmosphereTint's successor, now driving the physical atmosphere instead
     * of a grade tint). A planet whose surface maps to the current dimension pushes its
     * {@code AtmosphereDef} into the LUT parameters: density scales the whole medium, the
     * Rayleigh coefficients are the authored tint normalized to Earth's peak magnitude.
     * Unmapped dimensions (everything today — surface() has no authoring path yet) change
     * nothing, so user-tuned parameters survive. Ceiling: leaving a mapped dimension keeps its
     * atmosphere until a preset reload; acceptable while the hook is future-facing.
     */
    private static void refreshDimension() {
        var mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        var dim = mc.level.dimension().identifier();
        if (dim.equals(lastDim)) {
            return;
        }
        lastDim = dim;
        for (var planet : studio.elysium.api.planet.PlanetRegistry.all()) {
            if (planet.surface().isPresent() && planet.surface().get().equals(dim)) {
                var atmo = planet.atmosphere();
                densityScale = Math.max(0.0F, atmo.density() * atmo.densityFactor());
                Vector3f s = atmo.scatterCoefficients();
                float peak = Math.max(1.0e-6F, Math.max(s.x, Math.max(s.y, s.z)));
                float earthPeak = 33.1e-3F;
                rayleighScatter[0] = s.x / peak * earthPeak;
                rayleighScatter[1] = s.y / peak * earthPeak;
                rayleighScatter[2] = s.z / peak * earthPeak;
                markDirty();
                return;
            }
        }
    }

    private static void runLutPass(CommandEncoder encoder, String label, Lut target,
                                   com.mojang.blaze3d.pipeline.RenderPipeline pipeline,
                                   Lut transIn, Lut msIn) {
        try (RenderPass pass = encoder.createRenderPass(
                () -> label, target.view, OptionalInt.empty(), null, OptionalDouble.empty())) {
            pass.setPipeline(pipeline);
            pass.setUniform("DUAtmo", uboSlice());
            var clamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            if (transIn != null) {
                pass.bindTexture("TransSampler", transIn.view, clamp);
            }
            if (msIn != null) {
                pass.bindTexture("MsSampler", msIn.view, clamp);
            }
            pass.draw(0, 3);
        }
    }

    private static void uploadUbo(Vector3f sunDir) {
        if (ubo == null) {
            ubo = RenderSystem.getDevice().createBuffer(() -> "DU atmo params",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, UBO_SIZE);
            cpu = ByteBuffer.allocateDirect(UBO_SIZE).order(ByteOrder.nativeOrder());
        }
        float d = densityScale;
        double camY = Minecraft.getInstance().gameRenderer.getMainCamera().position().y;
        // Camera never below 20 m of "air" so the horizon math stays sane in caves/void.
        float camR = groundRadiusKm + Math.max(0.02F, (float) ((camY - 63.0) * blocksToKm));
        lastCamR = camR;
        cpu.clear();
        cpu.putFloat(rayleighScatter[0] * d).putFloat(rayleighScatter[1] * d)
                .putFloat(rayleighScatter[2] * d).putFloat(rayleighHeightKm);
        cpu.putFloat(mieScatter * d).putFloat(mieAbsorb * d).putFloat(mieHeightKm).putFloat(mieG);
        cpu.putFloat(ozoneAbsorb[0] * d).putFloat(ozoneAbsorb[1] * d)
                .putFloat(ozoneAbsorb[2] * d).putFloat(ozoneCenterKm);
        cpu.putFloat(groundRadiusKm).putFloat(topRadiusKm).putFloat(camR).putFloat(ozoneHalfWidthKm);
        cpu.putFloat(sunDir.x).putFloat(sunDir.y).putFloat(sunDir.z).putFloat(exposure);
        cpu.putFloat(apMaxKm).putFloat(apKmPerBlock).putFloat(0.0F).putFloat(0.0F);
        cpu.flip();
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(ubo.slice(0, UBO_SIZE), cpu);
    }

    private static void ensureTargets() {
        if (trans == null) {
            trans = new Lut("DU atmo transmittance", TRANS_W, TRANS_H);
        }
        if (multiScatter == null) {
            multiScatter = new Lut("DU atmo multiscatter", MS_SIZE, MS_SIZE);
        }
        if (skyView == null) {
            skyView = new Lut("DU atmo skyview", SKYVIEW_W, SKYVIEW_H);
        }
        if (aerial == null) {
            aerial = new Lut("DU atmo aerial", AP_W, AP_H);
        }
    }

    public static void close() {
        if (trans != null) {
            trans.close();
            trans = null;
        }
        if (multiScatter != null) {
            multiScatter.close();
            multiScatter = null;
        }
        if (skyView != null) {
            skyView.close();
            skyView = null;
        }
        if (aerial != null) {
            aerial.close();
            aerial = null;
        }
        if (ubo != null) {
            ubo.close();
            ubo = null;
        }
        dirty = true;
        failed = false;
        sunTransmittance.set(1.0F);
    }

    /** Fixed-size RGBA16F render target via the storage-reformat trick (DUHdrTarget pattern —
     *  blaze3d has no float formats; create RGBA8, re-specify the storage raw). */
    private static final class Lut {
        final GpuTexture texture;
        final GpuTextureView view;

        Lut(String label, int w, int h) {
            var device = RenderSystem.getDevice();
            texture = device.createTexture(() -> label,
                    GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING
                            | GpuTexture.USAGE_COPY_DST,
                    TextureFormat.RGBA8, w, h, 1, 1);
            int glId = ((GlTexture) texture).glId();
            GlStateManager._bindTexture(glId);
            GlStateManager._texImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GL_RGBA, GL_FLOAT,
                    (ByteBuffer) null);
            GlStateManager._bindTexture(0);
            view = device.createTextureView(texture);
        }

        void close() {
            DUGpuTrash.retire(texture, view);
        }
    }
}
