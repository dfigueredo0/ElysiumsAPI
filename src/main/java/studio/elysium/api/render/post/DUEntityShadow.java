package studio.elysium.api.render.post;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4fStack;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.core.DUShadowData;
import studio.elysium.api.mixin.LevelRendererAccessor;

/**
 * P2-4: entities + block-entities in the shadow map — a second, sun's-eye flush of this frame's
 * already-collected entity/BE submit nodes into an own depth target.
 *
 * <p><b>Mechanism:</b> 26.1 splits entity rendering into extract → submit (collect) → flush, and
 * the collected {@code SubmitNodeStorage} is NOT consumed by drawing — it survives, re-flushable,
 * until {@code clearSubmitNodes()}. At {@code RenderLevelStageEvent.AfterOpaqueFeatures} (fired
 * after the camera's solid flush, before the clear) we: bind our depth target via the Blaze3D
 * output overrides, swap the projection UBO to the sun's ortho and the model-view stack to the
 * sun's view rotation, and call {@code renderSolidFeatures() + endBatch()} again. Entity vertices
 * are baked camera-relative and unrotated, and our light matrices are camera-relative by
 * convention — so the collected geometry lands exactly in the terrain map's light space, no
 * translation fixups. {@code setupAnim} re-runs from immutable render state (deterministic), and
 * the dynamic-uniform ring buffers auto-grow — the second flush is non-destructive.</p>
 *
 * <p><b>Why an OWN map (not the terrain map):</b> the P2-3 distortion warp lives in the Sodium
 * terrain vertex shader; vanilla entity pipelines can't apply it, so entities render UNWARPED.
 * Mixing warped terrain + unwarped entities in one map would misalign everything — instead the
 * receiver samples this unwarped map with unwarped UVs alongside the warped terrain map and takes
 * the darker of the two. Same light VP as the terrain map, so depth semantics and biases are
 * shared. First-person hand is naturally excluded (separate, later submit cycle); the local player
 * body IS collected and casts.</p>
 *
 * <p>Cost-gated toggle (default OFF until verified): one extra tessellation + draw of visible
 * entities per frame. Fail-soft: any error disables entity shadows only.</p>
 */
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUEntityShadow {
    private DUEntityShadow() {}

    /** Entity map resolution — entities are sparse; half the terrain map's default is plenty. */
    private static final int RES = 2048;
    /**
     * Entity light-frustum half-extent (blocks). Much tighter than the terrain coverage — at the
     * terrain's 192-block coverage a mob spanned ~3 texels and its shadow washed out; at ±32 the
     * map resolves ~0.03 blocks/texel. Entities beyond this cast no shadow (soft cutoff via the
     * receiver's bounds check).
     */
    public static final float ENTITY_COVERAGE = 32.0F;

    private static GpuTexture depthTex;
    private static GpuTextureView depthView;
    private static GpuTexture colorTex;      // dummy color sink (entity pipelines write color)
    private static GpuTextureView colorView;
    private static ProjectionMatrixBuffer lightProjBuffer;
    private static net.minecraft.client.renderer.SubmitNodeStorage playerStorage;
    private static boolean warnedOnce = false;

    /** Set when the map was drawn this frame; the receiver gates its sample on this. */
    private static boolean freshThisFrame = false;

    // Scratch matrices: the entity map uses the terrain light space with clip xy tightened by
    // coverage/ENTITY_COVERAGE (z untouched — depth semantics stay shared with the terrain map).
    private static final org.joml.Matrix4f entityProj = new org.joml.Matrix4f();
    private static final org.joml.Matrix4f entityVP = new org.joml.Matrix4f();

    public static GpuTextureView view() {
        return depthView;
    }

    /** Raw map texture for the draw-time ICE_BODY bind (needs the GL id, not a view). */
    static GpuTexture mapTexture() {
        return depthTex;
    }

    /** The combined entity light view-projection (tightened clip), for the receiver UBO. */
    public static org.joml.Matrix4f viewProj() {
        return entityVP;
    }

    /** The entity map's world blocks-per-texel, for the receiver's entity-scaled bias. */
    public static float texelWorld() {
        return 2.0F * ENTITY_COVERAGE / RES;
    }

    public static boolean wasDrawnThisFrame() {
        return freshThisFrame && depthView != null;
    }

    /** Set once the map was cleared this frame (either handler may be the one to do it). */
    private static boolean mapClearedThisFrame = false;

    @SubscribeEvent
    public static void onAfterOpaqueFeatures(RenderLevelStageEvent.AfterOpaqueFeatures event) {
        // Per-frame reset (this stage fires first), then the ENTITY re-flush only. The player pass
        // runs later (AfterTranslucentFeatures): calling EntityRenderDispatcher.submit mid-frame
        // re-poses the SHARED layer models (jacket/cape) whose part-submits the camera flushes by
        // live reference — submitting before the camera's translucent flush ghosted the
        // third-person player's torso. The re-flush below never calls submit, so it's safe here.
        freshThisFrame = false;
        mapClearedThisFrame = false;
        // isEnabled (not the raw toggle): carries the failed latch AND the Iris gate — this pass
        // re-flushes entity submits with output overrides, which breaks under an Iris pipeline.
        if (!DUShadowPass.isEnabled() || !DUShadowData.entityShadows || !DUShadowPass.hasMap()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        runShadowFlush(mc, false, null);
    }

    @SubscribeEvent
    public static void onAfterTranslucentFeatures(RenderLevelStageEvent.AfterTranslucentFeatures event) {
        // Player pass — AFTER the camera has flushed everything that reads shared model/layer state,
        // so our submit's setupAnim side effects can no longer corrupt pending camera submits.
        if (!DUShadowPass.isEnabled() || !DUShadowData.playerShadow || !DUShadowPass.hasMap()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        runShadowFlush(mc, true, event.getLevelRenderState().cameraRenderState);
    }

    /**
     * Shared sun's-eye pass body: bind light matrices + output overrides, then either re-flush the
     * shared storage (entity mode) or extract+submit+flush the player privately (player mode).
     */
    private static void runShadowFlush(Minecraft mc, boolean playerMode,
                                       net.minecraft.client.renderer.state.level.CameraRenderState camState) {
        GpuBufferSlice prevProj = RenderSystem.getProjectionMatrixBuffer();
        ProjectionType prevType = RenderSystem.getProjectionType();
        GpuTextureView prevColorOverride = RenderSystem.outputColorTextureOverride;
        GpuTextureView prevDepthOverride = RenderSystem.outputDepthTextureOverride;
        Matrix4fStack mv = RenderSystem.getModelViewStack();
        boolean pushed = false;
        try {
            ensure();
            if (depthView == null) {
                return;
            }
            LevelRendererAccessor lr = (LevelRendererAccessor) mc.levelRenderer;
            FeatureRenderDispatcher dispatcher = lr.elysiumapi$featureRenderDispatcher();
            MultiBufferSource.BufferSource buffers = lr.elysiumapi$renderBuffers().bufferSource();

            if (!mapClearedThisFrame) {
                RenderSystem.getDevice().createCommandEncoder().clearDepthTexture(depthTex, 1.0);
                mapClearedThisFrame = true;
            }
            // Light space: the terrain map's proj/view (camera-relative, like the collected entity
            // vertices) with clip xy TIGHTENED to ±ENTITY_COVERAGE — much more texel density on the
            // entities that matter. z untouched, so depth semantics stay shared with the terrain map.
            float k = DUShadowPass.coverageBlocks / ENTITY_COVERAGE;
            entityProj.scaling(k, k, 1.0F).mul(DUShadowPass.lastLightProj());
            entityVP.scaling(k, k, 1.0F).mul(DUShadowPass.lastLightViewProj());
            RenderSystem.setProjectionMatrix(
                    lightProjBuffer.getBuffer(entityProj), ProjectionType.ORTHOGRAPHIC);
            mv.pushMatrix();
            pushed = true;
            mv.set(DUShadowPass.lastLightView());
            RenderSystem.outputColorTextureOverride = colorView;
            RenderSystem.outputDepthTextureOverride = depthView;

            var acc = (studio.elysium.api.mixin.FeatureRenderDispatcherAccessor) (Object) dispatcher;
            var renderBuffers = lr.elysiumapi$renderBuffers();
            var outline = renderBuffers.outlineBufferSource();
            var crumbling = renderBuffers.crumblingBufferSource();
            if (!playerMode) {
                // Re-flush this frame's collected entity/BE nodes — hand-picked features, NOT
                // renderSolidFeatures(): its particle renderer drives its own pass that ignores the
                // output overrides (light-space particle sprites splattered on the main frame).
                // Solid only: translucency is the private player pass's job.
                // Cost: translucent-skinned mobs (slimes) don't cast. // ponytail: revisit if missed
                flushForShadow(acc, dispatcher.getSubmitNodeStorage(), buffers, outline, crumbling, false);
            } else {
                // Player (both perspectives): excluded from vanilla extraction in first person, and
                // its translucent skin isn't covered by the solid-only shared flush in third —
                // extract + submit into a PRIVATE storage (never touches the camera pipeline) and
                // flush solid + translucent. Duplicate depth draw in third person is harmless.
                var state = mc.getEntityRenderDispatcher()
                        .extractEntity(mc.player, mc.getDeltaTracker().getGameTimeDeltaPartialTick(true));
                var pose = new com.mojang.blaze3d.vertex.PoseStack();
                mc.getEntityRenderDispatcher().submit(state, camState,
                        state.x - camState.pos.x, state.y - camState.pos.y, state.z - camState.pos.z,
                        pose, playerStorage);
                try {
                    flushForShadow(acc, playerStorage, buffers, outline, crumbling, true);
                } finally {
                    playerStorage.clear();
                }
            }
            buffers.endBatch();
            freshThisFrame = true;
        } catch (Throwable t) {
            DUShadowData.entityShadows = false;
            DUShadowData.playerShadow = false;
            if (!warnedOnce) {
                warnedOnce = true;
                ElysiumAPI.LOGGER.warn("[Dragon Universe] Entity shadow pass failed; entity shadows "
                        + "disabled (terrain shadows unaffected).", t);
            }
        } finally {
            RenderSystem.outputColorTextureOverride = prevColorOverride;
            RenderSystem.outputDepthTextureOverride = prevDepthOverride;
            if (pushed) {
                mv.popMatrix();
            }
            if (prevProj != null) {
                RenderSystem.setProjectionMatrix(prevProj, prevType);
            }
        }
    }

    /**
     * Depth-relevant subset of a feature flush: models/model-parts/items/custom. Translucent
     * variants (players' skin layers — which still write depth) only for {@code includeTranslucent}
     * — used solely on the PRIVATE player storage; re-rendering the SHARED storage's translucent
     * submits ghosted the third-person player in the main view. Skipped on purpose: particles (own
     * pass, ignores the output overrides — the "green stars" bug), vanilla blob shadows, flames,
     * leashes, name tags, text, block features.
     * <p>
     * Package-private: DUPlanarReflection re-flushes the same collected nodes with mirrored matrices. */
    static void flushForShadow(studio.elysium.api.mixin.FeatureRenderDispatcherAccessor acc,
                                       net.minecraft.client.renderer.SubmitNodeStorage storage,
                                       MultiBufferSource.BufferSource buffers,
                                       net.minecraft.client.renderer.OutlineBufferSource outline,
                                       MultiBufferSource.BufferSource crumbling,
                                       boolean includeTranslucent) {
        for (var collection : storage.getSubmitsPerOrder().values()) {
            acc.elysiumapi$modelFeatureRenderer().renderSolid(collection, buffers, outline, crumbling);
            acc.elysiumapi$modelPartFeatureRenderer().renderSolid(collection, buffers, outline, crumbling);
            acc.elysiumapi$itemFeatureRenderer().renderSolid(collection, buffers, outline);
            acc.elysiumapi$customFeatureRenderer().renderSolid(collection, buffers);
            if (includeTranslucent) {
                acc.elysiumapi$modelFeatureRenderer().renderTranslucent(collection, buffers, outline, crumbling);
                acc.elysiumapi$modelPartFeatureRenderer().renderTranslucent(collection, buffers, outline, crumbling);
                acc.elysiumapi$itemFeatureRenderer().renderTranslucent(collection, buffers, outline);
            }
        }
    }

    private static void ensure() {
        if (depthTex != null) {
            return;
        }
        var device = RenderSystem.getDevice();
        // COPY_DST is required by clearDepthTexture's usage verification (same lesson as the
        // ssrHistory clear incident — a missing bit throws, and the fail-soft catch then reads
        // as "the toggle won't stay on").
        depthTex = device.createTexture(() -> "DU entity shadow depth",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING
                        | GpuTexture.USAGE_COPY_DST,
                TextureFormat.DEPTH32, RES, RES, 1, 1);
        depthView = device.createTextureView(depthTex);
        colorTex = device.createTexture(() -> "DU entity shadow color sink",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                TextureFormat.RGBA8, RES, RES, 1, 1);
        colorView = device.createTextureView(colorTex);
        lightProjBuffer = new ProjectionMatrixBuffer("du entity shadow");
        playerStorage = new net.minecraft.client.renderer.SubmitNodeStorage();
    }

    public static void close() {
        DUGpuTrash.retire(depthTex, depthView);
        DUGpuTrash.retire(colorTex, colorView);
        depthTex = null;
        depthView = null;
        colorTex = null;
        colorView = null;
        if (lightProjBuffer != null) {
            lightProjBuffer.close();
            lightProjBuffer = null;
        }
        freshThisFrame = false;
    }
}
