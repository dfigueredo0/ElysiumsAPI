package studio.elysium.api.render.backend;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.ModList;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.core.DUShadowData;
import studio.elysium.api.render.post.DUEmissiveBuffer;
import studio.elysium.api.render.post.DUNormalBuffer;
import studio.elysium.api.render.post.DUShadowColorTarget;
import studio.elysium.api.render.post.DUShadowPass;
import studio.elysium.api.render.water.DUWater;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The Sodium-backed terrain integration. GLSL splices live in {@code SodiumShaderLoaderMixin},
 * MRT + uniform binds in {@code SodiumShaderChunkRendererMixin}; this class holds the sun's-eye
 * <b>re-invoke machinery</b> — the reflective second invocation of
 * {@code DefaultChunkRenderer.render} with light-space matrices steered through Sodium's globals
 * UBO ring, plus the own-visible-set gather and the FBO redirect hooks. The mixins are thin
 * triggers into the static methods here; {@link DUShadowPass} keeps the backend-neutral
 * orchestration (cascade matrices, depth targets, latches) that both producers share.
 *
 * <p>The shadow path here is <b>push-driven</b> (it only exists inside {@code render()}'s TAIL
 * with Sodium frame objects in hand), so {@link TerrainBackend#supportsTerrainDepthPull} stays
 * {@code false} — the pull seam is the vanilla backend's.</p>
 *
 * <p>Everything reflective is resolved lazily against Sodium 0.9.x shapes and fails soft: any
 * miss trips the {@link DUShadowPass} latches and the scene falls back to no DU shadows.</p>
 */
public final class SodiumTerrainBackend implements TerrainBackend {

    @Override
    public String id() {
        return "sodium";
    }

    @Override
    public boolean available() {
        return ModList.get().isLoaded("sodium");
    }

    @Override
    public boolean shaderReady() {
        // The normals MRT write is the base transform every other terrain feature builds on
        // (its latch trips on ANY vsh/fsh anchor mismatch, the shared failure mode).
        return DUNormalBuffer.shaderReady();
    }

    @Override
    public String statusSummary() {
        return "terrain backend: sodium"
                + " | normals " + ok(DUNormalBuffer.shaderReady())
                + " | emissive " + ok(DUEmissiveBuffer.shaderReady())
                + " | water " + ok(DUWater.shaderReady())
                + " | velocity " + ok(studio.elysium.api.render.post.DUVelocityBuffer.shaderReady());
    }

    private static String ok(boolean b) {
        return b ? "OK" : "NOT READY";
    }

    // ================================================================================================
    // Sun's-eye re-invoke machinery (moved bodily out of DUShadowPass — Phase 2 item 4 remainder).
    // ================================================================================================

    // ---- Raw GL enums (keep LWJGL constants out of call sites) -------------------------------------
    private static final int GL_FRAMEBUFFER = 0x8D40;
    private static final int GL_FRAMEBUFFER_BINDING = 0x8CA6;
    private static final int GL_DEPTH_BUFFER_BIT = 0x100;
    private static final int GL_SCISSOR_TEST = 0x0C11;
    private static final int GL_BLEND = 0x0BE2;
    private static final int GL_CURRENT_PROGRAM = 0x8B8D;
    private static final int GL_COLOR = 0x1800;          // glClearBufferfv buffer selector
    private static final int GL_DEPTH = 0x1801;
    private static final float[] TINT_COLOR_CLEAR = { 0.0F, 0.0F, 0.0F, 0.0F };
    private static final float[] TINT_DEPTH_CLEAR = { 1.0F };
    private static final int GL13_TEXTURE0 = 0x84C0;

    // ---- Per-pass GL state save/restore -----------------------------------------------------------
    private static int savedFbo = 0;
    private static int savedVpW = 0;
    private static int savedVpH = 0;
    private static boolean savedScissor = false;   // GL_SCISSOR_TEST enable state to restore after the draw

    // ---- Reflection into Sodium (resolved once, lazily; targets Sodium 0.9.x shapes) ---------------
    private static Method renderMethod;        // DefaultChunkRenderer.render(...10 args, 0.9.x...)
    private static Constructor<?> matricesCtor; // ChunkRenderMatrices(Matrix4fc, Matrix4fc)
    private static Method matricesProj;         // ChunkRenderMatrices.projection()
    private static Method matricesModelView;    // ChunkRenderMatrices.modelView()
    private static Method isTranslucentMethod;  // TerrainRenderPass.isTranslucent()
    // 0.9.x: render() IGNORES its ChunkRenderMatrices param — the draw's view-projection comes from
    // the u_Globals UBO slice passed alongside (bound in setupState). Light-space steering therefore
    // writes our light matrices through Sodium's own UniformBufferManager (a multi-slice ring built
    // for several updates per frame) and hands render() the returned slice.
    private static Method swrInstanceForUbm;    // SodiumWorldRenderer.instanceNullable()
    private static Field ubmField;              // SodiumWorldRenderer.uniformBufferManager
    private static Method ubmUpdate;            // UniformBufferManager.update(ChunkRenderMatrices, FogParameters)
    private static Method ubmGetSlice;          // UniformBufferManager.getUniformBuffer()
    private static Field ubmHasUpdated;         // UniformBufferManager.hasUpdatedThisFrame — update() no-ops when set

    // ---- Reflection for the own light-space gather (Bug A) ----------------------------------------
    // Builds a view-independent SortedRenderLists of every built section in the coverage box into our OWN
    // ChunkRenderList instances. We deliberately do NOT use Sodium's OcclusionCuller (it writes shared
    // RenderSection visibility state) nor its SectionCollector (its visit() resets/refills the region's
    // SHARED ChunkRenderList — region.getRenderList() — which Sodium's live camera lists still point at,
    // so it corrupts the cutout/translucent draw mid-frame: water/chunks vanish). Building our own lists
    // touches only read-only section/region accessors, so Sodium's camera render is untouched.
    private static Method swrInstanceNullable;  // SodiumWorldRenderer.instanceNullable()
    private static Field rsmField;              // SodiumWorldRenderer.renderSectionManager
    private static Field sectionStorageField;   // RenderSectionManager.renderSections (SectionStorage, 0.9.x)
    private static Field sectionMapField;       // QueuedSectionStorage.sections (Long2ReferenceMap, 0.9.x)
    private static Constructor<?> chunkListCtor; // ChunkRenderList(RenderRegion)  — our own instances
    private static Method chunkListReset;       // ChunkRenderList.reset(int frame) — 0.9.x dropped the sorted flag
    private static Method chunkListAdd;         // ChunkRenderList.add(int sectionIndex) — 0.9.x reads flags from the region
    private static Constructor<?> sortedListsCtor; // SortedRenderLists(ObjectArrayList) — package-private
    private static Constructor<?> backingListCtor; // the ctor's actual ObjectArrayList param type (no-arg)
    private static Method backingListAdd;          // that ObjectArrayList's add(Object)
    private static Method secCenterX, secCenterY, secCenterZ, secGetRegion, secGetIndex;
    private static Method regionGetCachedBatch;    // RenderRegion.getCachedBatch(TerrainRenderPass)
    private static Method batchClear;              // MultiDrawBatch.clear() — resets size + isFilled
    private static List<Object> shadowRegions;     // regions in this frame's list (for per-pass batch invalidation)
    private static boolean gatherReady = false;
    private static boolean gatherFailed = false;
    private static boolean gatherWarned = false;
    private static int shadowFrameCounter = 0;
    private static Object shadowRenderLists;    // cached own list for this frame (null = use camera list)
    private static boolean listBuiltThisFrame = false;

    // ---- State ------------------------------------------------------------------------------------
    private static boolean active = false;        // true while re-invoking render() from the sun's POV
    /** Which cascade the current re-invoke draws into (read by {@link #onSodiumBegin}). */
    private static int cascadeIndex = DUShadowPass.CASCADES - 1;
    private static boolean targetIsColor = false;       // true while the TRANSLUCENT re-invoke is active (pick the tint FBO)
    private static boolean colorClearedThisFrame = false; // tint depth+color cleared once per frame
    private static boolean savedBlend = false;           // GL_BLEND enable to restore after the tint draw
    private static boolean iceDepthActive = false;

    /** True while the sun's-eye re-invoke is running — the terrain begin/end + render hooks key off this. */
    public static boolean isActive() {
        return active;
    }

    /** True while the TRANSLUCENT re-invoke is running (the begin/end hooks bind the tint FBO + set du_ShadowPass). */
    public static boolean isTranslucentActive() {
        return active && (targetIsColor || iceDepthActive);
    }

    /** Per-frame reset, called from {@link DUShadowPass#beginFrame()} and {@link DUShadowPass#close()}:
     *  drops the cached own-visible-set list (sections belong to Sodium and may be freed) and re-arms
     *  the tint clear. */
    public static void resetFrameState() {
        colorClearedThisFrame = false;
        listBuiltThisFrame = false;
        shadowRenderLists = null;
        shadowRegions = null;
    }

    /**
     * Re-invoke Sodium terrain rendering from the sun's POV into the shadow depth map. Called from the
     * opaque terrain {@code render()} TAIL (once per frame) with that call's own arguments — we pass
     * them straight through, swapping only the matrices for a light-space orthographic projection.
     */
    public static void renderFromSun(Object renderer, Object originalMatrices, Object commandList,
                                     Object renderLists, Object pass, Object camera, Object fog, Object sampler,
                                     Object fogBuffer, Object texelBuffer) {
        if (!DUShadowPass.isEnabled()) {
            return;
        }
        try {
            ensureReflection(renderer);
            DUShadowPass.ensureTargets();
            if (!DUShadowPass.targetsReady()) {
                return;
            }
            // Capture the EXACT matrices that rendered the terrain depth (Sodium's own ChunkRenderMatrices)
            // so the receiver reconstructs world position consistently — this is what kills the shadow bob.
            DUShadowData.captureCameraBob(
                    (Matrix4fc) matricesProj.invoke(originalMatrices),
                    (Matrix4fc) matricesModelView.invoke(originalMatrices));
            // Build the light matrices once and cache the combined VP + sun so the receiver reuses the
            // exact same projection (no producer/receiver drift). Called per non-translucent pass
            // (opaque + cutout); the cached value is identical within a frame.
            DUShadowPass.computeCascadesNow();
            // Bug A: swap the camera's frustum-culled list for our own camera-centred coverage-box list
            // (built once per frame, reused for the opaque + cutout re-invokes), so occluders behind/beside
            // the camera still cast. Falls back to the camera list if disabled or the gather can't resolve.
            Object listsToUse = renderLists;
            boolean usedOwnList = false;
            if (DUShadowPass.ownVisibleSet) {
                if (!listBuiltThisFrame) {
                    shadowRenderLists = buildShadowList();
                    listBuiltThisFrame = true;
                }
                if (shadowRenderLists != null) {
                    listsToUse = shadowRenderLists;
                    usedOwnList = true;
                    // Invalidate THIS pass's cached draw batch on each of our regions so render() rebuilds it
                    // from our box list (else it reuses the camera's already-filled batch and ignores our
                    // list — that was "Bug A back").
                    clearShadowBatches(pass);
                }
            }
            active = true;
            try {
                // One re-invoke per cascade. Sodium's begin()/end() route into onSodiumBegin/End,
                // which bind cascade[cascadeIndex]'s FBO. The region draw batches are view-independent
                // (all-faces forced during the pass), so the first cascade fills them and the rest
                // reuse — the pre/post invalidation outside this loop is all that's needed.
                // 0.9.x light-space steering: render()'s matrices param is dead; the draw reads its VP
                // from the globals UBO slice written per cascade (camera restored in finally).
                for (int c = 0; c < DUShadowPass.CASCADES; c++) {
                    cascadeIndex = c;
                    Object matrices = matricesCtor.newInstance(
                            DUShadowPass.cascadeProj(c), DUShadowPass.cascadeView(c));
                    Object lightSlice = writeGlobalsSlice(matrices, fog);
                    if (lightSlice == null) {
                        return;     // world renderer not up yet; finally restores the camera slice
                    }
                    renderMethod.invoke(renderer, matrices, commandList, listsToUse, pass, camera, fog,
                            Boolean.FALSE, sampler, lightSlice, texelBuffer);
                }
            } finally {
                cascadeIndex = DUShadowPass.CASCADES - 1;
                active = false;
                // Put the CAMERA matrices back as the ring's newest slice — later camera passes this
                // frame re-fetch getUniformBuffer() and must not draw from the sun.
                restoreGlobalsSlice(originalMatrices, fog);
                // CRITICAL: the re-invoke just refilled those batches with OUR box geometry. Sodium caches
                // batches ACROSS frames (no per-frame clear while the camera is still), so leaving box
                // content in them makes the camera draw it as terrain next frame -> chunks/water "de-render"
                // until you move (which triggers Sodium's own list rebuild + clear). Re-invalidate so the
                // camera rebuilds each batch from its OWN intact list on its next pass.
                if (usedOwnList) {
                    clearShadowBatches(pass);
                }
            }
            DUShadowPass.markMapReady();
        } catch (Throwable t) {
            DUShadowPass.failOnce("sun's-eye shadow pass threw", t);
            // Make sure a throw mid-invoke never leaves us redirected.
            if (active) {
                active = false;
                try {
                    onSodiumEnd();
                } catch (Throwable ignored) {
                    // restoring is best-effort; the outer catch already disabled us
                }
            }
        }
    }

    /**
     * Stage D: re-invoke Sodium's TRANSLUCENT terrain pass from the sun's POV into the second target
     * ({@link DUShadowColorTarget}: nearest translucent depth + tint). Called from the translucent
     * {@code render()} TAIL (the opaque + cutout {@link #renderFromSun} already ran this frame, so the light
     * matrices + own-visible-set list are current). Blend off + depth-write on → the front-most translucent
     * occluder wins. The {@code du_ShadowPass} flag (bound at the nested translucent {@code begin}) makes the
     * injected shader emit a flat tint instead of the full water shading.
     *
     * <p>Fail-soft in its OWN scope: any failure self-disables colored shadows and never trips the opaque
     * latch, so Stage D going down can't take A/B/C with it.</p>
     */
    public static void renderTranslucentFromSun(Object renderer, Object originalMatrices, Object commandList,
                                                Object renderLists, Object pass, Object camera, Object fog,
                                                boolean originalSort, Object sampler, Object fogBuffer,
                                                Object texelBuffer, boolean depthMode) {
        if (depthMode ? (!DUShadowPass.isEnabled() || !DUShadowPass.iceCastsDepth)
                : !DUShadowPass.isColoredEnabled()) {
            return;
        }
        try {
            ensureReflection(renderer);
            if (!depthMode) {
                int res = Math.max(256, DUShadowPass.resolution);
                if (!DUShadowColorTarget.ensure(res)) {
                    DUShadowPass.markColoredFailed();
                    ElysiumAPI.LOGGER.warn("[Elysium's API] Colored-shadow target alloc failed; colored "
                            + "shadows disabled (re-enable the checkbox to retry).");
                    return;
                }
            }
            // Reuse the WIDEST cascade's matrices (computed by renderFromSun this frame), so the tint
            // map shares the EXACT projection the opaque map + receiver's colored block use.
            int widest = DUShadowPass.CASCADES - 1;
            cascadeIndex = widest;
            Object matrices = matricesCtor.newInstance(
                    DUShadowPass.cascadeProj(widest), DUShadowPass.cascadeView(widest));
            // Same 0.9.x steering as renderFromSun: the VP comes from the globals UBO slice.
            Object lightSlice = writeGlobalsSlice(matrices, fog);
            if (lightSlice == null) {
                return;
            }
            // SOLVED (2026-07-16 RenderDoc capture, Mesa/radeonsi): the old "glass wall" was the box list.
            // Sorted translucent sections (stained glass, depth-complex geometry) draw through PER-CAMERA
            // sorted index data, and Sodium only uploads sort data for camera-visible sections — the box
            // list's extra sections had stale sort data -> garbage indices into the region's shared vertex
            // arena (rasterized nothing on the Windows driver, terrain-colored junk on Mesa). Flat fluid
            // water survived either way (shared sequential quad index, no per-camera sort).
            //
            // So: replay the CAMERA's list (valid sort data), but REBUILD its batches under our re-invoke —
            // the cached camera batch was sliced with camera-facing face culling, which left only edge/corner
            // faces visible from the sun (partial tint). Invalidating the batch makes render() re-slice via
            // fillCommandBuffer, whose getVisibleFaces our mixin overrides to -1 (all faces) while active;
            // the sorted index data contains every face, culling is applied only at batch build. Invalidate
            // again after so the camera rebuilds its own culled batches next frame (batches persist across
            // frames — landmine #3). Tradeoff stands: only camera-visible translucent casts colored shadows.
            // With the sort flag fixed (originalSort forwarded), the view-independent BOX list works for
            // translucent too — glass casts colored shadows even when off-screen (no FOV cutoff). Falls
            // back to the camera list when the gather is unavailable.
            Object listsToUse = renderLists;
            boolean usedOwnList = false;
            if (DUShadowPass.ownVisibleSet) {
                if (!listBuiltThisFrame) {
                    shadowRenderLists = buildShadowList();
                    listBuiltThisFrame = true;
                }
                if (shadowRenderLists != null) {
                    listsToUse = shadowRenderLists;
                    usedOwnList = true;
                }
            }
            List<Object> tintRegions = usedOwnList || !tintAllFacesRebuild
                    ? List.of() : gatherListRegions(renderLists);
            if (!coloredDebugLogged) {
                coloredDebugLogged = true;
                ElysiumAPI.LOGGER.info("[Elysium's API] Colored shadow pass: {} camera-list region(s); "
                        + "tier-2 rebuild {}.", tintRegions.size(),
                        tintBatchReflectFailed ? "UNAVAILABLE (reflection failed)" : "active");
            }
            active = true;
            targetIsColor = !depthMode;
            iceDepthActive = depthMode;
            try {
                // Box list: invalidate its regions' batches so render() rebuilds from OUR list (and
                // re-slices all faces via the getVisibleFaces override). Camera list: same rebuild on
                // the camera's regions. Either way the rebuild must run under the CAMERA's sort flag —
                // hardcoding FALSE (the opaque map's 0.8-era choice) filled sorted-translucent sections
                // via the unsorted path = empty/garbage batches (the original "glass wall").
                if (usedOwnList) {
                    clearShadowBatches(pass);
                } else {
                    clearRegionBatches(tintRegions, pass);
                }
                renderMethod.invoke(renderer, matrices, commandList, listsToUse, pass, camera, fog,
                        originalSort, sampler, lightSlice, texelBuffer);
            } finally {
                active = false;
                targetIsColor = false;
                iceDepthActive = false;
                restoreGlobalsSlice(originalMatrices, fog);
                if (usedOwnList) {
                    clearShadowBatches(pass);
                } else {
                    clearRegionBatches(tintRegions, pass);
                }
            }
            if (!depthMode) {
                DUShadowPass.markColoredMapReady();
                // Capture the EXACT VP this map was drawn with + the camera it was relative to.
                // The draw-time consumers read the map NEXT frame (it renders at translucent TAIL,
                // after they drew); projecting with next frame's du_SunVP made the lookup miss by
                // the camera delta — the colored tint jitter. They use this VP, camera-shift-
                // adjusted at bind time, instead (the entity-map pattern).
                lastColoredVP.set(DUShadowPass.cascadeViewProj(widest));
                Vec3 camPos = Minecraft.getInstance().gameRenderer.getMainCamera().position();
                lastColoredCamX = camPos.x;
                lastColoredCamY = camPos.y;
                lastColoredCamZ = camPos.z;
                hasColoredVP = true;
            }
        } catch (Throwable t) {
            DUShadowPass.coloredFailOnce("translucent (colored) shadow pass threw", t);
            if (active) {
                active = false;
                targetIsColor = false;
                iceDepthActive = false;
                try {
                    onSodiumEnd();
                } catch (Throwable ignored) {
                    // best-effort restore; colored shadows already disabled
                }
            }
        }
    }

    // ---- Camera-list batch invalidation (colored-shadow tier 2) -----------------------------------
    // Own reflection scope: the colored path must not depend on the opaque gather's reflection state.
    private static Method tintListsIterator;   // ChunkRenderListIterable.iterator(boolean)
    private static Method tintListGetRegion;   // ChunkRenderList.getRegion()
    private static Method tintRegionBatch;     // RenderRegion.getCachedBatch(TerrainRenderPass)
    private static Method tintBatchClear;      // MultiDrawBatch.clear()
    private static boolean tintBatchReflectFailed = false;
    private static boolean coloredDebugLogged = false;
    /** A/B switch for the tier-2 all-faces batch rebuild — off = tier-1 behavior (reuse the camera's
     *  culled batch; partial corner tint but known-working). For live bisecting a dead tint map. */
    public static boolean tintAllFacesRebuild = true;

    /** Collect the {@code RenderRegion}s referenced by a camera {@code ChunkRenderListIterable}.
     *  Best-effort: any reflection miss disables the tier-2 rebuild (colored shadows fall back to the
     *  partial camera-facing tint) rather than failing the pass. */
    private static List<Object> gatherListRegions(Object lists) {
        if (tintBatchReflectFailed || lists == null) {
            return List.of();
        }
        try {
            if (tintListsIterator == null) {
                tintListsIterator = lists.getClass().getMethod("iterator", boolean.class);
                tintListsIterator.setAccessible(true);
            }
            List<Object> regions = new ArrayList<>();
            Iterator<?> it = (Iterator<?>) tintListsIterator.invoke(lists, false);
            while (it != null && it.hasNext()) {
                Object list = it.next();
                if (list == null) {
                    continue;
                }
                if (tintListGetRegion == null) {
                    tintListGetRegion = list.getClass().getMethod("getRegion");
                }
                Object region = tintListGetRegion.invoke(list);
                if (region != null) {
                    regions.add(region);
                }
            }
            return regions;
        } catch (Throwable t) {
            tintBatchReflectFailed = true;
            ElysiumAPI.LOGGER.warn("[Elysium's API] Colored-shadow batch rebuild unavailable "
                    + "(camera-list reflection failed); tint stays partial (camera-facing faces only).", t);
            return List.of();
        }
    }

    /** Invalidate the given regions' cached batch for {@code pass} (see the tier-2 comment at the
     *  translucent re-invoke). Best-effort per region. */
    private static void clearRegionBatches(List<Object> regions, Object pass) {
        if (tintBatchReflectFailed || regions.isEmpty()) {
            return;
        }
        try {
            if (tintRegionBatch == null) {
                Class<?> passClass = Class.forName(
                        "net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass");
                tintRegionBatch = regions.getFirst().getClass().getMethod("getCachedBatch", passClass);
            }
            for (Object region : regions) {
                Object batch = tintRegionBatch.invoke(region, pass);
                if (batch == null) {
                    continue;
                }
                if (tintBatchClear == null) {
                    tintBatchClear = batch.getClass().getMethod("clear");
                }
                tintBatchClear.invoke(batch);
            }
        } catch (Throwable t) {
            tintBatchReflectFailed = true;
            ElysiumAPI.LOGGER.warn("[Elysium's API] Colored-shadow batch invalidation failed; "
                    + "tint stays partial (camera-facing faces only).", t);
        }
    }

    /**
     * Invalidate the cached per-pass draw batch on each of our shadow regions, so the next consumer of that
     * batch rebuilds it from its own {@code ChunkRenderList}. Called BOTH before our re-invoke (so render()
     * fills the batch from our box list) AND after (so the camera, which caches batches across frames,
     * rebuilds from its own intact list next frame instead of drawing our box geometry as terrain).
     * Best-effort per region — a clear failure just leaves a region's batch to be rebuilt by Sodium anyway.
     */
    private static void clearShadowBatches(Object pass) {
        if (shadowRegions == null || regionGetCachedBatch == null) {
            return;
        }
        for (Object region : shadowRegions) {
            try {
                Object batch = regionGetCachedBatch.invoke(region, pass);
                if (batch != null) {
                    batchClear.invoke(batch);
                }
            } catch (Throwable ignored) {
                // best-effort; Sodium will rebuild this region's batch from its own list regardless
            }
        }
    }

    /** Reflectively read {@code TerrainRenderPass.isTranslucent()}; on failure, treat as translucent (skip). */
    public static boolean isTranslucent(Object pass) {
        if (pass == null) {
            return true;
        }
        try {
            if (isTranslucentMethod == null) {
                isTranslucentMethod = pass.getClass().getMethod("isTranslucent");
            }
            return (boolean) isTranslucentMethod.invoke(pass);
        } catch (Throwable t) {
            return true;
        }
    }

    // ---- Sodium begin/end redirect (called from SodiumShaderChunkRendererMixin while active) ------

    /**
     * At the terrain {@code begin()} TAIL during the sun's-eye re-invoke: save the main FBO + viewport,
     * bind our depth-only FBO, size the viewport to the shadow map, and clear depth. The light-space
     * geometry then draws its depth into our map instead of the main target.
     */
    public static void onSodiumBegin() {
        // Save the bound FBO (raw read; doesn't touch the cache), then change binding/viewport/depth
        // THROUGH GlStateManager so Blaze3D's + Sodium's cached state stays in sync. Binding our FBO with
        // raw GL would desync the cache and silently redirect every later pass (cutout/translucent/clouds)
        // to this depth-only target — i.e. make them vanish. The viewport to restore is the main target's
        // (querying GL_VIEWPORT here throws a spurious INVALID_ENUM on this driver, so read the dims instead).
        savedFbo = GL11C.glGetInteger(GL_FRAMEBUFFER_BINDING);
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        savedVpW = main.width;
        savedVpH = main.height;
        // Stage D: the translucent re-invoke targets the tint FBO (depth + color); everything else the
        // current cascade's depth-only FBO. All are the same resolution (allocatedResolution).
        int targetFbo = targetIsColor ? DUShadowColorTarget.fbo() : DUShadowPass.fbo(cascadeIndex);
        GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
        int allocRes = DUShadowPass.allocatedResolution();
        GlStateManager._viewport(0, 0, allocRes, allocRes);
        // Disable the scissor test for the duration: MC/Sodium leave it set to the MAIN target's rect, and
        // both glClear and the terrain draws honour it. Our shadow map is larger than the main framebuffer,
        // so an inherited scissor clips the clear + the geometry to a main-sized sub-rectangle — leaving the
        // rest of the map a stale/uncleared "plate" (a hard, camera-relative seam, since the map is
        // camera-centred). Read the enable flag raw (glIsEnabled doesn't desync the cache like the
        // GL_VIEWPORT query does); toggle THROUGH GlStateManager so Blaze3D's cache stays in sync.
        savedScissor = GL11C.glIsEnabled(GL_SCISSOR_TEST);
        if (savedScissor) {
            GlStateManager._disableScissorTest();
        }
        GlStateManager._depthMask(true);         // write depth; for the tint pass this overrides Sodium's
                                                 // translucent depthMask(false) so the nearest surface wins.
        if (targetIsColor) {
            // Tint pass: blend OFF (raw nearest tint, not alpha-blended), clear depth→1 + color→0 once/frame.
            savedBlend = GL11C.glIsEnabled(GL_BLEND);
            if (savedBlend) {
                GlStateManager._disableBlend();
            }
            if (!colorClearedThisFrame) {
                // Scissor is already disabled above; depth-mask is on. Clear the two attachments directly
                // (the DUWaterGbuffer idiom) — color0→0, depth→1 — without touching global clear state.
                GL30C.glClearBufferfv(GL_COLOR, 0, TINT_COLOR_CLEAR);
                GL30C.glClearBufferfv(GL_DEPTH, 0, TINT_DEPTH_CLEAR);
                colorClearedThisFrame = true;
            }
            // No polygon offset on the tint pass (translucent surfaces are thin; the receiver biases instead).
        } else {
            // Opaque/cutout depth pass: clear each cascade once per frame (opaque clears, cutout
            // accumulates with LEQUAL, entities flush into cascade 0 later), cast bias.
            if (DUShadowPass.cascadeNeedsClear(cascadeIndex)) {
                GlStateManager._clear(GL_DEPTH_BUFFER_BIT);
                DUShadowPass.markCascadeCleared(cascadeIndex);
            }
            GlStateManager._polygonOffset(DUShadowPass.leafBiasFactor, DUShadowPass.leafBiasUnits);
            GlStateManager._enablePolygonOffset();
        }
        int mapProg = GL11C.glGetInteger(GL_CURRENT_PROGRAM);
        if (mapProg != 0) {
            // Map-draw flag + camera-relative sea level: the fsh discards underwater foliage
            // (kelp/seagrass, matId 5) from the map, so the receiver no longer needs the 2-block
            // "kelp margin" that was culling every caster within 2 light-blocks of the water
            // surface (1-block floes, the near zone of every spire shadow).
            uniform1f(mapProg, "du_ShadowMapDraw", 1.0F);
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) {
                double camY = mc.gameRenderer.getMainCamera().position().y;
                uniform1f(mapProg, "du_ShadowSeaRel",
                        (float) (mc.level.getSeaLevel() - 0.05 - camY));
            }
        }
    }

    /** At the terrain {@code end()} HEAD during the re-invoke: restore the main FBO + viewport (cached). */
    public static void onSodiumEnd() {
        // Reset the map-draw flag — the program is still bound at end HEAD, and a stale flag would
        // keep discarding underwater foliage in the normal terrain passes.
        int mapProg = GL11C.glGetInteger(GL_CURRENT_PROGRAM);
        if (mapProg != 0) {
            uniform1f(mapProg, "du_ShadowMapDraw", 0.0F);
        }
        if (targetIsColor) {
            // Restore Sodium's translucent defaults: blend on, no depth write.
            if (savedBlend) {
                GlStateManager._enableBlend();
            }
            GlStateManager._depthMask(false);
        } else {
            GlStateManager._disablePolygonOffset();
        }
        if (savedScissor) {
            GlStateManager._enableScissorTest();   // restore whatever MC/Sodium had (box untouched)
        }
        GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, savedFbo);
        GlStateManager._viewport(0, 0, savedVpW, savedVpH);
    }

    /** Per-pass flag, bound at EVERY Sodium begin: 1 only for the translucent layer. Gates the
     *  draw-time ICE shadow so opaque packed/blue ice (also matId 2) never runs it with the
     *  stale per-frame sun uniforms left on the shared program by the previous translucent pass. */
    public static void bindTranslucentPassFlag(boolean translucent) {
        int prog = GL11C.glGetInteger(GL_CURRENT_PROGRAM);
        if (prog != 0) {
            uniform1f(prog, "du_TranslucentPass", translucent ? 1.0F : 0.0F);
        }
    }

    /**
     * Bind the Stage-D flags onto Sodium's currently-bound terrain program (called at the translucent
     * {@code begin} TAIL, same idiom as {@code DUWater.bindWaterUniforms}). {@code du_ShadowPass} self-sets
     * from {@link #isTranslucentActive()} — 1 inside the nested tint re-invoke, 0 for the normal translucent
     * draw — so the injected shader emits a flat tint only during the shadow pass and is inert otherwise.
     */
    public static void bindColoredShadowUniforms() {
        int prog = GL11C.glGetInteger(GL_CURRENT_PROGRAM);
        if (prog == 0) {
            return;
        }
        int widest = DUShadowPass.CASCADES - 1;
        uniform1f(prog, "du_ShadowPass", isTranslucentActive() ? 1.0F : 0.0F);
        uniform1f(prog, "du_ShadowIceDepth", (active && iceDepthActive) ? 1.0F : 0.0F);
        uniform1f(prog, "du_WaterColoredShadows", DUShadowData.waterColoredShadows ? 1.0F : 0.0F);
        uniform1f(prog, "du_ColoredWaterOpacity", DUShadowData.coloredWaterOpacity);

        // Draw-time ice shadows: bind the sun map + light matrices for the ICE_BODY sampler.
        // Never while a re-invoke is active (the map is the render target then — feedback loop).
        boolean sunOn = !active && DUShadowPass.isEnabled() && DUShadowPass.iceCastsDepth
                && DUShadowPass.hasMap() && DUShadowPass.texId(widest) != 0
                && !studio.elysium.api.render.compat.DUIrisCompat.shaderPackActive();
        uniform1f(prog, "du_SunShadowOn", sunOn ? 1.0F : 0.0F);
        if (sunOn) {
            // Draw-time paths pin to the WIDEST cascade (identical depth semantics; old single-map
            // behavior). Ice self-depth also draws into it.
            // RAW GL on the untracked unit (same idiom as the entity/colored maps below).
            org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0 + SUN_MAP_UNIT);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, DUShadowPass.texId(widest));
            org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0);
            int loc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, "du_SunShadowMap");
            if (loc >= 0) {
                org.lwjgl.opengl.GL20C.glUniform1i(loc, SUN_MAP_UNIT);
            }
            loc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, "du_SunVP");
            if (loc >= 0) {
                DUShadowPass.lastLightViewProj().get(sunVpBuf);
                org.lwjgl.opengl.GL20C.glUniformMatrix4fv(loc, false, sunVpBuf);
            }
            org.joml.Vector3f sunDir = DUShadowPass.lastSunDir();
            uniform3f(prog, "du_SunDirW", sunDir.x, sunDir.y, sunDir.z);
            uniform3f(prog, "du_SunTint", DUShadowData.tint.x, DUShadowData.tint.y, DUShadowData.tint.z);
            uniform1f(prog, "du_SunStr",
                    Math.min(1.0F, DUShadowData.strength * DUShadowData.iceShadowStrength));
            uniform1f(prog, "du_SunGate", Math.clamp((sunDir.y - 0.05F) / 0.15F, 0.0F, 1.0F));
            uniform1f(prog, "du_SunTexelW",
                    2.0F * DUShadowPass.coverageBlocks / Math.max(1, DUShadowPass.resolution));
            uniform1f(prog, "du_SunPcfRadius", DUShadowData.pcfRadius);
            uniform1f(prog, "du_SunDrawSoftScale", Math.max(1.0F, DUShadowData.drawSoftScale));
            uniform1f(prog, "du_SunDepthRange", Math.max(32.0F, DUShadowPass.lastDepthRange));

            // Entity/player casters for ice sides: entities flush into CASCADE 0 now (the tight near
            // map), so the "entity map" the draw-time sampler sees is cascade 0. Player-only mode
            // draws at AfterTranslucentFeatures, so this samples last frame's map — invisible lag.
            boolean entOn = (DUShadowData.entityShadows || DUShadowData.playerShadow)
                    && DUShadowPass.texId(0) != 0;
            uniform1f(prog, "du_SunEntityOn", entOn ? 1.0F : 0.0F);
            if (entOn) {
                // RAW GL: GlStateManager.TEXTURES only tracks units 0-11 — unit 12 through it throws
                // AIOOBE (swallowed by the mixin's catch, leaving the active unit stuck at 12 and the
                // map unbound). Raw calls on a unit it can never touch can't desync its cache, as
                // long as the active unit is restored to the value it believes (0).
                org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0 + SUN_ENTITY_MAP_UNIT);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, DUShadowPass.texId(0));
                org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0);
                int eloc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, "du_SunEntityMap");
                if (eloc >= 0) {
                    org.lwjgl.opengl.GL20C.glUniform1i(eloc, SUN_ENTITY_MAP_UNIT);
                }
                eloc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, "du_SunEntityVP");
                if (eloc >= 0) {
                    DUShadowPass.cascadeViewProj(0).get(sunVpBuf);
                    org.lwjgl.opengl.GL20C.glUniformMatrix4fv(eloc, false, sunVpBuf);
                }
                uniform1f(prog, "du_SunEntityTexelW", DUShadowPass.cascadeTexelWorld(0));
            }
        }

        // Stage D colored maps on the DRAW-TIME path (composite returns identity on covered pixels
        // before its colored sample, so ice/water tint themselves). sunOn already carries the
        // !active guard — never bound during the colored re-invoke; and when off, units 13/14 are
        // explicitly unbound so the re-invoke's own attachments are never live on sampler units
        // (framebuffer-feedback hazard). The map is ONE FRAME OLD (drawn at translucent TAIL, read
        // at the next frame's translucent draw) — so the lookup projects through du_ColoredVP: the
        // VP the map was actually drawn with, shifted by the camera delta since. Same world point →
        // same texel every frame → no tint jitter. (Drawing the map at HEAD instead broke the
        // camera's sorted-translucent batches — see DefaultChunkRendererMixin.)
        boolean colOn = sunOn && DUShadowPass.isColoredEnabled() && DUShadowPass.hasColoredMap()
                && hasColoredVP && DUShadowColorTarget.depthId() != 0;
        uniform1f(prog, "du_ColoredOn", colOn ? 1.0F : 0.0F);
        // RAW GL: GlStateManager.TEXTURES only tracks units 0-11 (same idiom as the entity map).
        org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0 + COLORED_DEPTH_UNIT);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, colOn ? DUShadowColorTarget.depthId() : 0);
        org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0 + COLORED_TINT_UNIT);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, colOn ? DUShadowColorTarget.colorId() : 0);
        org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0);
        if (colOn) {
            int cloc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, "du_ColoredDepthMap");
            if (cloc >= 0) {
                org.lwjgl.opengl.GL20C.glUniform1i(cloc, COLORED_DEPTH_UNIT);
            }
            cloc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, "du_ColoredTintMap");
            if (cloc >= 0) {
                org.lwjgl.opengl.GL20C.glUniform1i(cloc, COLORED_TINT_UNIT);
            }
            cloc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, "du_ColoredVP");
            if (cloc >= 0) {
                // The stored VP maps positions relative to the camera the map was drawn at; this
                // frame's d_WorldPos is relative to the CURRENT camera. rel_old = rel_now + delta,
                // so right-multiply a translation by the camera delta.
                Vec3 cur = Minecraft.getInstance().gameRenderer.getMainCamera().position();
                new org.joml.Matrix4f(lastColoredVP)
                        .translate((float) (cur.x - lastColoredCamX),
                                   (float) (cur.y - lastColoredCamY),
                                   (float) (cur.z - lastColoredCamZ))
                        .get(sunVpBuf);
                org.lwjgl.opengl.GL20C.glUniformMatrix4fv(cloc, false, sunVpBuf);
            }
            uniform1f(prog, "du_ColoredStr", DUShadowData.coloredStrength);
            uniform1f(prog, "du_ColoredTaps", Math.max(1, DUShadowData.coloredFilterTaps));
            uniform1f(prog, "du_ColoredRadius", DUShadowData.coloredFilterRadius);
        }
    }

    // DU raw-GL unit block: 12 entity map, 13/14 colored maps, 15 foliage mask, 16-19 water,
    // 20 material atlas, 21 sun map — all outside GlStateManager's tracked 0-11 range, all bound
    // raw (a cached bind silently no-ops once anything raw-binds its unit behind the cache).
    private static final int SUN_MAP_UNIT = 21;
    private static final int SUN_ENTITY_MAP_UNIT = 12;
    private static final int COLORED_DEPTH_UNIT = 13;
    private static final int COLORED_TINT_UNIT = 14;
    /** The VP the colored maps were last drawn with + the camera position it was relative to —
     *  bound (camera-shift-adjusted) as {@code du_ColoredVP} for the draw-time colored lookup. */
    private static final org.joml.Matrix4f lastColoredVP = new org.joml.Matrix4f();
    private static double lastColoredCamX;
    private static double lastColoredCamY;
    private static double lastColoredCamZ;
    private static boolean hasColoredVP = false;
    private static final float[] sunVpBuf = new float[16];

    private static void uniform3f(int prog, String name, float x, float y, float z) {
        int loc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            org.lwjgl.opengl.GL20C.glUniform3f(loc, x, y, z);
        }
    }

    private static void uniform1f(int prog, String name, float v) {
        int loc = org.lwjgl.opengl.GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            org.lwjgl.opengl.GL20C.glUniform1f(loc, v);
        }
    }

    // ---- Reflection resolution --------------------------------------------------------------------

    private static void ensureReflection(Object renderer) throws Exception {
        if (renderMethod != null && matricesCtor != null) {
            return;
        }
        // render(...) — the only 10-arg method named "render" on DefaultChunkRenderer (Sodium 0.9.x:
        // matrices, commandList, renderLists, pass, camera, fog, useBlockFaceCulling, sampler,
        // fogBuffer, texelBuffer). On any other arity the mixin wouldn't have applied anyway.
        Method found = null;
        for (Method m : renderer.getClass().getMethods()) {
            if (m.getName().equals("render") && m.getParameterCount() == 10) {
                found = m;
                break;
            }
        }
        if (found == null) {
            throw new NoSuchMethodException("DefaultChunkRenderer.render(10 args) not found");
        }
        found.setAccessible(true);
        renderMethod = found;

        Class<?> matricesClass = Class.forName(
                "net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices");
        // The record's canonical (Matrix4fc, Matrix4fc) constructor + its accessors.
        Constructor<?> ctor = matricesClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        matricesCtor = ctor;
        matricesProj = matricesClass.getMethod("projection");
        matricesModelView = matricesClass.getMethod("modelView");

        String base = "net.caffeinemc.mods.sodium.client.";
        Class<?> swrClass = Class.forName(base + "render.SodiumWorldRenderer");
        Class<?> ubmClass = Class.forName(base + "render.chunk.UniformBufferManager");
        Class<?> fogClass = Class.forName(base + "util.FogParameters");
        swrInstanceForUbm = swrClass.getMethod("instanceNullable");
        ubmField = swrClass.getDeclaredField("uniformBufferManager");
        ubmField.setAccessible(true);
        ubmUpdate = ubmClass.getMethod("update", matricesClass, fogClass);
        ubmGetSlice = ubmClass.getMethod("getUniformBuffer");
        ubmHasUpdated = ubmClass.getDeclaredField("hasUpdatedThisFrame");
        ubmHasUpdated.setAccessible(true);
    }

    /**
     * Write the given matrices into Sodium's globals UBO ring and return the fresh slice — on 0.9.x
     * this slice IS the view-projection steering (render() never reads its matrices parameter).
     * {@code update()} no-ops behind a once-per-frame flag (the camera already updated), so the flag
     * is cleared first. ⚠ getUniformBuffer() now returns OUR slice for the rest of the frame, and
     * later camera passes re-fetch it — every light-space write MUST be paired with a camera-matrices
     * restore write after the re-invoke, or the camera's next terrain pass draws from the sun.
     * Sodium fills the fog/texel/fade fields itself, so alpha-tested foliage keeps rasterizing.
     */
    private static Object writeGlobalsSlice(Object matrices, Object fog) throws Exception {
        Object swr = swrInstanceForUbm.invoke(null);
        if (swr == null) {
            return null;
        }
        Object ubm = ubmField.get(swr);
        if (ubm == null) {
            return null;
        }
        ubmHasUpdated.setBoolean(ubm, false);
        ubmUpdate.invoke(ubm, matrices, fog);
        return ubmGetSlice.invoke(ubm);
    }

    /** Best-effort camera-globals restore after a re-invoke (see {@link #writeGlobalsSlice}). */
    private static void restoreGlobalsSlice(Object cameraMatrices, Object fog) {
        try {
            writeGlobalsSlice(cameraMatrices, fog);
        } catch (Throwable t) {
            // If the restore fails the camera's remaining passes this frame would draw from the sun —
            // disable ourselves so the next frame is clean rather than visibly broken.
            DUShadowPass.failOnce("camera globals restore failed", t);
        }
    }

    // ---- Own light-space section gather (Bug A) ---------------------------------------------------

    /** Resolve the Sodium handles for the own-visible-set gather, once. Sets {@link #gatherReady}. */
    private static void ensureGatherReflection() throws Exception {
        if (gatherReady) {
            return;
        }
        String P = "net.caffeinemc.mods.sodium.client.render.";
        Class<?> swrClass = Class.forName(P + "SodiumWorldRenderer");
        Class<?> rsmClass = Class.forName(P + "chunk.RenderSectionManager");
        Class<?> sectionClass = Class.forName(P + "chunk.RenderSection");
        Class<?> regionClass = Class.forName(P + "chunk.region.RenderRegion");
        Class<?> chunkListClass = Class.forName(P + "chunk.lists.ChunkRenderList");
        Class<?> sortedListsClass = Class.forName(P + "chunk.lists.SortedRenderLists");
        Class<?> passClass = Class.forName(P + "chunk.terrain.TerrainRenderPass");
        Class<?> batchClass = Class.forName("net.caffeinemc.mods.sodium.client.gl.device.MultiDrawBatch");

        swrInstanceNullable = swrClass.getMethod("instanceNullable");
        rsmField = swrClass.getDeclaredField("renderSectionManager");
        rsmField.setAccessible(true);
        // 0.9.x: sections moved from RenderSectionManager.sectionByPosition into a SectionStorage —
        // RenderSectionManager.renderSections (QueuedSectionStorage), whose live map is its
        // `sections` Long2ReferenceMap field (fastutil maps implement java.util.Map).
        sectionStorageField = rsmClass.getDeclaredField("renderSections");
        sectionStorageField.setAccessible(true);
        Class<?> storageClass = Class.forName(P + "chunk.storage.QueuedSectionStorage");
        sectionMapField = storageClass.getDeclaredField("sections");
        sectionMapField.setAccessible(true);

        chunkListCtor = chunkListClass.getConstructor(regionClass);
        // 0.9.x: reset(frame) — the "already sorted" flag is gone; add(index) now writes straight into
        // the iterated geometry array unconditionally (and looks the section's flags up from the region).
        chunkListReset = chunkListClass.getMethod("reset", int.class);
        chunkListAdd = chunkListClass.getMethod("add", int.class);
        // SortedRenderLists(ObjectArrayList<ChunkRenderList>) is package-private. Resolve by ARITY, not by
        // exact param type: the fastutil ObjectArrayList on our classpath could be a different Class than
        // the one Sodium's ctor was compiled against (relocation/classloader), so a typed lookup could miss
        // — and feeding it the wrong list type would fail too. There's exactly one ctor, so the single
        // 1-arg one is unambiguous; build the backing list from the ctor's OWN param type so the argument
        // always matches whatever ObjectArrayList Sodium expects.
        Constructor<?> srl = null;
        for (Constructor<?> c : sortedListsClass.getDeclaredConstructors()) {
            if (c.getParameterCount() == 1) {
                srl = c;
                break;
            }
        }
        if (srl == null) {
            throw new NoSuchMethodException("SortedRenderLists(1-arg) constructor not found");
        }
        srl.setAccessible(true);
        sortedListsCtor = srl;
        Class<?> backingClass = srl.getParameterTypes()[0];   // the exact ObjectArrayList class to feed it
        backingListCtor = backingClass.getDeclaredConstructor();
        backingListCtor.setAccessible(true);
        backingListAdd = backingClass.getMethod("add", Object.class);

        secCenterX = sectionClass.getMethod("getCenterX");
        secCenterY = sectionClass.getMethod("getCenterY");
        secCenterZ = sectionClass.getMethod("getCenterZ");
        secGetRegion = sectionClass.getMethod("getRegion");
        secGetIndex = sectionClass.getMethod("getSectionIndex");
        regionGetCachedBatch = regionClass.getMethod("getCachedBatch", passClass);
        batchClear = batchClass.getMethod("clear");
        gatherReady = true;
    }

    /**
     * Build a {@code SortedRenderLists} of every built section whose world centre lies within the
     * camera-centred {@code coverage} box (all directions), into <b>our own</b> {@code ChunkRenderList}
     * instances grouped by region. View-independent by construction (no camera frustum), and — crucially —
     * it never calls {@code region.getRenderList()}, so Sodium's live per-region lists (which its camera
     * {@code SortedRenderLists} still references for the cutout/translucent draw) are left untouched.
     *
     * <p>Sodium 0.9.x's {@code add(index)} writes section indices straight into the geometry array
     * {@code render()} iterates — no {@code prepareForRender} needed (shadow draw order is irrelevant).
     * Returns {@code null} (→ fall back to the camera list) on failure.</p>
     */
    private static Object buildShadowList() {
        if (gatherFailed) {
            return null;
        }
        try {
            ensureGatherReflection();
            Object swr = swrInstanceNullable.invoke(null);
            if (swr == null) {
                return null;
            }
            Object rsm = rsmField.get(swr);
            if (rsm == null) {
                return null;
            }
            Object storage = sectionStorageField.get(rsm);               // SectionStorage (QueuedSectionStorage)
            if (storage == null) {
                return null;
            }
            Map<?, ?> sections = (Map<?, ?>) sectionMapField.get(storage); // Long2ReferenceMap implements Map
            if (sections == null || sections.isEmpty()) {
                return null;
            }
            Vec3 cam = Minecraft.getInstance().gameRenderer.getMainCamera().position();
            // Box half-extents: horizontal = coverage, vertical = the (smaller) shadow-slab height, plus a
            // section's margin so straddling sections still cast. Must match lightHalfDepth()'s extents so the
            // depth range brackets exactly what we gather (no clip, no waste).
            double extH = DUShadowPass.extHoriz();
            double extV = DUShadowPass.extVert();
            int frame = ++shadowFrameCounter;

            // One own ChunkRenderList per region touched (identity-keyed: regions are shared singletons).
            IdentityHashMap<Object, Object> regionLists = new IdentityHashMap<>();
            for (Object sec : sections.values()) {
                if (sec == null) continue;
                // Cheap box reject first (short-circuits per axis) — most loaded sections are out of the box.
                double dx = (int) secCenterX.invoke(sec) - cam.x;
                if (dx < -extH || dx > extH) continue;
                double dy = (int) secCenterY.invoke(sec) - cam.y;
                if (dy < -extV || dy > extV) continue;
                double dz = (int) secCenterZ.invoke(sec) - cam.z;
                if (dz < -extH || dz > extH) continue;
                Object region = secGetRegion.invoke(sec);
                if (region == null) continue;                 // not uploaded to a region yet
                Object list = regionLists.get(region);
                if (list == null) {
                    list = chunkListCtor.newInstance(region);
                    chunkListReset.invoke(list, frame);
                    regionLists.put(region, list);
                }
                // 0.9.x add(index) fills the iterated geometry array directly (flags come from the region).
                chunkListAdd.invoke(list, (int) secGetIndex.invoke(sec));
            }
            if (regionLists.isEmpty()) {
                return null;
            }
            // Remember the regions so renderFromSun can invalidate their per-pass cached draw batches
            // before each re-invoke (else render() reuses the camera's filled batch and ignores our list).
            shadowRegions = new ArrayList<>(regionLists.keySet());
            Object lists = backingListCtor.newInstance();   // Sodium's own ObjectArrayList type
            for (Object list : regionLists.values()) {
                backingListAdd.invoke(lists, list);
            }
            return sortedListsCtor.newInstance(lists);
        } catch (Throwable t) {
            gatherFailed = true;
            if (!gatherWarned) {
                gatherWarned = true;
                ElysiumAPI.LOGGER.warn("[Elysium's API] Shadow own-visible-set gather failed; falling "
                        + "back to the camera's visible set (shadows keep working, but occluders outside the "
                        + "view won't cast).", t);
            }
            return null;
        }
    }
}
