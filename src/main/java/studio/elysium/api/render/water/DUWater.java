package studio.elysium.api.render.water;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL33C;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.core.DUFrameData;
import studio.elysium.api.render.core.DUSsrData;
import studio.elysium.api.render.core.DUWaterData;
import studio.elysium.api.render.post.DUNormalBuffer;

/**
 * Depth-aware water — the CPU/orchestration half. The shading itself is injected straight into
 * Sodium's translucent terrain fragment shader ({@code mixin/sodium/SodiumShaderLoaderMixin}); this class
 * feeds that injected code everything it can't get from the terrain pass on its own:
 *
 * <ul>
 *   <li><b>An opaque-depth snapshot</b> — you cannot sample the depth attachment you're rendering into,
 *       so {@link #captureOpaqueDepth()} copies the main depth texture into our own {@link #depthCopy}
 *       just before the translucent terrain pass draws (at Sodium's {@code begin} HEAD). The water
 *       fragment reads it to recover the geometry behind the surface.</li>
 *   <li><b>Per-frame camera data</b> — {@link #onAfterSky} captures {@code invProj}, the world→view
 *       rotation, the view-space sun direction, and time (early in the frame, where the modelview is the
 *       camera rotation), then {@link #bindWaterUniforms()} pushes them as plain GL uniforms onto
 *       Sodium's program at {@code begin} TAIL.</li>
 *   <li><b>The water sprite's atlas-UV bounds</b> — how the injected shader tells a water fragment from
 *       any other translucent terrain (Sodium has no per-fragment material id).</li>
 * </ul>
 *
 * <p>Everything in view space (matching {@code du_ssao}). Reuses the {@code d_WorldPos} varying the
 * geometry-normals inject already adds, so water requires {@link DUNormalBuffer#shaderReady()}.</p>
 *
 * <p>Render-thread only; all GL is raw-GL in the same idiom as {@link DUNormalBuffer}/{@code
 * DUEntityNormals}. Fail-soft: a missing texture, a failed copy, or an absent program disables water
 * without touching Sodium terrain or the rest of the look stack.</p>
 */
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUWater {
    private DUWater() {}

    // Raw GL enums (mirror DUNormalBuffer's local-constant style).
    private static final int GL_TEXTURE_2D = 3553;
    private static final int GL_TEXTURE0 = 0x84C0;
    private static final int GL_CURRENT_PROGRAM = 0x8B8D;
    private static final int GL_NEAREST = 9728;
    private static final int GL_LINEAR = 9729;
    private static final int GL_CLAMP_TO_EDGE = 33071;
    private static final int GL_REPEAT = 10497;
    private static final int GL_TEXTURE_MIN_FILTER = 10241;
    private static final int GL_TEXTURE_MAG_FILTER = 10240;
    private static final int GL_TEXTURE_WRAP_S = 10242;
    private static final int GL_TEXTURE_WRAP_T = 10243;

    private static final int USAGE = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;

    // DU raw-GL unit block: 12-14 shadow maps, 15 foliage mask, 16-19 water, 20 material atlas,
    // 21 sun map. All OUTSIDE GlStateManager's tracked range (0-11) and bound with raw GL — a
    // cached bind on a tracked unit silently no-ops once anything raw-binds that unit behind the
    // cache (the 2026-08-11 foliage-sway bug; the old water COLOR_UNIT=9 also collided outright
    // with the material atlas → the atlas-on/off water-transparency bug). GL 3.3 guarantees
    // MAX_COMBINED_TEXTURE_IMAGE_UNITS >= 48, so units 16+ are safe targets.
    /** Texture unit our opaque-depth copy is bound to on the terrain program. */
    private static final int DEPTH_UNIT = 16;
    /** Texture unit the Stage 3 ripple-sim field is bound to on the terrain program. */
    private static final int RIPPLE_UNIT = 17;
    /** Texture unit the baked noise pack (detail-normal RG source) is bound to on the terrain program. */
    private static final int PACK_UNIT = 18;
    /** Texture unit the opaque-color snapshot (refraction source) is bound to on the terrain program. */
    private static final int COLOR_UNIT = 19;

    /** Last noise-pack GL id we forced REPEAT/LINEAR params on (texture reload recreates the texture). */
    private static int packParamsId;

    // Per-frame camera data captured at AfterSky (matrices are rotation-only / projection there, valid for
    // the whole frame). Column-major float arrays ready for glUniformMatrix*.
    private static final Matrix4f INV_PROJ = new Matrix4f();
    private static final Matrix3f WORLD_TO_VIEW = new Matrix3f();
    private static final Vector3f SUN_TMP = new Vector3f();
    private static final float[] invProj = new float[16];
    private static final float[] normalToView = new float[9];
    private static final Vector3f sunVS = new Vector3f();
    private static float time;

    /** The wave clock bound as {@code du_Time} this frame (P3-1 velocity stashes it as "previous"). */
    public static float currentWaveTime() {
        return time;
    }
    private static boolean matricesReady = false;

    /** Set true once {@link #captureOpaqueDepth()} succeeds this frame; reset each frame at AfterSky. */
    private static boolean depthReadyThisFrame = false;

    // Water sprite atlas-UV bounds (u0,v0,u1,v1), fetched lazily once the block atlas is stitched.
    private static float[] stillUV = null;
    private static float[] flowUV = null;

    // Opaque-depth copy target (DEPTH32, same as the main target's depth so copyTextureToTexture matches).
    private static GpuTexture depthCopy;
    private static GpuTextureView depthCopyView;
    private static int depthCopyGlId = 0;

    /** Set true once {@link #captureOpaqueColor()} succeeds this frame (refraction source). */
    private static boolean colorReadyThisFrame = false;
    private static GpuTexture colorCopy;
    private static GpuTextureView colorCopyView;
    private static int colorCopyGlId = 0;
    private static int cw = -1;
    private static int ch = -1;
    private static int dw = -1;
    private static int dh = -1;

    private static volatile boolean fshReady = false;
    private static volatile boolean failed = false;

    /** Called by the loader mixin when the water override is appended to Sodium's terrain fsh. */
    public static void markFshReady() {
        fshReady = true;
    }

    /** Disable water (fail-soft), logging once. Terrain + the look stack are unaffected. */
    public static void markFailed(String detail) {
        if (!failed) {
            failed = true;
            ElysiumAPI.LOGGER.warn("[Elysium's API] Water material disabled ({}); Sodium terrain and the "
                    + "look stack are unaffected.", detail);
        }
    }

    /**
     * Whether the injected water shader is present and usable. Needs the water override (fsh) AND the
     * geometry-normals inject (it supplies the {@code d_WorldPos} varying the water code reuses).
     */
    public static boolean shaderReady() {
        return fshReady && !failed && DUNormalBuffer.shaderReady();
    }

    /**
     * Whether the camera eye is in water right now — a <b>live</b> read (not a per-frame capture),
     * because the sky stage ({@code AfterSky}) doesn't fire while submerged, so a flag captured there
     * would stay stale-false underwater. {@code getFluidInCamera()} recomputes from the camera position,
     * so it's valid at any point in the frame. Read by the fsh eye branch (via {@link #bindWaterUniforms})
     * and the look-stack underwater fog pass ({@code DUPostChain}).
     */
    public static boolean isEyeInWater() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null) {
                return false;
            }
            var cam = mc.gameRenderer.getMainCamera();
            if (cam.getFluidInCamera() == FogType.WATER) {
                return true;
            }
            // Gerstner waves displace the surface ABOVE the fluid block, so an eye under a crest is
            // visually in water while the fluid-block check above still says air — leaving the region
            // below the wave silhouette with no water fragment AND no underwater fog (glass-clear
            // seabed). Compare the eye height against the displaced surface instead.
            if (!DUWaterData.enabled || !DUWaterData.wavesEnabled) {
                return false;
            }
            net.minecraft.world.phys.Vec3 eye = cam.position();
            net.minecraft.core.BlockPos pos = net.minecraft.core.BlockPos.containing(eye);
            float surfaceY = Float.NaN;
            var fs = mc.level.getFluidState(pos);
            if (fs.is(net.minecraft.tags.FluidTags.WATER)) {
                surfaceY = pos.getY() + fs.getHeight(mc.level, pos);
            } else {
                net.minecraft.core.BlockPos below = pos.below();
                var fb = mc.level.getFluidState(below);
                if (fb.is(net.minecraft.tags.FluidTags.WATER)) {
                    surfaceY = below.getY() + fb.getHeight(mc.level, below);
                }
            }
            return !Float.isNaN(surfaceY) && eye.y < surfaceY + waveHeightAt(eye.x, eye.z);
        } catch (Throwable t) {
            return false;
        }
    }

    // Wave directions/scales — MUST mirror du_gerstner in SodiumShaderLoaderMixin's vsh inject.
    private static final float[][] WAVE_DIRS = {
            norm(1.0F, 0.30F), norm(-0.70F, 0.70F), norm(0.20F, -1.00F), norm(-0.90F, -0.40F),
            norm(0.55F, 0.83F), norm(-0.25F, -0.95F), norm(0.95F, -0.35F), norm(-0.99F, 0.15F) };
    private static final float[] WAVE_LEN_SCALE = { 1.0F, 0.62F, 0.38F, 0.23F, 0.81F, 0.49F, 0.29F, 0.17F };
    private static final float[] WAVE_AMP_SCALE = { 0.59F, 0.32F, 0.19F, 0.11F, 0.42F, 0.25F, 0.15F, 0.09F };
    /** g in blocks/tick^2 (9.8 m/s^2 / 400; time is ticks) — deep-water dispersion constant. */
    private static final float WAVE_G = 0.0245F;
    private static final float[] WAVE_PHASE = { 0.0F, 1.7F, 3.9F, 5.3F, 0.9F, 2.6F, 4.6F, 5.9F };

    private static float[] norm(float x, float z) {
        float l = (float) Math.sqrt(x * x + z * z);
        return new float[] { x / l, z / l };
    }

    /**
     * Gerstner vertical displacement at world (x, z), matching the vsh inject's {@code du_gerstner}
     * Y term (world-anchored phase: the vsh adds {@code du_CamPos} to the camera-relative position,
     * and {@code time} here is the same value bound as {@code du_Time}). The horizontal Q
     * displacement is ignored — a small height error at high steepness, fine for the eye check.
     */
    public static float waveHeightAt(double x, double z) {
        if (!DUWaterData.wavesEnabled) {
            return 0.0F;
        }
        float h = 0.0F;
        for (int i = 0; i < 8; i++) {
            float len = Math.max(DUWaterData.waveLength * WAVE_LEN_SCALE[i], 0.001F);
            float amp = DUWaterData.waveAmplitude * WAVE_AMP_SCALE[i];
            float w = (float) (2.0 * Math.PI) / len;
            // Deep-water dispersion + per-octave phase: KEEP IN SYNC with the single GLSL
            // bank, TerrainFeatureGlsl.WAVE_BANK (g = 0.0245 blocks/tick^2, phases
            // 0 / 1.7 / 3.9 / 5.3). P3-1 factored the old vsh/fsh copies into that one site;
            // this CPU height mirror is the only other evaluation.
            float phi = DUWaterData.waveSpeed * (float) Math.sqrt(WAVE_G * w);
            float ph = (float) (w * (WAVE_DIRS[i][0] * x + WAVE_DIRS[i][1] * z)) + phi * time
                    + WAVE_PHASE[i];
            h += amp * (float) Math.sin(ph);
        }
        return h;
    }

    /**
     * The opaque-depth snapshot (scene depth <i>without</i> translucent water), for the SSR raymarch's
     * scene hit-test — so reflections test against solid geometry and never self-intersect the water
     * plane. Captured each frame at the translucent pass; null until {@link #captureOpaqueDepth} runs.
     */
    public static GpuTextureView opaqueDepthView() {
        return depthCopyView;
    }

    // ---- per-frame camera capture (early in the frame, before the translucent terrain pass) ----------

    // Captured at AfterSky (above water, same-frame for that frame's translucent bind) AND at AfterLevel
    // (which always fires — even submerged, when AfterSky is skipped — so the matrices stay fresh, at most
    // one frame old, underwater). The eye flag itself is read live (see isEyeInWater), so eye transitions
    // are instant regardless of which stages fired.
    @SubscribeEvent
    public static void onAfterSky(RenderLevelStageEvent.AfterSky event) {
        capture(event.getLevelRenderState().cameraRenderState);
    }

    @SubscribeEvent
    public static void onAfterLevel(RenderLevelStageEvent.AfterLevel event) {
        capture(event.getLevelRenderState().cameraRenderState);
    }

    private static void capture(CameraRenderState cam) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || cam == null) {
            matricesReady = false;
            return;
        }
        try {
            INV_PROJ.set(cam.projectionMatrix).invert().get(invProj);
            WORLD_TO_VIEW.set(cam.viewRotationMatrix);   // world->view rotation
            WORLD_TO_VIEW.get(normalToView);
            SUN_TMP.set(DUFrameData.sunDir);
            WORLD_TO_VIEW.transform(SUN_TMP).normalize();
            sunVS.set(SUN_TMP);
            float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
            time = mc.level.getGameTime() + partial;
            matricesReady = true;
            ensureWaterSprites();
        } catch (Throwable t) {
            matricesReady = false;
        }
    }

    // ---- opaque-depth snapshot (Sodium translucent begin HEAD) ----------------------------------------

    /**
     * Copy the main target's (opaque) depth into {@link #depthCopy} so the water fragment can read the
     * geometry behind the surface. Called just before the translucent terrain pass draws — at that point
     * the depth buffer holds solid/cutout terrain + entities + block entities, but no translucent water yet.
     */
    public static void captureOpaqueDepth() {
        depthReadyThisFrame = false;
        if (!DUWaterData.enabled) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.getMainRenderTarget();
        GpuTexture src = main.getDepthTexture();
        int w = main.width;
        int h = main.height;
        if (src == null || w <= 0 || h <= 0) {
            return;
        }
        try {
            ensureDepthCopy(w, h);
            if (depthCopy == null) {
                return;
            }
            RenderSystem.getDevice().createCommandEncoder()
                    .copyTextureToTexture(src, depthCopy, 0, 0, 0, 0, 0, w, h);
            depthReadyThisFrame = true;
        } catch (Throwable t) {
            markFailed("opaque-depth copy threw: " + t.getClass().getSimpleName());
        }
    }

    /**
     * Copy the main target's (opaque) COLOR into {@link #colorCopy} — the refraction source. Taken
     * at the same call site as the depth snapshot, i.e. BEFORE Sodium's translucent pass: other
     * translucents behind the water (glass, a second water layer, translucent entities) are drawn
     * after this copy and therefore will NOT appear through the refracted surface. That is the
     * standard limitation of the technique; {@code du_RefractEnabled} switches cleanly between
     * this path (correct per-channel absorption + distortion, no translucents behind) and the
     * legacy alpha-blend path.
     */
    public static void captureOpaqueColor() {
        colorReadyThisFrame = false;
        if (!DUWaterData.enabled || !DUWaterData.refractionEnabled) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.getMainRenderTarget();
        GpuTexture src = main.getColorTexture();
        int w = main.width;
        int h = main.height;
        if (src == null || w <= 0 || h <= 0) {
            return;
        }
        try {
            ensureColorCopy(w, h);
            if (colorCopy == null) {
                return;
            }
            RenderSystem.getDevice().createCommandEncoder()
                    .copyTextureToTexture(src, colorCopy, 0, 0, 0, 0, 0, w, h);
            colorReadyThisFrame = true;
        } catch (Throwable t) {
            // Fail-soft: refraction just stays off this frame (legacy blend path renders).
        }
    }

    private static void ensureColorCopy(int width, int height) {
        if (colorCopy != null && cw == width && ch == height) {
            return;
        }
        closeColor();
        var device = RenderSystem.getDevice();
        colorCopy = device.createTexture(() -> "DU water opaque-color", USAGE, TextureFormat.RGBA8, width, height, 1, 1);
        colorCopyGlId = ((GlTexture) colorCopy).glId();
        // Sampled raw; LINEAR so the sub-pixel refraction offset interpolates.
        GlStateManager._bindTexture(colorCopyGlId);
        GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        GlStateManager._bindTexture(0);
        colorCopyView = device.createTextureView(colorCopy);
        cw = width;
        ch = height;
    }

    private static void closeColor() {
        if (colorCopyView != null) {
            colorCopyView.close();
            colorCopyView = null;
        }
        if (colorCopy != null) {
            colorCopy.close();
            colorCopy = null;
        }
        colorCopyGlId = 0;
        cw = -1;
        ch = -1;
    }

    // ---- bind the injected uniforms onto Sodium's program (translucent begin TAIL) --------------------

    /**
     * Push the per-frame camera data, the opaque-depth sampler, the water-sprite bounds, and all material
     * tunables onto Sodium's currently-bound terrain program. {@code du_WaterEnabled} carries the effective
     * gate, so when water is off (or the depth/matrices weren't ready) the injected branch stays inert and
     * never samples the stale depth copy.
     */
    public static void bindWaterUniforms() {
        if (!matricesReady) {
            return;
        }
        int prog = GL11C.glGetInteger(GL_CURRENT_PROGRAM);
        if (prog == 0) {
            return;
        }
        boolean ready = stillUV != null && flowUV != null;
        // Material (fsh) gate: needs the depth snapshot. Wave (vsh) gate: doesn't.
        boolean matEff = DUWaterData.enabled && depthReadyThisFrame && ready;
        boolean waveEff = DUWaterData.enabled && DUWaterData.wavesEnabled && ready;

        // Always bind the depth sampler to its unit + set both gates, even when off (so the gates reliably
        // turn their branches off rather than leaving them reading a stale binding).
        if (depthCopyGlId != 0) {
            // RAW GL on the untracked units (see the unit-block note above the constants).
            org.lwjgl.opengl.GL13C.glActiveTexture(GL_TEXTURE0 + DEPTH_UNIT);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, depthCopyGlId);
            org.lwjgl.opengl.GL13C.glActiveTexture(GL_TEXTURE0);
            GL33C.glBindSampler(DEPTH_UNIT, 0);
        }
        u1i(prog, "du_OpaqueDepth", DEPTH_UNIT);
        u1f(prog, "du_WaterEnabled", matEff ? 1.0F : 0.0F);
        u1f(prog, "du_WaveEnabled", waveEff ? 1.0F : 0.0F);
        // Camera-relative water-surface height (sea level - 0.11 block-top drop): the ice branch's
        // wave-band contrast fade measures distance from this plane. Bound in the always-run section —
        // ice shades even when the water sprites/depth snapshot are unavailable.
        Minecraft duMc = Minecraft.getInstance();
        if (duMc.level != null) {
            u1f(prog, "du_SeaRel", (float) (duMc.level.getSeaLevel() - 0.11
                    - duMc.gameRenderer.getMainCamera().position().y));
        }
        if (!ready) {
            return;
        }

        // Shared by both stages (water-UV gates) + the vsh Gerstner inputs — bound whenever the sprite
        // bounds are known, independent of the depth snapshot, so waves run even on a frame the copy missed.
        u4f(prog, "du_WaterStillUV", stillUV[0], stillUV[1], stillUV[2], stillUV[3]);
        u4f(prog, "du_WaterFlowUV", flowUV[0], flowUV[1], flowUV[2], flowUV[3]);
        u1f(prog, "du_Time", time);
        // Sodium's vertex position / d_WorldPos are camera-relative; the injects add this camera world
        // xz back so the Gerstner + detail-normal phase is world-anchored (not glued to the viewer).
        Vec3 duCam = Minecraft.getInstance().gameRenderer.getMainCamera().position();
        u2f(prog, "du_CamPos", (float) duCam.x, (float) duCam.z);
        u1f(prog, "du_WaveAmplitude", DUWaterData.waveAmplitude);
        u1f(prog, "du_WaveLength", DUWaterData.waveLength);
        u1f(prog, "du_WaveSpeed", DUWaterData.waveSpeed);
        u1f(prog, "du_WaveSteepness", DUWaterData.waveSteepness);

        // Ripple-sim field (own texture unit). Bound in the always-run section because the VERTEX stage
        // samples it for surface displacement, which must not depend on the depth snapshot.
        int rippleGl = DUWaterSim.fieldGlId();
        if (rippleGl != 0) {
            org.lwjgl.opengl.GL13C.glActiveTexture(GL_TEXTURE0 + RIPPLE_UNIT);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, rippleGl);
            org.lwjgl.opengl.GL13C.glActiveTexture(GL_TEXTURE0);
            GL33C.glBindSampler(RIPPLE_UNIT, 0);
        }
        u1i(prog, "du_RippleField", RIPPLE_UNIT);
        u1f(prog, "du_RippleEnabled", (DUWaterData.rippleEnabled && rippleGl != 0) ? 1.0F : 0.0F);
        u1f(prog, "du_RippleExtent", DUWaterSim.EXTENT);
        u1f(prog, "du_RippleTexel", 1.0F / DUWaterSim.FIELD_SIZE);
        u2f(prog, "du_RippleSubTexel", DUWaterSim.subTexelU(), DUWaterSim.subTexelV());
        u1f(prog, "du_RippleNormalStr", DUWaterData.rippleNormalStrength);
        u1f(prog, "du_RippleDisplaceScale", DUWaterData.rippleDisplaceScale);

        if (!matEff) {
            return;
        }

        // Baked noise pack for the detail normal (fsh-only; the gated water branch never samples
        // it when off). Resolved from the texture manager every frame — F3+T recreates the
        // texture, so a cached id would go stale.
        int packGl = noisePackGlId();
        if (packGl != 0) {
            org.lwjgl.opengl.GL13C.glActiveTexture(GL_TEXTURE0 + PACK_UNIT);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, packGl);
            // 26.1 render passes bind GpuSampler OBJECTS per unit and never unbind them; a stale
            // CLAMP sampler on this unit overrides our texture params, and with world-space uv >> 1
            // every tap then clamps to one edge texel — constant normal, flat glossy water. Sampler
            // 0 = texture-object params (REPEAT/LINEAR, forced in noisePackGlId) rule again.
            GL33C.glBindSampler(PACK_UNIT, 0);
            org.lwjgl.opengl.GL13C.glActiveTexture(GL_TEXTURE0);
        }
        u1i(prog, "du_NoisePack", PACK_UNIT);

        // fsh-only material params (need the depth snapshot to be meaningful).
        um4(prog, "du_InvProj", invProj);
        um3(prog, "du_NormalToView", normalToView);
        u3f(prog, "du_SunDirVS", sunVS.x, sunVS.y, sunVS.z);
        u1f(prog, "du_EyeInWater", isEyeInWater() ? 1.0F : 0.0F);
        u1f(prog, "du_SsrEnabled", DUSsrData.enabled ? 1.0F : 0.0F);   // gates the SSR gbuf write
        u3f(prog, "du_UnderColor", DUWaterData.underColor.x, DUWaterData.underColor.y, DUWaterData.underColor.z);
        u1f(prog, "du_UnderFresnelPow", DUWaterData.underFresnelPow);
        u1f(prog, "du_UnderAlphaMin", DUWaterData.underAlphaMin);
        u1f(prog, "du_UnderAlphaMax", DUWaterData.underAlphaMax);

        u1f(prog, "du_AlphaK", DUWaterData.alphaK);
        u1f(prog, "du_AlphaMin", DUWaterData.alphaMin);
        u1f(prog, "du_AlphaMax", DUWaterData.alphaMax);
        u1f(prog, "du_FogDensity", DUWaterData.fogDensity);
        u3f(prog, "du_DeepColor", DUWaterData.deepColor.x, DUWaterData.deepColor.y, DUWaterData.deepColor.z);
        u3f(prog, "du_ShallowColor", DUWaterData.shallowColor.x, DUWaterData.shallowColor.y, DUWaterData.shallowColor.z);
        u1f(prog, "du_FoamWidth", DUWaterData.foamWidth);
        u3f(prog, "du_FoamColor", DUWaterData.foamColor.x, DUWaterData.foamColor.y, DUWaterData.foamColor.z);
        u1f(prog, "du_FresnelF0", DUWaterData.fresnelF0);
        u1f(prog, "du_WaterProbe", DUWaterData.debugProbe ? 1.0F : 0.0F);
        u1f(prog, "du_FresnelPow", DUWaterData.fresnelPow);
        u1f(prog, "du_Roughness", DUWaterData.roughness);
        u1f(prog, "du_RegionalVar", DUWaterData.regionalVariation);
        u1f(prog, "du_Reflectivity", DUWaterData.reflectivity);
        u1f(prog, "du_BiomeTint", DUWaterData.biomeTint);

        // Refraction source (fsh-only; sampler-object unbind — see the pack note above).
        if (colorReadyThisFrame && colorCopyGlId != 0) {
            org.lwjgl.opengl.GL13C.glActiveTexture(GL_TEXTURE0 + COLOR_UNIT);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, colorCopyGlId);
            GL33C.glBindSampler(COLOR_UNIT, 0);
            org.lwjgl.opengl.GL13C.glActiveTexture(GL_TEXTURE0);
        }
        u1i(prog, "du_OpaqueColor", COLOR_UNIT);
        u1f(prog, "du_RefractEnabled",
                (DUWaterData.refractionEnabled && colorReadyThisFrame) ? 1.0F : 0.0F);
        u1f(prog, "du_RefractStrength", DUWaterData.refractStrength);
        // Projection's vertical scale (proj[1][1] = 1/invProj[1][1] on the diagonal) — without
        // it refraction strength changes with the FOV slider / spyglass.
        u1f(prog, "du_FovScale", 1.0F / Math.max(invProj[5], 1.0e-6F));   // column-major [1][1]
        u3f(prog, "du_Sigma", DUWaterData.absorbSigma.x * DUWaterData.absorptionScale,
                DUWaterData.absorbSigma.y * DUWaterData.absorptionScale,
                DUWaterData.absorbSigma.z * DUWaterData.absorptionScale);
        u3f(prog, "du_ScatterColor", DUWaterData.scatterColor.x, DUWaterData.scatterColor.y,
                DUWaterData.scatterColor.z);
        u1f(prog, "du_ScatterBright", DUWaterData.scatterBright);
        u1f(prog, "du_BehindLift", DUWaterData.behindLift);
        u1f(prog, "du_NormalScale", DUWaterData.normalScale);
        u1f(prog, "du_NormalStrength", DUWaterData.normalStrength);
        u1f(prog, "du_NormalSpeed", DUWaterData.normalSpeed);
    }

    // ---- helpers -------------------------------------------------------------------------------------

    /**
     * Raw GL id of the baked noise pack, forcing REPEAT/LINEAR params whenever the underlying
     * texture changes (texture-manager default wrap/filter isn't guaranteed; the post chain
     * samples this texture through its own sampler objects, so mutating params here is safe).
     * 0 = unavailable (fail-soft: the water branch just gets a flat detail normal source).
     */
    private static int noisePackGlId() {
        try {
            AbstractTexture tex = Minecraft.getInstance().getTextureManager()
                    .getTexture(studio.elysium.api.render.post.DUPostChain.NOISE_PACK);
            if (tex.getTexture() instanceof GlTexture gl) {
                int id = gl.glId();
                if (id != 0 && id != packParamsId) {
                    GlStateManager._bindTexture(id);
                    GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                    GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                    GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
                    GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
                    GlStateManager._bindTexture(0);
                    packParamsId = id;
                }
                return id;
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    private static void u1i(int prog, String name, int v) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform1i(loc, v);
        }
    }

    private static void u1f(int prog, String name, float v) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform1f(loc, v);
        }
    }

    private static void u2f(int prog, String name, float x, float y) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform2f(loc, x, y);
        }
    }

    private static void u3f(int prog, String name, float x, float y, float z) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform3f(loc, x, y, z);
        }
    }

    private static void u4f(int prog, String name, float x, float y, float z, float w) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform4f(loc, x, y, z, w);
        }
    }

    private static void um4(int prog, String name, float[] m) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniformMatrix4fv(loc, false, m);
        }
    }

    private static void um3(int prog, String name, float[] m) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniformMatrix3fv(loc, false, m);
        }
    }

    private static void ensureWaterSprites() {
        if (stillUV != null && flowUV != null) {
            return;
        }
        try {
            AbstractTexture tex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
            if (tex instanceof TextureAtlas atlas) {
                TextureAtlasSprite still = atlas.getSprite(Identifier.withDefaultNamespace("block/water_still"));
                TextureAtlasSprite flow = atlas.getSprite(Identifier.withDefaultNamespace("block/water_flow"));
                stillUV = new float[]{still.getU0(), still.getV0(), still.getU1(), still.getV1()};
                flowUV = new float[]{flow.getU0(), flow.getV0(), flow.getU1(), flow.getV1()};
            }
        } catch (Throwable t) {
            // Atlas not stitched yet (or unavailable) — retry next frame.
        }
    }

    private static void ensureDepthCopy(int width, int height) {
        if (depthCopy != null && dw == width && dh == height) {
            return;
        }
        closeDepth();
        var device = RenderSystem.getDevice();
        depthCopy = device.createTexture(() -> "DU water opaque-depth", USAGE, TextureFormat.DEPTH32, width, height, 1, 1);
        depthCopyGlId = ((GlTexture) depthCopy).glId();
        // Sampled raw (no GpuSampler object), so set NEAREST + clamp on the texture itself.
        GlStateManager._bindTexture(depthCopyGlId);
        GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        GlStateManager._bindTexture(0);
        depthCopyView = device.createTextureView(depthCopy);
        dw = width;
        dh = height;
    }

    private static void closeDepth() {
        if (depthCopyView != null) {
            depthCopyView.close();
            depthCopyView = null;
        }
        if (depthCopy != null) {
            depthCopy.close();
            depthCopy = null;
        }
        depthCopyGlId = 0;
        dw = -1;
        dh = -1;
    }
}
