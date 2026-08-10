package studio.elysium.api.render.post;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.compat.DUIrisCompat;
import studio.elysium.api.render.core.DUCloudData;
import studio.elysium.api.render.core.DUFogData;
import studio.elysium.api.render.core.DUFrameData;
import studio.elysium.api.render.core.DUGodrayData;
import studio.elysium.api.render.core.DUGradeData;
import studio.elysium.api.render.core.DULookData;
import studio.elysium.api.render.core.DUSsaoData;
import studio.elysium.api.render.core.DUShadowData;
import studio.elysium.api.render.core.DUSsrData;
import studio.elysium.api.render.core.DUTaaData;
import studio.elysium.api.render.core.DUViewData;
import studio.elysium.api.render.core.DUWaterData;
import studio.elysium.api.render.core.DUWetData;
import net.minecraft.core.BlockPos;
import studio.elysium.api.render.core.DUWaterFogData;
import studio.elysium.api.render.sky.DUAtmosphereTint;
import studio.elysium.api.render.vfx.DUWorldRenderer;
import studio.elysium.api.render.water.DUWater;

import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * The HDR foundation of the look stack. Hand-rolled (vanilla's JSON {@code PostChain} can't
 * feed a per-frame dynamic UBO), each pass mirrors {@code PostPass}'s draw block: open a
 * {@link RenderPass}, bind samplers/UBO, draw a vertexless fullscreen triangle.
 *
 * <p><b>MC 26.1 has no float color {@code TextureFormat}, and redirecting vanilla's entire
 * world render into a fabricated float buffer is out of scope. Instead, render only the
 * additive world VFX into a float ({@code RGBA16F}) overlay (so they accumulate past 1.0
 * instead of clipping), tone map that overlay, and composite it additively over the
 * otherwise-pristine main target. The base scene is left exactly as vanilla drew it.</p>
 *
 * <p>Per frame:</p>
 * <ol>
 *   <li><b>capture</b> (at {@code AfterTranslucentParticles}, via {@link #captureVfx}): clear the
 *       float {@link #hdr} buffer, then draw the world VFX into it through
 *       {@link RenderSystem#outputColorTextureOverride} (depth falls back to the main target's, so
 *       VFX stay occluded by terrain). This stage has the camera modelview active — required for the
 *       VFX vertex transform.</li>
 *   <li><b>composite</b> (at {@code AfterLevel}, in {@link #onRenderLevel}): tone map {@link #hdr}
 *       (exposure + ACES/Reinhard) and add it onto the main color. A fullscreen pass — no modelview
 *       needed, which is why it's safe at {@code AfterLevel} (where the camera matrix is gone).</li>
 * </ol>
 */
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUPostChain {
    private DUPostChain() {}

    // God-ray sun visibility fade (radial NDC distance from screen centre). Full strength out to the
    // screen corner (~1.41), fully faded by FADE_OUT so a grazing/off-screen sun never blows out.
    private static final float GODRAY_FADE_IN = 1.5F;
    private static final float GODRAY_FADE_OUT = 2.5F;

    // SMAA precomputed LUTs (from the mellow shaderpack, MIT — see NOTICE), loaded on demand by the
    // texture manager the first frame SMAA runs.
    private static final Identifier SMAA_AREA_LUT =
            Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "textures/effect/smaa_area.png");
    private static final Identifier SMAA_SEARCH_LUT =
            Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "textures/effect/smaa_search.png");

    // Image color-grade LUTs (strip format: 32 blue slices of 32x32 = 1024x32, generated assets),
    // loaded on demand by the texture manager like the SMAA LUTs. Order matches the debug combo.
    private static final Identifier[] GRADE_LUTS = {
            Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "textures/effect/lut_identity.png"),
            Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "textures/effect/lut_teal_orange.png"),
    };

    private static boolean enabled = false;
    private static boolean warnedOnce = false;
    private static boolean vfxWarnedOnce = false;
    /** Set when {@link #captureVfx} drew the overlay this frame; gates the AfterLevel composite. */
    private static boolean hdrPopulated = false;

    /** The float HDR overlay the additive VFX accumulate into before tone mapping. */
    private static final DUHdrTarget hdr = new DUHdrTarget("DU HDR overlay");

    // Bloom: half-res float ping-pong buffers. Float (not RGBA8) so the bright-extracted
    // values >1.0 survive the blur instead of clipping, which is the whole point of HDR bloom.
    private static final DUHdrTarget bloomA = new DUHdrTarget("DU bloom A");
    private static final DUHdrTarget bloomB = new DUHdrTarget("DU bloom B");

    // World-space normals now come from the Sodium geometry MRT (DUNormalBuffer, written during the
    // terrain pass), not a depth-reconstruction pass — see the MRT plan. The depth-recon path is gone.

    // SSAO: full-res RGBA8 ambient-occlusion factor (grayscale; composite reads .r). Full-res to start
    // (no depth-aware upsample — fewest moving parts); can drop to half-res + bilateral upsample later.
    private static final PostTarget ssao =
            new PostTarget("DU ssao", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);
    // The bilateral-blurred AO (full-res). `ssao` stays the raw buffer (for the inspector);
    // the blur reads it and the multiply composite reads this.
    private static final PostTarget ssaoBlur =
            new PostTarget("DU ssao blur", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);

    // SSAO temporal filter (P2-2 Stage C): filtered-AO target (copied out as history) + the history.
    private static final PostTarget ssaoTemp = new PostTarget("DU ssao temporal",
            GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC);
    private static final PostTarget ssaoHistory =
            new PostTarget("DU ssao history", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);
    private static boolean ssaoHistoryValid = false;

    // Hi-Z debug viz: a full-res unpack of a chosen pyramid level for the Target Inspector (the pyramid
    // itself is packed RGBA8, unreadable raw). The pyramid lives in DUHiZBuffer (its own mip texture).
    private static final PostTarget hiZViz =
            new PostTarget("DU hiz viz", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);

    // Shadow-map debug viz (Stage A): a small grayscale unpack of the sun's-eye depth map for the
    // Target Inspector (the raw depth texture is near-white/unreadable). The map itself lives in
    // DUShadowPass (its own depth-only FBO, built during the terrain pass).
    private static final PostTarget shadowViz =
            new PostTarget("DU shadow viz", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);
    // Stage D: a grayscale unpack of the translucent (colored) shadow depth for the inspector. The tint
    // color map itself is RGBA8 and shown directly (DUShadowPass.coloredTintView()).
    private static final PostTarget coloredShadowViz =
            new PostTarget("DU colored shadow viz", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);

    // God rays: half-res RGBA8 occlusion mask + radial-blur result. Half-res because the radial
    // blur is the expensive part and rays are low-frequency, so it upsamples cleanly.
    private static final PostTarget godrayMask =
            new PostTarget("DU godray mask", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);
    private static final PostTarget godrayBlur =
            new PostTarget("DU godray blur", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);

    // Volumetric clouds: the half-res raw march output (premultiplied scatter + opacity). Marched
    // fresh every frame — the main TAA is the ONLY temporal accumulator (a bespoke cloud history
    // never killed horizon mottle and two stacked accumulators smeared the sun/moon discs).
    private static final PostTarget cloudRaw =
            new PostTarget("DU cloud raw", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);
    // First bilateral iteration's output; the composite pass filters again while blending.
    private static final PostTarget cloudDenoise =
            new PostTarget("DU cloud denoise", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);
    /** True when the cloud march+composite ran this frame (gates the fog slab coupling). */
    private static boolean cloudsRendered = false;
    private static boolean warnedClouds = false;
    public static final Identifier NOISE_PACK =
            Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "textures/effect/du_noise_pack.png");
    private static final Identifier CLOUD_BLUE =
            Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "textures/effect/du_cloud_blue.png");

    // Color grade: a pre-grade copy of the composited frame (the grade pass can't read & write the
    // main color in one pass, so we copy main -> here, then grade this -> main).
    private static final PostTarget gradeSrc =
            new PostTarget("DU grade src", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);

    // Temporal resolve (P2-2 Stage A): pre-resolve copy of the frame (a pass can't read+write the
    // main color) and the resolved-history buffer (last frame's output, read via reprojected UV).
    private static final PostTarget taaSrc =
            new PostTarget("DU taa src", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);
    private static final PostTarget taaHistory =
            new PostTarget("DU taa history", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);
    /** False until the resolve has produced one frame of history (and after resize/disable). */
    private static boolean taaHistoryValid = false;

    // Underwater scene fog: a pre-fog copy of the scene (the pass can't read & write the main
    // color in one pass). Runs independently of the look stack — only while the camera eye is in water.
    private static final PostTarget underwaterSrc =
            new PostTarget("DU underwater src", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);
    private static boolean warnedUnderwater = false;

    // SSR: a pre-reflection copy of the scene (the pass can't read & write the main color in one
    // pass). The SSR raymarch samples this for the reflected color and writes the result back into main.
    private static final PostTarget ssrSrc =
            new PostTarget("DU ssr src", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);

    // SMAA 1x (P2-6, adapted from mellow, MIT — see NOTICE): edges + blend weights, and the scene
    // copy the neighbourhood-blend pass reads. Default off — TAA already antialiases; this is
    // optional polish for TAA-off setups (or on top, at the cost of a little extra softening).
    public static boolean smaaEnabled = false;
    private static boolean warnedSmaa = false;
    private static final PostTarget smaaEdges =
            new PostTarget("DU smaa edges", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);
    private static final PostTarget smaaWeights =
            new PostTarget("DU smaa weights", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING);
    private static final PostTarget smaaSrc =
            new PostTarget("DU smaa src", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);
    // Temporal history — last frame's SSR output (rgb) + water mask (a). The SSR pass reads
    // it; right after, the just-written main color is copied here for next frame. Single buffer (read in
    // the pass, written by the copy after) — no ping-pong needed.
    private static final PostTarget ssrHistory =
            new PostTarget("DU ssr history", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);
    // False until the SSR pass has populated the history at least once since enable/resize; while false the
    // temporal feedback is forced to 0 so the first frame never blends an uninitialized history buffer
    // (cheaper + safer than clearing it, which would need a render-attachment usage the buffer doesn't have).
    private static boolean ssrHistoryValid = false;
    private static boolean warnedSsr = false;
    private static boolean warnedFog = false;
    private static boolean warnedWet = false;

    // A controlled copy of the final frame for the inspector. We never hand ImGui the live main
    // render target view — Minecraft closes it on resize, which crashes ImGui's deferred draw
    // ("Texture view ... has been closed"). Copies into a texture we own dodge that entirely.
    private static final PostTarget presentCopy =
            new PostTarget("DU present copy", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING);

    public static boolean isEnabled() {
        // Iris gate at the ROOT: everything that keys on the look stack (normals MRT attach, the
        // entity-normals GL-backend scope, TAA camera jitter, emissive buffer, inspector binds)
        // reads this. Ungated, the entity-normals scope swapped pipelines Iris had replaced —
        // "Missing sampler Sampler1" crash in the main pass with a pack active.
        return enabled
                && !studio.elysium.api.render.compat.DUIrisCompat.shaderPackActive();
    }

    /**
     * Pump the deferred GPU-resource disposal queue once per frame. Retired targets (from resizes or
     * disabling the look stack) are closed a few frames later so ImGuiMC's deferred draw never touches
     * a freed view. Safe to call every frame regardless of look-stack state.
     */
    public static void tickTrash() {
        DUGpuTrash.tick();
    }

    /**
     * True when the look stack will capture VFX into the HDR overlay this frame (so the direct LDR
     * VFX draw should stand down). Look stack on, and no Iris pack owning the frame.
     */
    public static boolean drawsVfxIntoHdr() {
        return enabled && !DUIrisCompat.shaderPackActive();
    }

    /** The float HDR overlay view, for the Target Inspector. Null until the chain runs once. */
    public static GpuTextureView hdrView() {
        return hdr.view();
    }

    /** A copy of the final composited frame, for the Target Inspector. Null until run once. */
    public static GpuTextureView presentView() {
        return presentCopy.view;
    }

    /** The blurred HDR bloom (half-res), for the Target Inspector. Null until the chain runs once. */
    public static GpuTextureView bloomView() {
        return bloomA.view();
    }

    /** The MRT emissive bright-buffer (P2-1), for the Target Inspector. Null until terrain writes it. */
    public static GpuTextureView emissiveView() {
        return DUEmissiveBuffer.view();
    }

    /** The Sodium geometry-normals G-buffer (Phase 1 MRT), for the Target Inspector. Null until run. */
    public static GpuTextureView geometryNormalsView() {
        return DUNormalBuffer.view();
    }

    /** The water SSR G-buffer (rg=oct normal, b=fresnel, a=mask), for the Target Inspector. Null until run. */
    public static GpuTextureView waterGbufView() {
        return DUWaterGbuffer.view();
    }

    /** The raw SSAO occlusion buffer (grayscale, full-res), for the Target Inspector. Null until run. */
    public static GpuTextureView ssaoView() {
        return ssao.view;
    }

    /** The bilateral-blurred SSAO buffer (what gets composited), for the Target Inspector. Null until run. */
    public static GpuTextureView ssaoBlurView() {
        return ssaoBlur.view;
    }

    /** The Hi-Z pyramid debug viz (unpacked grayscale of the selected level), for the Target Inspector. */
    public static GpuTextureView hiZVizView() {
        return hiZViz.view;
    }

    /** The sun's-eye shadow-map debug viz (Stage A; grayscale depth), for the Target Inspector. Null until run. */
    public static GpuTextureView shadowVizView() {
        return shadowViz.view;
    }

    /** The translucent (colored) shadow depth viz (Stage D; grayscale), for the inspector. Null until run. */
    public static GpuTextureView coloredShadowVizView() {
        return coloredShadowViz.view;
    }

    /** The translucent-occluder tint map (Stage D; rgb=tint, a=opacity), for the inspector. Null until run. */
    public static GpuTextureView coloredTintView() {
        return DUShadowPass.coloredTintView();
    }

    /** The blurred god-ray intensity (half-res, Task 4), for the Target Inspector. Null until run once. */
    public static GpuTextureView godrayView() {
        return godrayBlur.view;
    }

    /** The raw god-ray occlusion mask (half-res, pre-blur), for the Target Inspector. Diagnostic. */
    public static GpuTextureView godrayMaskView() {
        return godrayMask.view;
    }

    /** The raw half-res cloud march (premult rgb + opacity), for the Target Inspector. Null until run. */
    public static GpuTextureView cloudRawView() {
        return cloudRaw.view;
    }

    /** Re-populated when an LDR scene snapshot is needed again. Null for now. */
    public static GpuTextureView sceneCopyView() {
        return null;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
        DUFrameData.postProcessingEnabled = value;
        if (!value) {
            hdrPopulated = false;
            // Release GPU resources deterministically when the look stack is off; they lazily
            // re-create on the next enabled frame.
            hdr.close();
            bloomA.close();
            bloomB.close();
            DUNormalBuffer.close();
            DUEmissiveBuffer.close();
            taaSrc.close();
            taaHistory.close();
            taaHistoryValid = false;
            ssao.close();
            ssaoBlur.close();
            ssaoTemp.close();
            ssaoHistory.close();
            ssaoHistoryValid = false;
            hiZViz.close();
            DUHiZBuffer.close();
            godrayMask.close();
            godrayBlur.close();
            shadowViz.close();
            coloredShadowViz.close();
            DUShadowPass.close();
            DUEntityShadow.close();
            DUShadowData.close();
            gradeSrc.close();
            underwaterSrc.close();
            ssrSrc.close();
            ssrHistory.close();
            ssrHistoryValid = false;
            smaaEdges.close();
            smaaWeights.close();
            smaaSrc.close();
            DUWaterGbuffer.close();
            DUSsrData.close();
            DUWaterFogData.close();
            cloudRaw.close();
            cloudDenoise.close();
            cloudsRendered = false;
            DUCloudData.close();
            presentCopy.close();
            DULookData.close();
            DUGradeData.close();
            DUViewData.close();
            DUGodrayData.close();
            DUFogData.close();
            DUWetData.close();
        }
    }

    /**
     * Render the world VFX into the float HDR overlay (cleared first), with immediate draws
     * redirected via {@link RenderSystem#outputColorTextureOverride}. Called from
     * {@link DUWorldRenderer} at {@code AfterTranslucentParticles} when {@link #drawsVfxIntoHdr()}.
     * Owns all the GL-state juggling so the VFX code stays target-agnostic.
     */
    public static void captureVfx(PoseStack pose, float partialTick) {
        hdrPopulated = false;
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.getMainRenderTarget();
        if (main.getColorTexture() == null || main.getDepthTextureView() == null) {
            return;
        }
        if (main.width <= 0 || main.height <= 0) {     // minimized / mid-resize degenerate size
            return;
        }
        hdr.ensure(main.width, main.height);
        if (hdr.view() == null || hdr.texture() == null) {
            return;
        }
        try {
            // Clear last frame's overlay so additive VFX don't ghost across frames.
            RenderSystem.getDevice().createCommandEncoder().clearColorTexture(hdr.texture(), 0);
        } catch (Exception e) {
            // The overlay itself is broken — that IS a whole-stack problem; keep the kill switch.
            failOnce("VFX HDR overlay clear failed; disabling look stack.", e);
            return;
        }
        // Overlay is valid (cleared) from here on: composite may run even if a VFX draw below
        // fails — the frame just has no VFX. Per-effect containment lives in DUWorldRenderer.
        hdrPopulated = true;

        // Redirect immediate RenderType draws' color into the overlay; depth falls back to the
        // main target's depth (so VFX are occluded by terrain). Always clear the override.
        RenderSystem.outputColorTextureOverride = hdr.view();
        try {
            DUWorldRenderer.render(pose, partialTick);
        } catch (Exception e) {
            if (!vfxWarnedOnce) {
                vfxWarnedOnce = true;
                ElysiumAPI.LOGGER.warn("[Dragon Universe] VFX draw into HDR overlay failed; dropping VFX this frame (look stack unaffected).", e);
            }
        } finally {
            RenderSystem.outputColorTextureOverride = null;
        }
    }

    @SubscribeEvent
    public static void onAfterSky(RenderLevelStageEvent.AfterSky event) {
        // Open the geometry-normals scene window (closed again by DUNormalBuffer.beginFrame at
        // AfterLevel). Writers outside AfterSky→AfterLevel — the 1st-person hand, GUI — are excluded.
        DUNormalBuffer.sceneOpen = true;
    }

    /**
     * Volumetric clouds. Runs at {@code AfterTranslucentParticles} — NOT {@code AfterLevel} —
     * because vanilla's weather pass writes no depth: composited at AfterLevel, clouds paint over
     * falling rain. Here they land before the weather draw (rain falls in front), fog (at
     * AfterLevel) applies over them (horizon melt), and SSR water reflections pick them up. The
     * main TAA resolve still runs after, so the fresh-marched grain converges.
     *
     * <p>March at half res into {@link #cloudRaw} (premultiplied), then composite onto main.
     * Fail-soft in its own scope: a broken cloud pass disables clouds only.</p>
     */
    @SubscribeEvent
    public static void onAfterParticles(RenderLevelStageEvent.AfterTranslucentParticles event) {
        cloudsRendered = false;
        if (!enabled || !DUCloudData.enabled || DUIrisCompat.shaderPackActive()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimensionType().hasSkyLight()) {
            return;   // no celestial sky (Nether/End) -> no cloud deck
        }
        RenderTarget main = mc.getMainRenderTarget();
        GpuTextureView mainColorView = main.getColorTextureView();
        GpuTextureView mainDepthView = main.getDepthTextureView();
        int w = main.width;
        int h = main.height;
        if (mainColorView == null || mainDepthView == null || w <= 0 || h <= 0) {
            return;
        }
        try {
            cloudRaw.ensure(Math.max(1, w / 2), Math.max(1, h / 2));
            cloudDenoise.ensure(Math.max(1, w / 2), Math.max(1, h / 2));
            // The march reconstructs rays from the depth-space matrices, so it needs the same
            // bobbed projection the scene was rendered with (see onRenderLevel's bob note).
            CameraRenderState cam = event.getLevelRenderState().cameraRenderState;
            Matrix4f bobbedProj = applyBob(mc, cam, new Matrix4f(cam.projectionMatrix));
            DUViewData.set(bobbedProj, cam.viewRotationMatrix);
            DUViewData.upload();

            Vec3 camPos = mc.gameRenderer.getMainCamera().position();
            float renderDist = mc.options.getEffectiveRenderDistance() * 16.0F;
            float depthFar = Math.max(renderDist * 4.0F, mc.options.cloudRange().get() * 16.0F);
            DUCloudData.upload(camPos.x, camPos.y, camPos.z, 0.05F, depthFar,
                    mc.level.getRainLevel(1.0F), mc.level.getThunderLevel(1.0F));

            GpuTextureView noiseView = mc.getTextureManager().getTexture(NOISE_PACK).getTextureView();
            GpuTextureView blueView = mc.getTextureManager().getTexture(CLOUD_BLUE).getTextureView();
            CommandEncoder enc = RenderSystem.getDevice().createCommandEncoder();
            GpuSampler repeat = RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);
            GpuSampler clamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            GpuSampler depthClamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);

            runPass(enc, "DU clouds", cloudRaw.view, DUPostPipelines.CLOUDS, pass -> {
                pass.setUniform("DUView", DUViewData.slice());
                pass.setUniform("DUCloud", DUCloudData.slice());
                pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                pass.bindTexture("NoiseSampler", noiseView, repeat);
                pass.bindTexture("BlueSampler", blueView, depthClamp);   // texelFetch: sampler state moot
            });
            runPass(enc, "DU clouds denoise", cloudDenoise.view, DUPostPipelines.CLOUDS_DENOISE,
                    pass -> pass.bindTexture("InSampler", cloudRaw.view, clamp));
            runPass(enc, "DU clouds composite", mainColorView, DUPostPipelines.CLOUDS_COMPOSITE,
                    pass -> pass.bindTexture("InSampler", cloudDenoise.view, clamp));
            cloudsRendered = true;
        } catch (Exception e) {
            DUCloudData.enabled = false;
            if (!warnedClouds) {
                warnedClouds = true;
                ElysiumAPI.LOGGER.warn("[Dragon Universe] Volumetric cloud pass failed; disabling "
                        + "clouds only (the rest of the look stack is unaffected).", e);
            }
        }
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent.AfterLevel event) {
        // Arm the geometry-normals clear for the NEXT frame's first writer. Done here (AfterLevel, after
        // the whole level FrameGraph incl. the deferred clouds pass) rather than mid-frame, so no later
        // writer can re-clear the buffer and wipe earlier normals. Resets a guard only (the actual clear
        // happens on next frame's first DUNormalBuffer.attach); safe to run unconditionally.
        DUNormalBuffer.beginFrame();
        DUPlanarReflection.beginFrame();
        // Arm the SSR water-gbuf clear for the next frame's first writer (same rationale as the normal buffer).
        DUWaterGbuffer.beginFrame();
        // Latch the emissive bright-buffer's freshness for this frame's bloom prefilter, re-arm its clear.
        DUEmissiveBuffer.beginFrame();
        // Reset the shadow pass's once-per-frame fireguard (look-stack independent: shadows can run with
        // the look stack off, they just can't be inspected without it).
        DUShadowPass.beginFrame();
        // Underwater scene fog runs independently of the look-stack toggle (water can be used standalone):
        // tint the submerged scene before the look-stack passes (so glow/VFX still read through the water).
        renderUnderwaterFog(event);
        if (!enabled || !hdrPopulated) {
            return;
        }
        // When an Iris shaderpack is active it owns the gbuffer/post; stand down and let it drive.
        if (DUIrisCompat.shaderPackActive()) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.getMainRenderTarget();
        GpuTexture mainColor = main.getColorTexture();
        GpuTextureView mainColorView = main.getColorTextureView();
        GpuTextureView mainDepthView = main.getDepthTextureView();
        if (mainColor == null || mainColorView == null || mainDepthView == null || hdr.view() == null) {
            return;
        }

        int w = main.width;
        int h = main.height;
        if (w <= 0 || h <= 0) {     // minimized / mid-resize degenerate size
            return;
        }
        int bw = Math.max(1, w / 2);
        int bh = Math.max(1, h / 2);
        presentCopy.ensure(w, h);
        bloomA.ensure(bw, bh);
        bloomB.ensure(bw, bh);
        godrayMask.ensure(bw, bh);
        godrayBlur.ensure(bw, bh);
        ssao.ensure(w, h);
        ssaoBlur.ensure(w, h);
        ssaoTemp.ensure(w, h);
        if (ssaoHistory.ensure(w, h)) {
            ssaoHistoryValid = false;   // fresh storage: never blend undefined memory
        }
        // SSAO temporal feedback engages only once the history holds a real frame.
        DUSsaoData.runtimeTemporal = (DUSsaoData.temporalEnabled && DUSsaoData.ssaoEnabled && ssaoHistoryValid)
                ? DUSsaoData.temporalFeedback : 0.0F;
        boolean gradeOn = DUGradeData.enabled || DUGradeData.skyEnabled || DUGradeData.cineActive()
                || DUGradeData.lutActive();
        if (gradeOn) {
            if (DUGradeData.skyFromDimension) {
                DUAtmosphereTint.refresh();   // per-dimension atmosphere -> auto sky-tint (cached on change)
            }
            gradeSrc.ensure(w, h);
            // Animated film grain: per-frame time (pauses with the game — grain freezing on pause is fine).
            DUGradeData.runtimeTime = (mc.level != null ? mc.level.getGameTime() : 0L)
                    + mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
            DUGradeData.upload();
        }
        // Scene bloom: day/night-adaptive threshold. LDR option-(a) can't tell emissive (glowstone,
        // luma ~0.85) from sunlit white albedo (snow/wool/sand, ~0.93), so by day the effective
        // threshold clamps high (only the sun disc and true near-white blooms) and at night the
        // slider value applies unchanged, letting emissive blocks pop against the dark.
        float dayness = clamp01((DUFrameData.sunDir.y + 0.05F) / 0.15F);
        DULookData.runtimeSceneThreshold = DULookData.sceneBloomThreshold
                + (Math.max(DULookData.sceneBloomThreshold, 0.95F) - DULookData.sceneBloomThreshold) * dayness;
        // Emissive bright-buffer strength: zeroed when the buffer wasn't written this frame (stack just
        // toggled, shader inject failed, alloc failed) so the prefilter never blooms stale content.
        DULookData.runtimeEmissiveStrength =
                (DULookData.emissiveBloomEnabled && DUEmissiveBuffer.wasWrittenThisFrame())
                        ? DULookData.emissiveBloomStrength : 0.0F;
        DULookData.upload();
        DUSsaoData.upload();

        // Capture this frame's camera matrices from the level render state (plain value
        // objects, unaffected by the modelview GL state being torn down by now at AfterLevel). The
        // base projection here omits view-bob/portal skew applied later in renderLevel — negligible
        // for normal reconstruction, and it stays consistent with viewRotationMatrix (its sibling).
        CameraRenderState cam = event.getLevelRenderState().cameraRenderState;
        // The scene was rendered with projection * bob: GameRenderer.renderLevel multiplies view-bob
        // + hurt-tilt into a COPY of the projection and uploads it straight to a GPU buffer —
        // cameraRenderState.projectionMatrix stays clean and the bobbed matrix never lands anywhere
        // CPU-readable. Reconstructing rays with the clean matrix left every depth-space pass subtly
        // off while walking — invisible on SSAO normals, but the cloud march amplified it into
        // visible bob-wobble against the world. Replicate the exact bob transform from the public
        // render state so reconstruction matches what wrote the depth buffer. (Portal/nausea spin
        // skew is not replicated — brief and rare.)
        Matrix4f bobbedProj = applyBob(mc, cam, new Matrix4f(cam.projectionMatrix));
        DUViewData.set(bobbedProj, cam.viewRotationMatrix);
        DUViewData.upload();
        // Temporal resolve: rotate this frame's view-proj + camera pos into the "previous" slots.
        // Unconditional (even while TAA is off) so the history matrices are never stale on enable.
        // Bobbed projection here too — reprojection must match the rendered frame, or walking
        // introduces a per-frame bob-sized reprojection error into every temporal consumer.
        DUTaaData.setFrame(bobbedProj, cam.viewRotationMatrix,
                Minecraft.getInstance().gameRenderer.getMainCamera().position());

        // Project the mod's sun direction to screen space for the god-ray radial blur, with a
        // robust visibility gate. Naively gating on clip.w > 0 lets the sun's screen UV blow up as it
        // grazes the camera's side plane (w -> 0 => UV -> huge), which feeds the radial blur a garbage
        // march direction and makes it blow out. Instead: require the sun clearly in front, then fade by
        // its radial distance from screen centre so it's full-strength on-screen, smoothly off past the
        // edge, and fully off once grazing/behind (never feeding an exploded UV).
        Vector4f sun = new Vector4f(DUFrameData.sunDir.x, DUFrameData.sunDir.y, DUFrameData.sunDir.z, 0.0F);
        cam.viewRotationMatrix.transform(sun);     // -> view space (w stays 0); camera looks down -Z
        float viewZ = sun.z;
        bobbedProj.transform(sun);                 // -> clip space (bobbed, matching the frame)
        float sunU = 0.5F, sunV = 0.5F, sunGate = 0.0F;
        // Night gate: below the horizon the sun still projects on-screen (pointing down through the
        // ground), which inverted the effect at night — the whole sky lit up with rays outlining the
        // horizon blocks. Fade across a small twilight band (full above y=+0.04, off below y=-0.02)
        // so sunset rays die smoothly instead of popping.
        // Dimensions without skylight (Nether/End) have no rendered sun: force the elevation gate
        // to 0 there so god rays, rim, and silver-lining never fire from the phantom sun angle —
        // the fog god-ray coupling otherwise lit the Nether's all-geometry mask into visible rays.
        boolean celestialSky = mc.level != null && mc.level.dimensionType().hasSkyLight();
        float elevGate = celestialSky ? clamp01((DUFrameData.sunDir.y + 0.02F) / 0.06F) : 0.0F;
        if (elevGate > 0.0F && viewZ < -1.0e-3F && sun.w > 1.0e-4F) { // above horizon + clearly in front
            float ndcX = sun.x / sun.w;
            float ndcY = sun.y / sun.w;
            float r = (float) Math.sqrt(ndcX * ndcX + ndcY * ndcY);  // 0 = centre, ~1.41 = screen corner
            // Full strength across the screen (corners at ~1.41), fading out by GODRAY_FADE_OUT.
            sunGate = elevGate * clamp01((GODRAY_FADE_OUT - r) / (GODRAY_FADE_OUT - GODRAY_FADE_IN));
            if (sunGate > 0.0F) {
                sunU = ndcX * 0.5F + 0.5F;
                sunV = ndcY * 0.5F + 0.5F;
            }
        }
        DUGodrayData.setSunScreen(sunU, sunV, sunGate);
        // World-space sun direction for the sun-driven rim light: view-independent, so the rim persists
        // regardless of where the camera looks (unlike the screen-space shafts).
        DUGodrayData.setSunWorldDir(DUFrameData.sunDir.x, DUFrameData.sunDir.y, DUFrameData.sunDir.z);
        // Rim + silver-lining are sun-driven too — scale them by the same elevation gate so they
        // die at night with the rays (uploaded strengths only; the debug sliders keep their values).
        DUGodrayData.setSunElevationGate(elevGate);
        DUGodrayData.upload();

        // Atmospheric fog (P2): analytic height+distance fog, coloured from the per-dimension
        // atmosphere. Uploaded even when the pass is skipped — the god-ray mask reads the block
        // (its enable flag gates the coupling). Underwater the dedicated water fog owns the look.
        DUFogData.runtimeEnabled = DUFogData.enabled && !DUWater.isEyeInWater();
        if (DUFogData.enabled && DUFogData.atmosphereTint) {
            DUAtmosphereTint.refresh();   // cached per dimension; no-op unless the dimension changed
        }
        float renderDist = mc.options.getEffectiveRenderDistance() * 16.0F;
        float depthFar = Math.max(renderDist * 4.0F, mc.options.cloudRange().get() * 16.0F);
        Vec3 camPos = mc.gameRenderer.getMainCamera().position();
        float rain = mc.level != null ? mc.level.getRainLevel(1.0F) : 0.0F;
        DUFogData.runtimeCloudBase = cloudsRendered ? DUCloudData.baseAltitude : 0.0F;
        DUFogData.runtimeCloudTop = cloudsRendered ? DUCloudData.topAltitude : 0.0F;
        DUFogData.upload((float) camPos.y, 0.05F, depthFar, renderDist, rain, celestialSky);

        // Weather wetness (P2-7): smooth the wet level toward the rain level, gated off in biomes
        // too cold to rain at the camera (snowfall shouldn't puddle).
        float wetTarget = rain;
        if (rain > 0.0F && mc.level != null) {
            BlockPos camBlock = BlockPos.containing(camPos);
            if (!mc.level.getBiome(camBlock).value().warmEnoughToRain(camBlock, mc.level.getSeaLevel())) {
                wetTarget = 0.0F;
            }
        }
        DUWetData.update(wetTarget);

        // SSR temporal (P2-2 Stage C): reprojected accumulation. The shader reprojects each water
        // surface point into last frame's UV via the DUTaa prev view-projection, so history stays
        // valid under camera ROTATION (pans accumulate cleanly — reprojecting the surface point is
        // near-exact for the reflection too). TRANSLATION is different: reflections are
        // view-dependent, so moving the camera changes what a correctly-reprojected surface point
        // reflects — flying over water left heavy ghost streaks, worst near the flight epipole
        // where screen velocity is ~0 (no screen-space test catches it). Damp feedback by world
        // translation only: still/pan = full accumulation, walk ~half, flight ~none.
        float ssrMotionDamp = (float) Math.exp(-10.0 * DUTaaData.camDeltaLength());
        DUSsrData.runtimeFeedback = (DUSsrData.temporalEnabled && ssrHistoryValid)
                ? DUSsrData.maxFeedback * ssrMotionDamp : 0.0F;
        DUSsrData.upload();
        // Reprojection data for every temporal consumer (SSR accumulation, SSAO temporal filter,
        // the TAA resolve): uploaded unconditionally so consumers work with the resolve itself off.
        DUTaaData.upload(taaHistoryValid,
                DUWaterGbuffer.wasWrittenThisFrame() && DUWaterGbuffer.view() != null);

        try {
            CommandEncoder enc = RenderSystem.getDevice().createCommandEncoder();
            GpuSampler clamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);

            // NEAREST depth sampler for the depth-driven passes (god rays, SSAO, and the rim's
            // view-direction reconstruction) so depth isn't interpolated across silhouette edges.
            // World-space normals come from the Sodium geometry MRT (DUNormalBuffer), not reconstruction.
            GpuSampler depthClamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);

            // Shadow-map debug viz (Stage A): unpack the sun's-eye depth map to grayscale for the
            // inspector. The map is built during the terrain pass (DUShadowPass); this only displays it.
            // Independent of the look-stack passes; produces nothing when shadows are off.
            if (sectionOk("shadow viz") && DUShadowPass.isEnabled() && DUShadowPass.depthView() != null) {
                try {
                    shadowViz.ensure(1024, 1024);   // 1024 so small casters aren't lost to viz downsample aliasing
                    runPass(enc, "DU shadow viz", shadowViz.view, DUPostPipelines.SHADOW_VIZ,
                            pass -> pass.bindTexture("DepthSampler", DUShadowPass.depthView(), depthClamp));
                    // Stage D: same unpack for the translucent (colored) shadow depth, when built.
                    if (DUShadowPass.hasColoredMap() && DUShadowPass.coloredDepthView() != null) {
                        coloredShadowViz.ensure(1024, 1024);
                        runPass(enc, "DU colored shadow viz", coloredShadowViz.view, DUPostPipelines.SHADOW_VIZ,
                                pass -> pass.bindTexture("DepthSampler", DUShadowPass.coloredDepthView(), depthClamp));
                    }
                } catch (Exception e) {
                    sectionFail("shadow viz", e);
                }
            }

            // -1) Hi-Z min-depth pyramid (optional): linearize the scene depth into level 0,
            //     then min-downsample up the chain, so SSAO can read a footprint-matched mip at distance (contact
            //     shadows persist instead of fading). Built before SSAO; off by default. A debug viz of a
            //     chosen level is rendered for the inspector (the pyramid is packed RGBA8, unreadable raw).
            if (sectionOk("hi-z") && DUSsaoData.hiZEnabled) {
                try {
                    DUHiZBuffer.ensure(w, h);
                    if (DUHiZBuffer.view() != null) {
                        runPass(enc, "DU hiz init", DUHiZBuffer.level(0), DUPostPipelines.HIZ_INIT, pass -> {
                            pass.setUniform("DUView", DUViewData.slice());
                            pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        });
                        for (int k = 1; k < DUHiZBuffer.mipCount(); k++) {
                            final int dst = k;
                            runPass(enc, "DU hiz down", DUHiZBuffer.level(dst), DUPostPipelines.HIZ_DOWN,
                                    pass -> pass.bindTexture("InSampler", DUHiZBuffer.level(dst - 1), depthClamp));
                        }
                        // Debug viz of the selected level (upscaled to full-res grayscale for the inspector).
                        hiZViz.ensure(w, h);
                        GpuTextureView vizLevel = DUHiZBuffer.level(DUHiZBuffer.vizLevel());
                        if (vizLevel != null) {
                            runPass(enc, "DU hiz viz", hiZViz.view, DUPostPipelines.HIZ_VIZ,
                                    pass -> pass.bindTexture("InSampler", vizLevel, depthClamp));
                        }
                    }
                } catch (Exception e) {
                    sectionFail("hi-z", e);
                }
            }

            //    SSAO: view-space hemisphere occlusion from depth + geometry normals, bilateral-blurred,
            //    then MULTIPLIED into the scene. Placed BEFORE the additive passes (bloom/tonemap/godray/
            //    rim) so the light those add isn't darkened by the occlusion. Needs the geometry normals,
            //    so it self-gates on their buffer (degrades cleanly to no AO when Sodium/inject is absent).
            if (sectionOk("ssao") && DUSsaoData.ssaoEnabled && DUNormalBuffer.view() != null) {
                try {
                    // Raw occlusion -> ssao (also the "raw" Target Inspector view).
                    // HiZSampler is declared by the pipeline so it must always be bound: use the pyramid when
                    // Hi-Z is on and built, else a harmless fallback (the depth view) the shader won't read
                    // (uParams3.x = 0). Mipmap sampler so the shader's textureLod can reach coarse levels.
                    GpuSampler hizSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST, true);
                    GpuTextureView hizView = (sectionOk("hi-z") && DUSsaoData.hiZEnabled && DUHiZBuffer.view() != null)
                            ? DUHiZBuffer.view() : mainDepthView;
                    runPass(enc, "DU ssao", ssao.view, DUPostPipelines.SSAO, pass -> {
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.setUniform("DUSsao", DUSsaoData.slice());
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        pass.bindTexture("NormalSampler", DUNormalBuffer.view(), depthClamp);
                        pass.bindTexture("HiZSampler", hizView, hizSampler);
                    });
                    // Temporal filter (P2-2 Stage C): reprojected EMA of the raw AO before the blur.
                    // Writes to ssaoTemp; the accumulated result is stashed as next frame's history.
                    // The blur reads the filtered AO when the filter ran, the raw AO otherwise.
                    var blurInput = ssao.view;
                    if (DUSsaoData.temporalEnabled) {
                        runPass(enc, "DU ssao temporal", ssaoTemp.view, DUPostPipelines.SSAO_TEMPORAL, pass -> {
                            pass.setUniform("DUView", DUViewData.slice());
                            pass.setUniform("DUTaa", DUTaaData.slice());
                            pass.setUniform("DUSsao", DUSsaoData.slice());
                            pass.bindTexture("InSampler", ssao.view, clamp);
                            pass.bindTexture("HistorySampler",
                                    ssaoHistoryValid ? ssaoHistory.view : ssao.view, clamp);
                            pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        });
                        enc.copyTextureToTexture(ssaoTemp.texture, ssaoHistory.texture, 0, 0, 0, 0, 0, w, h);
                        ssaoHistoryValid = true;
                        blurInput = ssaoTemp.view;
                    } else {
                        ssaoHistoryValid = false;   // stale history must not blend on re-enable
                    }
                    // depth-aware blur (temporal-filtered) ssao -> ssaoBlur (edge-preserving).
                    var blurInputFinal = blurInput;
                    runPass(enc, "DU ssao blur", ssaoBlur.view, DUPostPipelines.SSAO_BLUR, pass -> {
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.bindTexture("InSampler", blurInputFinal, clamp);
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                    });
                    // multiply the blurred AO into the main color (uncovered pixels carry AO=1 -> no-op).
                    // Translucent-cover gate: ice/water pixels hold the SEABED's AO (translucents are
                    // excluded from the normals MRT) — the shader forces AO=1 where the post-translucent
                    // depth is nearer than the opaque snapshot. No snapshot this frame -> bind main depth
                    // for both (diff 0, gate inert).
                    var opaqueDepth = DUWater.opaqueDepthView() != null ? DUWater.opaqueDepthView() : mainDepthView;
                    runPass(enc, "DU ssao composite", mainColorView, DUPostPipelines.SSAO_COMPOSITE, pass -> {
                        pass.bindTexture("InSampler", ssaoBlur.view, clamp);
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        pass.bindTexture("OpaqueDepthSampler", opaqueDepth, depthClamp);
                    });
                } catch (Exception e) {
                    sectionFail("ssao", e);
                }
            }

            //    Stage-B hard shadows: sample the sun's-eye map (built during the terrain pass) per
            //    fragment and MULTIPLY-darken shadowed, sun-facing terrain. Placed with SSAO (before the
            //    additive passes) so added light isn't darkened. Uses the EXACT light matrix the map was
            //    drawn with (from DUShadowPass) so producer/receiver can't drift. Fail-soft in its own
            //    scope — a shadow failure disables shadows only, never the rest of the look stack.
            if (DUShadowPass.isEnabled() && DUShadowPass.hasMap() && DUNormalBuffer.view() != null) {
                try {
                    float shadowTexelWorld = 2.0F * DUShadowPass.coverageBlocks
                            / Math.max(1, DUShadowPass.resolution);
                    // Stage D gate: sample the tint map only when it's actually been built this run, so the
                    // receiver never reads a garbage/unbuilt colored map. When off, bind the opaque depth as a
                    // harmless placeholder for the two colored samplers (uColored.w == 0 -> never read).
                    boolean coloredOn = DUShadowData.coloredEnabled && DUShadowPass.hasColoredMap();
                    DUShadowData.coloredRuntime = coloredOn;
                    GpuTextureView coloredDepth = coloredOn ? DUShadowPass.coloredDepthView() : DUShadowPass.depthView();
                    GpuTextureView coloredTint = coloredOn ? DUShadowPass.coloredTintView() : DUShadowPass.depthView();
                    // P2-4: entity map — sampled only when actually drawn this frame; placeholder bind
                    // (terrain depth) + zeroed flag otherwise.
                    boolean entityOn = (DUShadowData.entityShadows || DUShadowData.playerShadow)
                            && DUEntityShadow.wasDrawnThisFrame();
                    DUShadowData.entityRuntime = entityOn;
                    if (entityOn) {
                        DUShadowData.entityVP.set(DUEntityShadow.viewProj());
                        DUShadowData.entityTexelWorld = DUEntityShadow.texelWorld();
                    }
                    GpuTextureView entityDepth = entityOn ? DUEntityShadow.view() : DUShadowPass.depthView();
                    DUShadowData.upload(DUShadowPass.lastLightViewProj(), DUShadowPass.lastSunDir(),
                            shadowTexelWorld);
                    runPass(enc, "DU shadow apply", mainColorView, DUPostPipelines.SHADOW_APPLY, pass -> {
                        pass.setUniform("DUShadow", DUShadowData.slice());
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        pass.bindTexture("NormalSampler", DUNormalBuffer.view(), depthClamp);
                        pass.bindTexture("ShadowSampler", DUShadowPass.depthView(), depthClamp);
                        pass.bindTexture("ColoredDepthSampler", coloredDepth, depthClamp);
                        pass.bindTexture("ColoredTintSampler", coloredTint, clamp);
                        pass.bindTexture("EntityShadowSampler", entityDepth, depthClamp);
                        // Translucent-cover gate: no snapshot this frame -> main depth (diff 0, inert).
                        pass.bindTexture("OpaqueDepthSampler",
                                DUWater.opaqueDepthView() != null ? DUWater.opaqueDepthView() : mainDepthView,
                                depthClamp);
                        pass.bindTexture("CausticSampler",
                                mc.getTextureManager().getTexture(NOISE_PACK).getTextureView(),
                                RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR));
                    });
                } catch (Exception e) {
                    // Trips DUShadowPass's own latch: with one flag, a dead receiver also stops the
                    // (now pointless) map build. Logs once; the rest of the look stack is unaffected.
                    DUShadowPass.failOnce("apply pass", e);
                }
            }

            //      Weather wetness (P2-7): rain-driven wet darkening + analytic puddle shine, terrain
            //      only via the normals G-buffer. After the shadow apply (its map gates wetness to
            //      sky-exposed surfaces) and before SSR/fog (wet ground reflects into water, fog lies
            //      over it). Single pass — the blend both multiplies (darken) and adds (shine).
            if (DUWetData.enabled && DUWetData.effectiveWetness() > 0.001F && DUNormalBuffer.view() != null) {
                try {
                    // If the apply block above ran, DUShadowData was uploaded this frame; if it threw,
                    // the latch tripped so isEnabled() is false by now — never reads a stale buffer.
                    boolean wetOcclusion = DUShadowPass.isEnabled() && DUShadowPass.hasMap()
                            && DUShadowPass.depthView() != null;
                    DUWetData.upload(camPos.x, camPos.y, camPos.z, wetOcclusion);
                    GpuTextureView wetShadow = wetOcclusion ? DUShadowPass.depthView() : mainDepthView;
                    runPass(enc, "DU wetness", mainColorView, DUPostPipelines.WETNESS, pass -> {
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.setUniform("DUShadow", DUShadowData.slice());
                        pass.setUniform("DUWet", DUWetData.slice());
                        pass.setUniform("DUFog", DUFogData.slice());
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        pass.bindTexture("NormalSampler", DUNormalBuffer.view(), depthClamp);
                        pass.bindTexture("ShadowSampler", wetShadow, depthClamp);
                    });
                } catch (Exception e) {
                    DUWetData.enabled = false;
                    if (!warnedWet) {
                        warnedWet = true;
                        ElysiumAPI.LOGGER.warn("[Dragon Universe] Wetness pass failed; disabling "
                                + "weather wetness only (the rest of the look stack is unaffected).", e);
                    }
                }
            }

            //      SSR: reflect on-screen geometry off the water surface. Runs AFTER SSAO
            //      (so reflections sample an AO-correct scene) and BEFORE the additive passes + grade (so
            //      reflections participate in tonemap/god rays/grade). Water-only via the water G-buffer
            //      mask; reconstructs the surface from the gbuf, marches against the opaque-depth copy (so it
            //      never self-hits the water plane). Outputs the RAW reflected color for review — no
            //      fresnel blend/fallback yet. Disabled when the eye is submerged.
            if (DUSsrData.enabled && DUWaterGbuffer.wasWrittenThisFrame() && DUWaterGbuffer.view() != null
                    && DUWater.opaqueDepthView() != null && !DUWater.isEyeInWater()) {
                // Fail-soft in its OWN scope: any SSR failure disables SSR only and leaves the rest of the
                // look stack running (the spec's hard requirement — a broken reflection must never take down
                // god rays / SSAO / grade). Without this, a thrown SSR op trips the outer catch and kills it all.
                try {
                    ssrSrc.ensure(w, h);
                    if (ssrHistory.ensure(w, h)) {
                        // Resize reallocated the history — last frame's accumulation is gone; don't
                        // let the temporal blend read the fresh (cleared) buffer as real data.
                        ssrHistoryValid = false;
                    }
                    enc.copyTextureToTexture(mainColor, ssrSrc.texture, 0, 0, 0, 0, 0, w, h);
                    runPass(enc, "DU ssr", mainColorView, DUPostPipelines.SSR, pass -> {
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.setUniform("DUSsr", DUSsrData.slice());
                        pass.setUniform("DUGodray", DUGodrayData.slice());   // sky-fallback sun colour + world dir
                        pass.setUniform("DUTaa", DUTaaData.slice());         // reprojected history UV
                        pass.setUniform("DUFog", DUFogData.slice());         // fog the reflected path
                        pass.bindTexture("SceneColorSampler", ssrSrc.view, clamp);
                        pass.bindTexture("SceneDepthSampler", DUWater.opaqueDepthView(), depthClamp);
                        pass.bindTexture("WaterGbufSampler", DUWaterGbuffer.view(), depthClamp);
                        pass.bindTexture("HistorySampler", ssrHistory.view, clamp);
                    });
                    // Stash this frame's SSR result (now in main; rgb + water mask in alpha) as next frame's
                    // history. Single buffer: it was read in the pass above, so overwriting it now is safe.
                    enc.copyTextureToTexture(mainColor, ssrHistory.texture, 0, 0, 0, 0, 0, w, h);
                    ssrHistoryValid = true;     // history now holds real data -> temporal may engage next frame
                } catch (Exception e) {
                    DUSsrData.enabled = false;
                    ssrHistoryValid = false;
                    if (!warnedSsr) {
                        warnedSsr = true;
                        ElysiumAPI.LOGGER.warn("[Dragon Universe] SSR pass failed; disabling SSR only "
                                + "(the rest of the look stack is unaffected).", e);
                    }
                }
            }

            //      Atmospheric fog (P2): dual-axis (height + distance) analytic fog + border fog,
            //      alpha-blended onto main (no scene copy — the pipeline's translucent blend does the
            //      mix). After SSR (reflections get fogged like the scene) and before the additive
            //      passes (god rays/bloom composite over the fogged scene). Fail-soft in its own scope.
            if (DUFogData.runtimeEnabled) {
                try {
                    // Cloud coupling: when the cloud pass ran this frame, fog reads its opacity and
                    // slab altitudes (uploaded above) to fog the deck by slab distance. Placeholder
                    // bind otherwise — the shader gates on cloudTop > cloudBase (both 0 then).
                    GpuTextureView fogCloudView = (cloudsRendered && cloudRaw.view != null)
                            ? cloudRaw.view : mainDepthView;
                    runPass(enc, "DU fog", mainColorView, DUPostPipelines.FOG, pass -> {
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.setUniform("DUFog", DUFogData.slice());
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        pass.bindTexture("CloudSampler", fogCloudView, clamp);
                    });
                } catch (Exception e) {
                    DUFogData.enabled = false;
                    DUFogData.runtimeEnabled = false;
                    if (!warnedFog) {
                        warnedFog = true;
                        ElysiumAPI.LOGGER.warn("[Dragon Universe] Atmospheric fog pass failed; disabling "
                                + "fog only (the rest of the look stack is unaffected).", e);
                    }
                }
            }

            // bloom bright-extract (soft-knee threshold) from the HDR overlay -> bloomA (half-res).
            // The scene sampler feeds the option-(a) scene bloom: near-white main-target texels
            // (sun, SSR glints) join the prefilter pre-tonemap. The emissive sampler is the MRT
            // bright-buffer (per-material terrain emitters); when absent, bind the main color as a
            // placeholder — runtimeEmissiveStrength is zeroed then, so it's never read into the sum.
            if (sectionOk("bloom/tonemap")) {
                try {
                    var emissiveView = DUEmissiveBuffer.wasWrittenThisFrame() ? DUEmissiveBuffer.view() : mainColorView;
                    runPass(enc, "DU bloom prefilter", bloomA.view(), DUPostPipelines.BLOOM_PREFILTER, pass -> {
                        pass.setUniform("DULook", DULookData.slice());
                        pass.bindTexture("InSampler", hdr.view(), clamp);
                        pass.bindTexture("SceneSampler", mainColorView, clamp);
                        pass.bindTexture("EmissiveSampler", emissiveView, clamp);
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                    });

                    // separable Gaussian blur, ping-ponging A<->B. More iterations = wider bloom (radius).
                    int iterations = Math.max(1, DULookData.bloomRadius);
                    for (int i = 0; i < iterations; i++) {
                        runPass(enc, "DU bloom blurH", bloomB.view(), DUPostPipelines.BLUR_H,
                                pass -> pass.bindTexture("InSampler", bloomA.view(), clamp));
                        runPass(enc, "DU bloom blurV", bloomA.view(), DUPostPipelines.BLUR_V,
                                pass -> pass.bindTexture("InSampler", bloomB.view(), clamp));
                    }

                    //    tonemap (overlay + bloom) and add onto the main target (additive blend on the
                    //    pipeline). Where overlay and bloom are empty, tonemap(0)==0 -> base scene untouched.
                    runPass(enc, "DU tonemap", mainColorView, DUPostPipelines.TONEMAP, pass -> {
                        pass.setUniform("DULook", DULookData.slice());
                        pass.bindTexture("InSampler", hdr.view(), clamp);
                        pass.bindTexture("BloomSampler", bloomA.view(), clamp);
                    });
                } catch (Exception e) {
                    // One unit on purpose: bloom feeds the tonemap's BloomSampler, so half of it
                    // running would composite a stale or unwritten buffer.
                    sectionFail("bloom/tonemap", e);
                }
            }

            //    god rays: sky-occlusion mask -> radial blur toward the sun -> additive composite onto
            //    the scene. Skipped entirely when off or fully gated out (sun off-screen, behind the
            //    camera, or below the horizon — the night-inversion fix); zero gate = black output anyway.
            if (sectionOk("god rays") && DUGodrayData.godrayEnabled && sunGate > 0.0F) {
                try {
                    runPass(enc, "DU godray mask", godrayMask.view, DUPostPipelines.GODRAY_MASK, pass -> {
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.setUniform("DUFog", DUFogData.slice());   // fog inscatter softens the mask
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                    });
                    runPass(enc, "DU godray blur", godrayBlur.view, DUPostPipelines.GODRAY_BLUR, pass -> {
                        pass.setUniform("DUGodray", DUGodrayData.slice());
                        pass.bindTexture("InSampler", godrayMask.view, clamp);
                    });
                    runPass(enc, "DU godray composite", mainColorView, DUPostPipelines.GODRAY_COMPOSITE, pass -> {
                        pass.setUniform("DUGodray", DUGodrayData.slice());
                        pass.bindTexture("InSampler", godrayBlur.view, clamp);
                    });
                } catch (Exception e) {
                    sectionFail("god rays", e);
                }
            }

            //    optional rim light (Fresnel edge glow from the geometry normals) + silver-lining (cloud
            //    edge back-light) — both produced by the rim pass, additive. Skipped when the geometry
            //    normal buffer isn't available (Sodium absent / inject failed), so it degrades cleanly to
            //    off rather than sampling a null view.
            boolean rimOn = DUGodrayData.rimEnabled && DUGodrayData.rimStrength > 0.0F;
            boolean silverOn = DUGodrayData.silverEnabled && DUGodrayData.silverStrength > 0.0F;
            if (sectionOk("rim") && (rimOn || silverOn) && elevGate > 0.0F && DUNormalBuffer.view() != null) {
                try {
                    runPass(enc, "DU rim", mainColorView, DUPostPipelines.RIM, pass -> {
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.setUniform("DUGodray", DUGodrayData.slice());
                        pass.bindTexture("NormalSampler", DUNormalBuffer.view(), depthClamp);
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                    });
                } catch (Exception e) {
                    sectionFail("rim", e);
                }
            }

            //    color grade: final creative grade over the whole composited frame. Copy main ->
            //    gradeSrc (a pass can't read & write the same color attachment), then grade back into main.
            //    Runs LAST so it grades the fully-composited look (incl. all additive passes).
            if (sectionOk("color grade") && gradeOn) {
                try {
                    // Image LUT: bound always (the pipeline declares the sampler); the in-shader branch
                    // gates on uCine3.y. LINEAR + clamp — the strip layout's half-texel offsets keep the
                    // bilinear filter inside each blue slice.
                    var lutTex = mc.getTextureManager().getTexture(
                            GRADE_LUTS[Math.floorMod(DUGradeData.lutIndex, GRADE_LUTS.length)]);
                    GpuTextureView lutView = lutTex.getTextureView();
                    enc.copyTextureToTexture(mainColor, gradeSrc.texture, 0, 0, 0, 0, 0, w, h);
                    runPass(enc, "DU color grade", mainColorView, DUPostPipelines.COLOR_GRADE, pass -> {
                        pass.setUniform("DUGrade", DUGradeData.slice());
                        pass.setUniform("DUView", DUViewData.slice());     // view ray for the sky-tint
                        pass.setUniform("DUGodray", DUGodrayData.slice()); // world sun dir for the sky-tint
                        pass.setUniform("DUFog", DUFogData.slice());       // near/far for the DoF linearize
                        pass.bindTexture("InSampler", gradeSrc.view, clamp);
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        pass.bindTexture("LutSampler", lutView, clamp);
                    });
                } catch (Exception e) {
                    sectionFail("color grade", e);
                }
            }

            // Temporal resolve (P2-2 Stage A), LAST before the snapshot so it sees the fully
            // composited+graded frame and its history matches what the player saw. Fail-soft in its
            // own try/catch: any failure disables TAA only, never the stack.
            if (DUTaaData.enabled) {
                try {
                    taaSrc.ensure(w, h);
                    if (taaHistory.ensure(w, h)) {
                        taaHistoryValid = false;   // fresh storage: never blend undefined memory
                    }
                    // Water-mask damping: only usable when the water G-buffer was written THIS frame
                    // (SSR on + water drew); otherwise bind a placeholder and force the damp to no-op.
                    boolean waterMaskUsable = DUWaterGbuffer.wasWrittenThisFrame()
                            && DUWaterGbuffer.view() != null;
                    var waterMaskView = waterMaskUsable ? DUWaterGbuffer.view() : taaSrc.view;
                    DUTaaData.upload(taaHistoryValid, waterMaskUsable);
                    enc.copyTextureToTexture(mainColor, taaSrc.texture, 0, 0, 0, 0, 0, w, h);
                    runPass(enc, "DU taa resolve", mainColorView, DUPostPipelines.TAA_RESOLVE, pass -> {
                        pass.setUniform("DUView", DUViewData.slice());
                        pass.setUniform("DUTaa", DUTaaData.slice());
                        pass.bindTexture("InSampler", taaSrc.view, clamp);
                        pass.bindTexture("HistorySampler",
                                taaHistoryValid ? taaHistory.view : taaSrc.view, clamp);
                        pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                        pass.bindTexture("WaterMaskSampler", waterMaskView, clamp);
                    });
                    // Stash the resolved frame as next frame's history (read happened in the pass).
                    enc.copyTextureToTexture(mainColor, taaHistory.texture, 0, 0, 0, 0, 0, w, h);
                    taaHistoryValid = true;
                } catch (Exception e) {
                    DUTaaData.enabled = false;
                    taaHistoryValid = false;
                    ElysiumAPI.LOGGER.warn("[Dragon Universe] Temporal resolve failed; TAA disabled "
                            + "(look stack unaffected).", e);
                }
            } else {
                taaHistoryValid = false;           // stale history must not be blended on re-enable
            }

            // SMAA 1x (P2-6): edges -> blend weights -> neighbourhood blend. LAST (after the TAA
            // resolve, whose history was already stashed) so it antialiases the final presented
            // frame and never feeds back into the temporal accumulation. Fail-soft in its own scope.
            if (smaaEnabled) {
                try {
                    var areaTex = mc.getTextureManager().getTexture(SMAA_AREA_LUT);
                    var searchTex = mc.getTextureManager().getTexture(SMAA_SEARCH_LUT);
                    GpuTextureView areaView = areaTex.getTextureView();
                    GpuTextureView searchView = searchTex.getTextureView();
                    smaaEdges.ensure(w, h);
                    smaaWeights.ensure(w, h);
                    smaaSrc.ensure(w, h);
                    runPass(enc, "DU smaa edges", smaaEdges.view, DUPostPipelines.SMAA_EDGES,
                            pass -> pass.bindTexture("InSampler", mainColorView, clamp));
                    runPass(enc, "DU smaa weights", smaaWeights.view, DUPostPipelines.SMAA_WEIGHTS, pass -> {
                        // Edges + area LUT must be LINEAR (the searches decode bilinear edge
                        // pairs); the search LUT must be NEAREST.
                        pass.bindTexture("EdgesSampler", smaaEdges.view, clamp);
                        pass.bindTexture("AreaSampler", areaView, clamp);
                        pass.bindTexture("SearchSampler", searchView, depthClamp);
                    });
                    enc.copyTextureToTexture(mainColor, smaaSrc.texture, 0, 0, 0, 0, 0, w, h);
                    runPass(enc, "DU smaa blend", mainColorView, DUPostPipelines.SMAA_BLEND, pass -> {
                        pass.bindTexture("InSampler", smaaSrc.view, clamp);
                        pass.bindTexture("WeightsSampler", smaaWeights.view, depthClamp);
                    });
                } catch (Exception e) {
                    smaaEnabled = false;
                    if (!warnedSmaa) {
                        warnedSmaa = true;
                        ElysiumAPI.LOGGER.warn("[Dragon Universe] SMAA pass failed; disabling SMAA "
                                + "only (the rest of the look stack is unaffected).", e);
                    }
                }
            }

            // debug: snapshot the final (graded) frame for the inspector (owned RGBA8 texture).
            enc.copyTextureToTexture(mainColor, presentCopy.texture, 0, 0, 0, 0, 0, w, h);
        } catch (Exception e) {
            failOnce("HDR composite failed; disabling look stack. The AFTER_LEVEL hook may need to move.", e);
        } finally {
            hdrPopulated = false;
        }
    }

    /**
     * Underwater scene fog. When the camera eye is submerged, exponentially tint the whole
     * scene toward the underwater colour by view-space distance, so submerged terrain/entities fade into
     * the water with depth. This is the <i>volume</i> tint — the water surface boundary is shaded by the
     * Sodium terrain inject. Independent of the look-stack toggle; fail-soft (disables itself on error).
     */
    private static void renderUnderwaterFog(RenderLevelStageEvent.AfterLevel event) {
        // Shafts only when the sun map is LIVE this frame (enabled + map + apply-path uploaded the
        // UBO): a stale light matrix would march garbage — worst case a GPU fault, not just artifacts.
        boolean shafts = DUWaterData.shaftStrength > 0.0F && DUShadowPass.isEnabled()
                && DUShadowPass.hasMap() && DUShadowPass.depthView() != null;
        if (!DUWaterData.enabled || !DUWater.isEyeInWater()
                || (!DUWaterData.underwaterFog && !shafts)) {
            return;
        }
        if (DUIrisCompat.shaderPackActive()) {
            return;   // an Iris pack owns the frame; stand down
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.getMainRenderTarget();
        GpuTexture mainColor = main.getColorTexture();
        GpuTextureView mainColorView = main.getColorTextureView();
        GpuTextureView mainDepthView = main.getDepthTextureView();
        if (mainColor == null || mainColorView == null || mainDepthView == null) {
            return;
        }
        int w = main.width;
        int h = main.height;
        if (w <= 0 || h <= 0) {
            return;
        }
        try {
            underwaterSrc.ensure(w, h);
            CameraRenderState cam = event.getLevelRenderState().cameraRenderState;
            DUViewData.set(cam.projectionMatrix, cam.viewRotationMatrix);
            DUViewData.upload();
            DUWaterFogData.upload();

            CommandEncoder enc = RenderSystem.getDevice().createCommandEncoder();
            GpuSampler clamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            GpuSampler depthClamp = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);

            // Copy main -> scratch (a pass can't read & write the same color attachment), then fog into main.
            enc.copyTextureToTexture(mainColor, underwaterSrc.texture, 0, 0, 0, 0, 0, w, h);
            runPass(enc, "DU underwater", mainColorView, DUPostPipelines.UNDERWATER, pass -> {
                pass.setUniform("DUView", DUViewData.slice());
                pass.setUniform("DUWaterFog", DUWaterFogData.slice());
                pass.setUniform("DUShadow", DUShadowData.slice());
                pass.bindTexture("InSampler", underwaterSrc.view, clamp);
                pass.bindTexture("DepthSampler", mainDepthView, depthClamp);
                // Shaft march source; falls back to main depth when the sun map is down (uShaft.x
                // is zeroed in that case, so the sampler is never actually read).
                GpuTextureView shadowView = DUShadowPass.depthView();
                pass.bindTexture("ShadowSampler",
                        shadowView != null ? shadowView : mainDepthView, depthClamp);
            });
        } catch (Exception e) {
            if (!warnedUnderwater) {
                warnedUnderwater = true;
                ElysiumAPI.LOGGER.warn("[Dragon Universe] Underwater fog pass failed; disabling it. The "
                        + "water surface and the rest of the stack are unaffected.", e);
            }
            DUWaterData.underwaterFog = false;
        }
    }

    /**
     * Right-multiply the view-bob + hurt-tilt transform onto {@code proj} — an exact CPU replica of
     * {@code GameRenderer.bobHurt} + {@code bobView} (the bobbed projection vanilla renders the
     * level with exists only in a GPU buffer). JOML's rotate/translate post-multiply, matching
     * vanilla's {@code PoseStack.mulPose} order: hurt rotations, then bob translate + rotations.
     * Must be kept in sync with GameRenderer on MC updates.
     *
     * <p>Public: {@code DUSkyRenderer} applies the same transform to its ray-reconstruction
     * matrix — the sky passes draw into the same bobbed frame.</p>
     */
    public static Matrix4f applyBob(Minecraft mc, CameraRenderState cam, Matrix4f proj) {
        var es = cam.entityRenderState;
        if (es.isLiving) {
            if (es.isDeadOrDying) {
                float duration = Math.min(es.deathTime, 20.0F);
                proj.rotateZ((float) Math.toRadians(40.0F - 8000.0F / (duration + 200.0F)));
            }
            float hurt = es.hurtTime;
            if (hurt >= 0.0F && es.hurtDuration > 0) {   // duration guard: vanilla trusts it, we don't NaN
                hurt /= es.hurtDuration;
                hurt = Mth.sin(hurt * hurt * hurt * hurt * (float) Math.PI);
                float dir = es.hurtDir;
                float tilt = (float) (-hurt * 14.0 * mc.options.damageTiltStrength().get());
                proj.rotateY((float) Math.toRadians(-dir));
                proj.rotateZ((float) Math.toRadians(tilt));
                proj.rotateY((float) Math.toRadians(dir));
            }
        }
        if (es.isPlayer && mc.options.bobView().get()) {
            float walk = es.backwardsInterpolatedWalkDistance;
            float bob = es.bob;
            proj.translate(
                    Mth.sin(walk * (float) Math.PI) * bob * 0.5F,
                    -Math.abs(Mth.cos(walk * (float) Math.PI) * bob),
                    0.0F);
            proj.rotateZ((float) Math.toRadians(Mth.sin(walk * (float) Math.PI) * bob * 3.0F));
            proj.rotateX((float) Math.toRadians(Math.abs(Mth.cos(walk * (float) Math.PI - 0.2F) * bob) * 5.0F));
        }
        return proj;
    }

    private static float clamp01(float v) {
        return v < 0.0F ? 0.0F : (Math.min(v, 1.0F));
    }

    // Phase 0 item 6: each composite effect fails alone. First failure logs once and latches that
    // effect off for the session; every other effect keeps running. The outer catch around the
    // composite is infrastructure-only now (encoder/sampler/target setup).
    private static final java.util.Set<String> failedSections = new java.util.HashSet<>();

    private static boolean sectionOk(String name) {
        return !failedSections.contains(name);
    }

    private static void sectionFail(String name, Exception e) {
        if (failedSections.add(name)) {
            ElysiumAPI.LOGGER.warn("[Dragon Universe] {} failed; disabling that effect only "
                    + "(the rest of the look stack is unaffected).", name, e);
        }
    }

    private static void failOnce(String message, Exception e) {
        if (!warnedOnce) {
            warnedOnce = true;
            ElysiumAPI.LOGGER.warn("[Dragon Universe] {}", message, e);
        }
        setEnabled(false);
    }

    private interface PassSetup {
        void setup(RenderPass pass);
    }

    private static void runPass(CommandEncoder enc, String label, GpuTextureView output,
                                RenderPipeline pipeline, PassSetup setup) {
        try (RenderPass pass = enc.createRenderPass(
                () -> label, output, OptionalInt.empty(), null, OptionalDouble.empty())) {
            pass.setPipeline(pipeline);
            setup.setup(pass);
            pass.draw(0, 3);
        }
    }

    /** A lazily (re)allocated offscreen texture + view, recreated when the size changes. */
    private static final class PostTarget {
        private final String label;
        private final int usage;
        private GpuTexture texture;
        private GpuTextureView view;
        private int w = -1;
        private int h = -1;

        PostTarget(String label, int usage) {
            this.label = label;
            this.usage = usage;
        }

        /** @return true when the target was (re)allocated this call — its old contents are gone. */
        boolean ensure(int width, int height) {
            if (texture != null && w == width && h == height) {
                return false;
            }
            close();
            var device = RenderSystem.getDevice();
            texture = device.createTexture(() -> label, usage, TextureFormat.RGBA8, width, height, 1, 1);
            view = device.createTextureView(texture);
            // Fresh GL storage is undefined — clear it when legal so nothing reads garbage after a
            // resize. CommandEncoder.verifyColorTexture demands RENDER_ATTACHMENT + COPY_DST, so this
            // is a no-op for today's single-usage targets — safe: the render-attachment ones are fully
            // overwritten by their fullscreen pass each frame, the copy-dst ones by copyTextureToTexture
            // (ssrHistory's read-before-copy case is guarded by ssrHistoryValid). The NaN-capable float
            // targets (DUHdrTarget) carry both bits and always clear.
            int clearable = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST;
            if ((usage & clearable) == clearable) {
                RenderSystem.getDevice().createCommandEncoder().clearColorTexture(texture, 0);
            }
            w = width;
            h = height;
            return true;
        }

        void close() {
            // Deferred close (see DUGpuTrash): a resize can reallocate this target while ImGuiMC still
            // holds the old view for its deferred endFrame draw. Park it instead of closing now.
            DUGpuTrash.retire(texture, view);
            texture = null;
            view = null;
            w = -1;
            h = -1;
        }
    }
}
