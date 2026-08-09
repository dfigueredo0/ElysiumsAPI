package studio.elysium.api.render.post;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.mixin.FeatureRenderDispatcherAccessor;
import studio.elysium.api.mixin.LevelRendererAccessor;

/**
 * Planar reflections for calm horizontal water/ice (the SSR replacement for flat surfaces).
 * A mirror across a plane has a closed-form answer: mirror the camera through the plane, render the
 * scene again, that IS the reflection — no raymarch, no screen-space content limit, no temporal
 * filter, no ghosting. MC's calm water/ice share one Y-plane, so ONE half-res re-render serves every
 * flat surface in view. (Approach per the MIT mirror mod; math is ours for a horizontal plane.)
 *
 * <p>Mechanism = the {@link DUShadowPass} sun's-eye pattern with a mirrored camera instead of a light
 * camera: at the opaque/cutout terrain {@code render()} TAIL, re-invoke Sodium's render with the
 * globals UBO slice steered to mirrored matrices; during the nested {@code begin}/{@code end} our
 * color+depth FBO is bound instead ({@link #onSodiumBegin}/{@link #onSodiumEnd}).</p>
 *
 * <p>Mirror math (Sodium positions are camera-relative): world mirror across {@code y = h} composed
 * into camera space is one affine appended to the camera modelview —
 * {@code MV' = MV × [diag(1,-1,1) | (0, 2(h - camY), 0)]}. Projection unchanged. Mirroring flips
 * handedness, so the winding flips ({@code glFrontFace(GL_CW)} for the pass — raw GL is safe here,
 * Blaze3D never touches front-face state). Real-world geometry below the plane must not appear in
 * the reflection (it would float above the mirrored horizon): the injected terrain fsh discards
 * fragments with {@code d_WorldPos.y < du_ReflClipRel} while {@code du_ReflPass} is set.</p>
 *
 * <p>ponytail ceilings: camera render lists (geometry behind the camera missing from the reflection
 * — reuse the shadow pass's own-visible-set gather if it shows), one global plane at sea level
 * (elevated lakes fall back to whatever the sampler's miss path does), terrain only (no entities/sky
 * in the reflection; clear alpha 0 lets the sampler fall back to sky colors). All fail-soft.</p>
 */
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUPlanarReflection {

    public static boolean enabled = false;
    /** Reflection render scale relative to the main target (reflections tolerate blur). */
    public static float resolutionScale = 0.5F;
    /** Offset added to the auto plane height (sea level); water surfaces sit ~0.11 below the block top. */
    public static float planeOffset = -0.11F;
    /** Wave-normal UV distortion on the water's planar sample (ice samples straight). */
    public static float distort = 0.05F;
    /**
     * Render the local player into the reflection (private extract+submit — carries the P2-4
     * shared-model hazard: if the camera-view torso ever ghosts, turn this off).
     */
    public static boolean playerInReflection = true;
    /** Scale on the fresnel blend of the planar reflection into the water surface. */
    public static float strength = 1.0F;

    /** Texture unit on Sodium's terrain program (water 6/7, foliage 8, material 9 — stay clear). */
    private static final int TEX_UNIT = 10;

    private static final int GL_FRAMEBUFFER = 0x8D40;
    private static final int GL_FRAMEBUFFER_BINDING = 0x8CA6;
    private static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    private static final int GL_DEPTH_ATTACHMENT = 0x8D00;
    private static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;
    private static final int GL_DEPTH_COMPONENT24 = 0x81A6;
    private static final int GL_DEPTH_COMPONENT = 0x1902;
    private static final int GL_TEXTURE_2D = 0x0DE1;
    private static final int GL_SCISSOR_TEST = 0x0C11;
    private static final int GL_CW = 0x0900;
    private static final int GL_CCW = 0x0901;
    private static final float[] COLOR_CLEAR = {0.0F, 0.0F, 0.0F, 0.0F};
    private static final float[] DEPTH_CLEAR = {1.0F};
    private static final int USAGE_ALL = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT
            | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC;

    private static net.minecraft.client.renderer.SubmitNodeStorage playerStorage;
    private static GpuTexture colorTex;
    private static GpuTextureView colorViewObj;
    private static GpuTexture depthTex;
    private static GpuTextureView depthViewObj;
    private static ProjectionMatrixBuffer projBuffer;
    private static int fbo = 0;
    private static int w = -1;
    private static int h = -1;

    // Matrices of this frame's terrain re-invoke, reused by the entity re-flush so both draw in the
    // exact same mirrored space (P3). Valid while terrainDoneThisFrame.
    private static final Matrix4f frameProj = new Matrix4f();
    private static final Matrix4f frameMirroredMV = new Matrix4f();
    private static boolean terrainDoneThisFrame = false;

    private static boolean active = false;
    private static boolean clearedThisFrame = false;
    /** Sticky once a reflection has rendered (ImGui draws AFTER the per-frame reset — the shadow-map
     *  mapReady idiom; a per-frame flag here reads false by inspector time). */
    private static boolean ready = false;
    private static boolean failed = false;
    private static boolean warned = false;

    /** Current frame's plane height (world Y), cached at the first re-invoke for the shader binds. */
    private static float planeY = 0.0F;

    // FBO/viewport/scissor state saved across the nested draw.
    private static int savedFbo = 0;
    private static int savedVpW = 0;
    private static int savedVpH = 0;
    private static boolean savedScissor = false;

    private DUPlanarReflection() {}

    public static boolean isEnabled() {
        // Own Iris gate (mirrors DUShadowPass): the mirrored re-invoke must not fire into a frame
        // an Iris pack owns.
        return enabled && !failed
                && !studio.elysium.api.render.compat.DUIrisCompat.shaderPackActive();
    }

    /** True while the mirrored re-invoke is running — begin/end + face-cull hooks key off this. */
    public static boolean isActive() {
        return active;
    }

    /** Reflection color (null until a pass has run). Alpha 0 = no geometry (sky fallback). */
    public static GpuTextureView colorView() {
        return (ready && enabled) ? colorViewObj : null;
    }

    /** This frame's mirror plane world Y (valid when {@link #colorView()} is non-null). */
    public static float planeY() {
        return planeY;
    }

    public static void beginFrame() {
        clearedThisFrame = false;
        terrainDoneThisFrame = false;
    }

    public static void resetFailed() {
        failed = false;
        warned = false;
    }

    /**
     * Re-invoke Sodium terrain rendering from the camera mirrored across the water plane. Called at
     * the opaque/cutout terrain {@code render()} TAIL with that call's own arguments (same contract
     * as {@link DUShadowPass#renderFromSun}).
     */
    public static void renderReflection(Object renderer, Object originalMatrices, Object commandList,
                                        Object renderLists, Object pass, Object camera, Object fog,
                                        Object sampler, Object fogBuffer, Object texelBuffer) {
        if (failed) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        try {
            var main = mc.getMainRenderTarget();
            if (main.width <= 0 || main.height <= 0) {
                return;
            }
            ensureTarget(Math.max(1, (int) (main.width * resolutionScale)),
                    Math.max(1, (int) (main.height * resolutionScale)));
            if (fbo == 0) {
                return;
            }
            planeY = mc.level.getSeaLevel() + planeOffset;
            double camY = mc.gameRenderer.getMainCamera().position().y;
            // MV' = cameraMV × mirror affine (camera-relative space, see class doc).
            Matrix4f mirrored = new Matrix4f(DUShadowPass.duModelViewOf(originalMatrices))
                    .mul(new Matrix4f()
                            .translation(0.0F, (float) (2.0 * (planeY - camY)), 0.0F)
                            .scale(1.0F, -1.0F, 1.0F));
            Object matrices = DUShadowPass.duNewMatrices(renderer,
                    DUShadowPass.duProjOf(originalMatrices), mirrored);
            // Stash for the entity re-flush (same mirrored space, same frame).
            frameProj.set(DUShadowPass.duProjOf(originalMatrices));
            frameMirroredMV.set(mirrored);
            Object slice = DUShadowPass.duSteerGlobals(matrices, fog);
            if (slice == null) {
                return;     // world renderer not up yet; next frame
            }
            active = true;
            try {
                DUShadowPass.duInvokeRender(renderer, matrices, commandList, renderLists, pass,
                        camera, fog, sampler, slice, texelBuffer);
            } finally {
                active = false;
                DUShadowPass.duRestoreGlobals(originalMatrices, fog);
            }
            ready = true;
            terrainDoneThisFrame = true;
        } catch (Throwable t) {
            failed = true;
            active = false;
            if (!warned) {
                warned = true;
                ElysiumAPI.LOGGER.warn("[Dragon Universe] Planar reflection pass failed; disabled "
                        + "(SSR fallback unaffected).", t);
            }
        }
    }

    /**
     * Bind the reflection texture + knobs onto Sodium's terrain program at the translucent
     * {@code begin} TAIL (water/ice draw there). Runs whenever called so {@code du_PlanarEnabled}
     * reliably reads 0 when the pass is off/failed — the shader then falls back to SSR.
     */
    public static void bindSamplerUniforms() {
        int prog = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        if (prog == 0) {
            return;
        }
        boolean on = isEnabled() && ready && colorTex != null;
        uniform1f(prog, "du_PlanarEnabled", on ? 1.0F : 0.0F);
        if (!on) {
            return;
        }
        GlStateManager._activeTexture(GL13_TEXTURE0 + TEX_UNIT);
        GlStateManager._bindTexture(((GlTexture) colorTex).glId());
        GlStateManager._activeTexture(GL13_TEXTURE0);
        int loc = GL20C.glGetUniformLocation(prog, "du_PlanarTex");
        if (loc >= 0) {
            GL20C.glUniform1i(loc, TEX_UNIT);
        }
        uniform1f(prog, "du_PlanarDistort", distort);
        uniform1f(prog, "du_PlanarStrength", strength);
        // Camera-relative plane height for the per-fragment height correction (sandwich-gap fix).
        double camY = Minecraft.getInstance().gameRenderer.getMainCamera().position().y;
        uniform1f(prog, "du_PlanarPlaneRel", (float) (planeY - camY));
        // P3 sky fallback colors — the LIVE sky color (tracks day/night/sunset), not static knobs:
        // a fixed day-blue read wrong under the night sky. Horizon slightly lifted toward white,
        // matching how the real horizon reads against the zenith.
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null) {
            // 26.1: sky color lives in the environment-attribute system (ARGB int).
            int sky = mc.level.environmentAttributes().getValue(
                    net.minecraft.world.attribute.EnvironmentAttributes.SKY_COLOR,
                    mc.gameRenderer.getMainCamera().position(), null);
            float zr = net.minecraft.util.ARGB.red(sky) / 255.0F;
            float zg = net.minecraft.util.ARGB.green(sky) / 255.0F;
            float zb = net.minecraft.util.ARGB.blue(sky) / 255.0F;
            int locZ = GL20C.glGetUniformLocation(prog, "du_PlanarSkyZenith");
            if (locZ >= 0) {
                GL20C.glUniform3f(locZ, zr, zg, zb);
            }
            // Proportional lift (not additive): a flat +0.3 would glow at night.
            int locH = GL20C.glGetUniformLocation(prog, "du_PlanarSkyHorizon");
            if (locH >= 0) {
                GL20C.glUniform3f(locH, Math.min(1.0F, zr * 1.3F),
                        Math.min(1.0F, zg * 1.3F), Math.min(1.0F, zb * 1.3F));
            }
        }
    }

    private static final int GL13_TEXTURE0 = 0x84C0;

    /** Nested begin TAIL: bind our FBO, half-res viewport, winding flip, clip uniforms. */
    public static void onSodiumBegin() {
        savedFbo = GL11C.glGetInteger(GL_FRAMEBUFFER_BINDING);
        var main = Minecraft.getInstance().getMainRenderTarget();
        savedVpW = main.width;
        savedVpH = main.height;
        GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        GlStateManager._viewport(0, 0, w, h);
        savedScissor = GL11C.glIsEnabled(GL_SCISSOR_TEST);
        if (savedScissor) {
            GlStateManager._disableScissorTest();
        }
        GlStateManager._depthMask(true);
        if (!clearedThisFrame) {
            GL30C.glClearBufferfv(GL11C.GL_COLOR, 0, COLOR_CLEAR);
            GL30C.glClearBufferfv(GL11C.GL_DEPTH, 0, DEPTH_CLEAR);
            clearedThisFrame = true;
        }
        // Mirroring flips triangle winding; Blaze3D never touches front-face state, so raw GL is safe.
        GL11C.glFrontFace(GL_CW);
        // Below-plane discard for the injected terrain fsh (program is bound at begin TAIL).
        double camY = Minecraft.getInstance().gameRenderer.getMainCamera().position().y;
        int prog = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        if (prog != 0) {
            uniform1f(prog, "du_ReflPass", 1.0F);
            uniform1f(prog, "du_ReflClipRel", (float) (planeY - camY));
        }
    }

    /** Nested end HEAD: clear the pass uniform, restore winding/FBO/viewport/scissor. */
    public static void onSodiumEnd() {
        int prog = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        if (prog != 0) {
            uniform1f(prog, "du_ReflPass", 0.0F);
        }
        GL11C.glFrontFace(GL_CCW);
        if (savedScissor) {
            GlStateManager._enableScissorTest();
        }
        GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, savedFbo);
        GlStateManager._viewport(0, 0, savedVpW, savedVpH);
    }

    private static void ensureTarget(int width, int height) {
        if (fbo != 0 && width == w && height == h) {
            return;
        }
        close();
        GpuDevice device = RenderSystem.getDevice();
        colorTex = device.createTexture(() -> "DU planar refl", USAGE_ALL, TextureFormat.RGBA8, width, height, 1, 1);
        colorViewObj = device.createTextureView(colorTex);
        // Native depth texture (DEPTH32, the DUEntityShadow pattern): the raw-GL FBO attaches its
        // glId AND the entity re-flush can use it as outputDepthTextureOverride — entities then
        // depth-test against the mirrored terrain.
        depthTex = device.createTexture(() -> "DU planar refl depth",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
                TextureFormat.DEPTH32, width, height, 1, 1);
        depthViewObj = device.createTextureView(depthTex);
        int depthId = ((GlTexture) depthTex).glId();
        if (projBuffer == null) {
            projBuffer = new ProjectionMatrixBuffer("du planar refl");
        }
        fbo = GL30C.glGenFramebuffers();
        int prev = GL11C.glGetInteger(GL_FRAMEBUFFER_BINDING);
        GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        GL30C.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                ((GlTexture) colorTex).glId(), 0);
        GL30C.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depthId, 0);
        int status = GL30C.glCheckFramebufferStatus(GL_FRAMEBUFFER);
        GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, prev);
        if (status != GL_FRAMEBUFFER_COMPLETE) {
            ElysiumAPI.LOGGER.warn("[Dragon Universe] Planar reflection FBO incomplete (0x{}); disabled.",
                    Integer.toHexString(status));
            close();
            failed = true;
            return;
        }
        w = width;
        h = height;
    }

    public static void close() {
        ready = false;
        if (fbo != 0) {
            GL30C.glDeleteFramebuffers(fbo);
            fbo = 0;
        }
        DUGpuTrash.retire(colorTex, colorViewObj);
        DUGpuTrash.retire(depthTex, depthViewObj);
        colorTex = null;
        colorViewObj = null;
        depthTex = null;
        depthViewObj = null;
        w = -1;
        h = -1;
    }

    /**
     * P3 entities-in-reflection: re-flush this frame's collected entity/BE submit nodes with the
     * MIRRORED matrices into the reflection FBO (the {@link DUEntityShadow} re-flush pattern with a
     * mirror camera instead of a light camera). Fires at AfterOpaqueFeatures — after the camera's
     * entity flush (nodes collected, shared-model hazard past) and BEFORE the translucent terrain
     * pass where water/ice sample the reflection, so entities appear the same frame. Solid features
     * only (the shared storage carries no safe translucency — same trade as the entity shadow map);
     * first-person self is not in the shared storage, so your own reflection needs third person.
     */
    @SubscribeEvent
    static void onAfterOpaqueFeatures(RenderLevelStageEvent.AfterOpaqueFeatures event) {
        if (!isEnabled() || !terrainDoneThisFrame || depthViewObj == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        GpuBufferSlice prevProj = RenderSystem.getProjectionMatrixBuffer();
        ProjectionType prevType = RenderSystem.getProjectionType();
        GpuTextureView prevColorOverride = RenderSystem.outputColorTextureOverride;
        GpuTextureView prevDepthOverride = RenderSystem.outputDepthTextureOverride;
        Matrix4fStack mv = RenderSystem.getModelViewStack();
        boolean pushed = false;
        try {
            LevelRendererAccessor lr = (LevelRendererAccessor) mc.levelRenderer;
            var dispatcher = lr.elysiumapi$featureRenderDispatcher();
            MultiBufferSource.BufferSource buffers = lr.elysiumapi$renderBuffers().bufferSource();
            RenderSystem.setProjectionMatrix(projBuffer.getBuffer(frameProj), ProjectionType.PERSPECTIVE);
            mv.pushMatrix();
            pushed = true;
            mv.set(frameMirroredMV);
            RenderSystem.outputColorTextureOverride = colorViewObj;
            RenderSystem.outputDepthTextureOverride = depthViewObj;
            GL11C.glFrontFace(GL_CW);   // mirrored winding, same as the terrain re-invoke
            var acc = (FeatureRenderDispatcherAccessor) (Object) dispatcher;
            var renderBuffers = lr.elysiumapi$renderBuffers();
            // Private extract+submit with a PLANE CULL — the shared storage can't be filtered, and
            // re-flushing it mirrored also drew UNDERWATER entities as upside-down ghosts (a mirror
            // only shows what's above its plane; entity shaders have no below-plane discard like the
            // terrain inject). Only entities whose bounding box tops the plane reflect. Private
            // storage is also translucency-safe, so translucent-skinned mobs reflect too. Same
            // shared-model timing hazard as before — the player toggle gates the riskiest part.
            var camState = event.getLevelRenderState().cameraRenderState;
            if (playerStorage == null) {
                playerStorage = new net.minecraft.client.renderer.SubmitNodeStorage();
            }
            var edr = mc.getEntityRenderDispatcher();
            float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
            var pose = new com.mojang.blaze3d.vertex.PoseStack();
            try {
                for (net.minecraft.world.entity.Entity e : mc.level.entitiesForRendering()) {
                    if (e.getBoundingBox().maxY < planeY) {
                        continue;   // fully below the mirror plane — a mirror can't see it
                    }
                    if (e == mc.player && (!playerInReflection
                            || e.getBoundingBox().minY < planeY)) {
                        // Half-submerged self: below-plane body parts have no per-vertex clip, so
                        // they mirror up as huge close-camera slabs. Skip own reflection while
                        // intersecting the plane (swimming); standing above it reflects normally.
                        continue;
                    }
                    if (e.distanceToSqr(camState.pos.x, camState.pos.y, camState.pos.z) > 96.0 * 96.0) {
                        continue;   // ponytail: fixed reflection range; scale with render distance if it shows
                    }
                    var state = edr.extractEntity(e, pt);
                    edr.submit(state, camState,
                            state.x - camState.pos.x, state.y - camState.pos.y, state.z - camState.pos.z,
                            pose, playerStorage);
                }
                DUEntityShadow.flushForShadow(acc, playerStorage, buffers,
                        renderBuffers.outlineBufferSource(), renderBuffers.crumblingBufferSource(), true);
            } finally {
                playerStorage.clear();
            }
            buffers.endBatch();
        } catch (Throwable t) {
            if (!warned) {
                warned = true;
                ElysiumAPI.LOGGER.warn("[Dragon Universe] Planar entity re-flush failed; "
                        + "reflections stay terrain-only.", t);
            }
        } finally {
            GL11C.glFrontFace(GL_CCW);
            if (pushed) {
                mv.popMatrix();
            }
            RenderSystem.outputColorTextureOverride = prevColorOverride;
            RenderSystem.outputDepthTextureOverride = prevDepthOverride;
            RenderSystem.setProjectionMatrix(prevProj, prevType);
        }
    }

    private static void uniform1f(int prog, String name, float v) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform1f(loc, v);
        }
    }
}
