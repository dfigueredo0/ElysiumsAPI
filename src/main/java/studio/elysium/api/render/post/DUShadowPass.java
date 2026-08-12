package studio.elysium.api.render.post;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.backend.TerrainBackend;
import studio.elysium.api.render.backend.TerrainBackends;
import studio.elysium.api.render.core.DUFrameData;
import studio.elysium.api.render.core.DUShadowData;

/**
 * Stage A of the DU shadow stack: a sun's-eye depth map of the scene. <b>No sampling, no softening,
 * no colour yet</b> — this only builds the map and exposes it for the debug viz so the light-space
 * projection can be verified in isolation before anything consumes it.
 *
 * <p><b>How the second geometry pass is scheduled.</b> This class owns the backend-neutral
 * orchestration: cascade light matrices, the depth targets, the per-frame clear guards, and the
 * fail latches. The producers are per-backend: the Sodium re-invoke machinery lives in
 * {@code SodiumTerrainBackend} (triggered from the {@code mixin.sodium} hooks), and the vanilla
 * backend pulls a light-space depth render through {@link TerrainBackend#renderTerrainDepth}
 * (triggered by the {@code AfterOpaqueBlocks} event handler below). Both write into the same
 * cascade targets through the accessors this class exposes.</p>
 *
 * <p><b>Depth target:</b> a native {@link TextureFormat#DEPTH32} texture (the {@link DUEntityShadow}
 * pattern), hung off our own GL framebuffer as the depth attachment (colour writes discarded via
 * {@code glDrawBuffer(GL_NONE)}). Samplable as a normal {@code sampler2D} (returns depth in
 * {@code .r}) for the viz — the same way the look stack samples the main depth buffer.</p>
 *
 * <p><b>Reuses Sodium's terrain shader as-is</b> — only depth matters, so the injected normals output
 * (location 1) simply writes nowhere with no colour attachment. No shader changes needed for Stage A.</p>
 *
 * <p><b>Fail-soft:</b> any reflection/GL/compile failure trips {@link #failed}, logs once, and falls
 * back to the current no-DU-shadows behaviour. Off by default ({@link #enabled}).</p>
 *
 * <p>All access is on the render thread (the Sodium mixins during world render, the look stack at
 * {@code AfterLevel}) — single-threaded GL, no synchronization needed.</p>
 */
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUShadowPass {

    /**
     * Vanilla-backend shadow map build. Fires right after the opaque terrain drew (the timing
     * analogue of the Sodium mixin trigger at {@code render()} TAIL) and pulls a light-space
     * depth render through {@link TerrainBackend#renderTerrainDepth}. The event carries the
     * EXACT modelview that drew the terrain, so {@code captureCameraBob} gets the same
     * no-shadow-bob guarantee the Sodium path gets from {@code ChunkRenderMatrices}. On the
     * Sodium backend this is a no-op ({@code supportsTerrainDepthPull} false) — Sodium stays
     * push-driven via {@code SodiumTerrainBackend.renderFromSun}.
     */
    @SubscribeEvent
    static void elysiumOnAfterOpaqueBlocks(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        TerrainBackend backend = TerrainBackends.active();
        if (!backend.supportsTerrainDepthPull() || !isEnabled()) {
            return;
        }
        try {
            ensureTarget();
            if (textures[0] == null) {
                return;
            }
            var cam = event.getLevelRenderState().cameraRenderState;
            DUShadowData.captureCameraBob(cam.projectionMatrix, event.getModelViewMatrix());
            computeCascades(currentSun());
            for (int c = 0; c < CASCADES; c++) {
                if (!backend.renderTerrainDepth(cascadeViewMat[c], cascadeProj[c], views[c])) {
                    return;
                }
                cascadeCleared[c] = true;   // the replay pass clears at start; entity flush must not re-clear
            }
            mapReady = true;
        } catch (Throwable t) {
            failOnce("vanilla terrain depth build", t);
        }
    }
    private DUShadowPass() {}

    // ---- Tunables (debug panel; off by default until enabled) ------------------------------------
    public static boolean enabled = false;
    /** Shadow map resolution (square). Coverage vs. precision; power-of-two friendly. */
    public static int resolution = 2048;   // PER CASCADE (3 × 2048² DEPTH32 = 48 MB, under the old single 4096²)
    /** World-space half-extent (blocks) of the orthographic light frustum, centred on the camera. */
    public static float coverageBlocks = 192.0F;
    /**
     * Match the shadow distance to the player's render distance (Complementary's model: shadow distance is
     * a fixed radius capped at render distance, not literally "everything visible"). When on, {@link
     * #coverageBlocks} is overwritten each frame with {@code renderDistanceChunks·16}, clamped to
     * {@link #COVERAGE_MIN}..{@link #COVERAGE_MAX} so a huge render distance can't spread the map's texels
     * to mush. Off → the panel's manual coverage slider rules. The far edge is faded in the receiver so the
     * cutoff isn't a visible line. <b>Beyond ~24 chunks, texel density drops (uniform ortho, no warp); the
     * upgrade is a near-packing distortion warp — see the shadow handoff notes.</b>
     */
    public static boolean matchRenderDistance = true;
    /** Coverage clamp (blocks) when {@link #matchRenderDistance} is on. Below this, short distances waste res. */
    public static final float COVERAGE_MIN = 64.0F;
    /** Coverage clamp (blocks): 24 chunks. Above this a uniform ortho map gets too soft without a warp. */
    public static final float COVERAGE_MAX = 384.0F;
    /**
     * Vertical half-extent (blocks) of the shadow volume — how far above/below the camera occluders and
     * receivers are bracketed. Decoupled from {@link #coverageBlocks} so the light depth range fits the
     * thin ground+caster slab, not the full coverage cube. <b>Smaller = far more caster-vs-ground depth
     * contrast</b> (short casters resolve), at the cost of clipping geometry taller/lower than this from
     * the map. Raise if shadows clip on steep terrain / very tall casters; lower for flat terrain to
     * sharpen short-caster shadows. (Overhead-sun {@code far−near ≈ 2·(this+16)}.)
     */
    public static float depthHeight = 48.0F;
    /**
     * Light "eye" sign. {@code true} places the eye toward the sun looking back at the scene (the
     * physically-correct choice); flip in the panel if the verified map looks lit from the wrong side
     * (the one calibration the raw-map review gate exists to settle).
     */
    public static boolean eyeTowardSun = true;
    /**
     * Lock the shadow sun's compass direction — stylistic override, OFF by default. The sun-path tilt
     * is now global ({@code DUFrameData.sunPathRotationDeg} moves the VISIBLE disc too), so shadows
     * align with the disc by consuming the already-tilted {@code DUFrameData.sunDir} untouched. The
     * tilted arc still sweeps azimuth through the day (a sundial — physically correct, but can read as
     * "shadows rotating" under tick sprint). Locked: elevation still follows the time of day (shadow
     * LENGTH animates, sunrise/sunset fade via horizonFade), but shadows always cast the same
     * direction — at the cost of visibly disagreeing with the sun disc.
     */
    public static boolean lockShadowAzimuth = false;
    /** Compass azimuth of the locked shadow sun, degrees (0 = +Z/south, 90 = +X/east). */
    public static float shadowAzimuthDeg = 45.0F;
    /**
     * Cast-side depth bias (GL polygon offset) applied while drawing the shadow map. The real lever for
     * foliage acne: alpha-tested leaves (the cutout pass) self-shadow badly, so push occluders back a
     * touch. {@code units} is the constant term, {@code factor} the slope term.
     */
    public static float leafBiasUnits = 0.0F;
    public static float leafBiasFactor = 0.0F;
    /**
     * Bug A fix: gather the shadow occluders into the map from an own <b>camera-centred {@code coverage}
     * box</b> (all directions), instead of reusing Sodium's <i>camera-frustum</i> visible set. The light
     * volume is a box centred on the camera, so "which sections cast" is view-independent — every built
     * section within {@code coverage} of the camera, regardless of where the player looks. Off → falls
     * back to the camera's visible set (the old behaviour: occluders outside the view don't cast). If the
     * gather reflection ever fails it silently falls back too (shadows keep working, just camera-limited).
     */
    public static boolean ownVisibleSet = true;

    // ---- Raw GL enums (mirror DUNormalBuffer's style; keep LWJGL constants out of call sites) -----
    private static final int GL_TEXTURE_2D = 3553;
    private static final int GL_NEAREST = 9728;
    private static final int GL_CLAMP_TO_EDGE = 33071;
    private static final int GL_TEXTURE_MIN_FILTER = 10241;
    private static final int GL_TEXTURE_MAG_FILTER = 10240;
    private static final int GL_TEXTURE_WRAP_S = 10242;
    private static final int GL_TEXTURE_WRAP_T = 10243;

    private static final int GL_FRAMEBUFFER = 0x8D40;
    private static final int GL_FRAMEBUFFER_BINDING = 0x8CA6;
    private static final int GL_DEPTH_ATTACHMENT = 0x8D00;
    private static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;
    private static final int GL_NONE = 0;

    private static final int USAGE_ALL = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC
            | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;

    // ---- Cascaded targets (own depth-only FBOs + samplable depth textures) -------------------------
    // All cascades share ONE light view orientation and ONE depth range; only the ortho XY
    // half-extent differs (CASCADE_SCALE × coverageBlocks). Depth semantics are therefore identical
    // across cascades, so every single-map consumer (colored shadows, ice self-depth, the draw-time
    // du_SunVP/du_SunShadowMap paths) pins to the WIDEST cascade unchanged. Log-flavored practical
    // splits; a λ dial can come later.
    public static final int CASCADES = 3;
    private static final float[] CASCADE_SCALE = {0.15F, 0.40F, 1.0F};
    private static final GpuTexture[] textures = new GpuTexture[CASCADES];
    private static final GpuTextureView[] views = new GpuTextureView[CASCADES];
    private static final int[] texIds = new int[CASCADES];
    private static final int[] fbos = new int[CASCADES];
    private static int allocRes = -1;
    // Per-cascade matrices, rebuilt each frame from the shared sun/view + per-cascade extent + snap.
    private static final Matrix4f[] cascadeProj = {new Matrix4f(), new Matrix4f(), new Matrix4f()};
    private static final Matrix4f[] cascadeViewMat = {new Matrix4f(), new Matrix4f(), new Matrix4f()};
    private static final Matrix4f[] cascadeVP = {new Matrix4f(), new Matrix4f(), new Matrix4f()};
    private static final float[] cascadeTexelWorld = new float[CASCADES];

    // ---- State ------------------------------------------------------------------------------------
    private static final boolean[] cascadeCleared = new boolean[CASCADES]; // per-cascade once-per-frame depth clear
    private static boolean mapReady = false;       // the map has been built at least once (gates the receiver)
    private static boolean failed = false;
    private static boolean warned = false;

    // ---- Stage D (colored shadows) state ----------------------------------------------------------
    private static boolean coloredMapReady = false;      // tint map built at least once (gates the receiver)
    private static boolean coloredFailed = false;        // Stage D self-disable; never trips the opaque `failed`
    private static boolean coloredWarned = false;

    // The EXACT light view-projection + sun direction used to draw the map this frame. The Stage-B
    // receiver MUST reuse these (not rebuild from the live sun), or producer/receiver drift by the
    // sun's per-frame motion and shadows swim. Refreshed every shadow render.
    /** Full light depth range in world blocks this frame (see the assignment above lastDepthRange use). */
    public static float lastDepthRange = 96.0F;

    private static final Matrix4f lastLightVP = new Matrix4f();
    // P2-4 entity shadows: the split proj/view the map was drawn with this frame, so the entity
    // second pass renders with the EXACT same light space (shared depth semantics in the receiver).
    private static final Matrix4f lastLightProj = new Matrix4f();
    private static final Matrix4f lastLightView = new Matrix4f();
    private static final Vector3f lastSunDir = new Vector3f(0.0F, 1.0F, 0.0F);

    /** True if the fail-soft latch tripped (distinguishes "failed" from "user-disabled" — P2-6). */
    public static boolean hasFailed() {
        return failed;
    }

    public static boolean isEnabled() {
        // Shadows run look-stack-independent, so they need their own Iris gate: with a pack active
        // Iris owns the terrain pipeline and the sun's-eye re-invokes/draw-time binds must stand down.
        return enabled && !failed
                && !studio.elysium.api.render.compat.DUIrisCompat.shaderPackActive();
    }

    /** The WIDEST cascade's depth view (the old single-map semantics), for the debug viz /
     *  Target Inspector / draw-time consumers. Null until built once. */
    public static GpuTextureView depthView() {
        return views[CASCADES - 1];
    }

    /** Cascade {@code i}'s depth view (0 = tightest/near). Null until built once. */
    public static GpuTextureView depthView(int i) {
        return views[i];
    }

    /** Cascade {@code i}'s light view-projection this frame (receiver + entity flush). */
    public static Matrix4f cascadeViewProj(int i) {
        return cascadeVP[i];
    }

    /** Cascade {@code i}'s light view matrix this frame (entity flush modelview). */
    public static Matrix4f cascadeView(int i) {
        return cascadeViewMat[i];
    }

    /** Cascade {@code i}'s light projection this frame. */
    public static Matrix4f cascadeProj(int i) {
        return cascadeProj[i];
    }

    /** Cascade {@code i}'s world blocks-per-texel this frame (receiver bias sizing). */
    public static float cascadeTexelWorld(int i) {
        return cascadeTexelWorld[i];
    }

    // ---- Producer seam (the per-backend map builders drive the shared targets through these) -------

    /** (Re)allocate the cascade depth maps + FBOs at {@link #resolution}; no-op if already sized. */
    public static void ensureTargets() {
        ensureTarget();
    }

    /** True once the cascade targets are allocated (texture + FBO of cascade 0 exist). */
    public static boolean targetsReady() {
        return textures[0] != null && fbos[0] != 0;
    }

    /** Cascade {@code i}'s depth-only FBO id (0 until built). */
    public static int fbo(int i) {
        return fbos[i];
    }

    /** Cascade {@code i}'s raw depth texture id (0 until built), for raw draw-time binds. */
    public static int texId(int i) {
        return texIds[i];
    }

    /** The allocated per-cascade map resolution (viewport sizing during a redirected draw). */
    public static int allocatedResolution() {
        return allocRes;
    }

    /** Build this frame's cascade matrices from the current (snapped) sun and refresh the
     *  widest-cascade {@code lastLight*} caches. Idempotent within a frame. */
    public static void computeCascadesNow() {
        computeCascades(currentSun());
    }

    /** True if cascade {@code i} still needs its once-per-frame depth clear. */
    public static boolean cascadeNeedsClear(int i) {
        return !cascadeCleared[i];
    }

    public static void markCascadeCleared(int i) {
        cascadeCleared[i] = true;
    }

    /** Flip the receiver gate: a producer finished building the map this frame. */
    public static void markMapReady() {
        mapReady = true;
    }

    /** Flip the colored-receiver gate: the tint map was built this frame. */
    public static void markColoredMapReady() {
        coloredMapReady = true;
    }

    /** Trip the Stage-D latch without the shared warn-once log (caller logs its own reason). */
    public static void markColoredFailed() {
        coloredFailed = true;
    }

    /** The light view-projection actually used to draw the map this frame (the receiver must reuse it). */
    public static Matrix4f lastLightViewProj() {
        return lastLightVP;
    }

    /** The sun direction actually used to draw the map this frame (for the receiver's N·L gate). */
    public static Vector3f lastSunDir() {
        return lastSunDir;
    }

    /** The split light projection/view the map was drawn with this frame (P2-4 entity pass). */
    public static Matrix4f lastLightProj() {
        return lastLightProj;
    }

    public static Matrix4f lastLightView() {
        return lastLightView;
    }

    /** True once a map has been built — gates the Stage-B receiver so it never samples an unbuilt map. */
    public static boolean hasMap() {
        return mapReady && views[CASCADES - 1] != null;
    }

    // ---- Stage D (colored shadows) accessors ------------------------------------------------------

    /**
     * Ice writes DEPTH into the main shadow map (translucent re-invoke in depth mode). Without
     * self-depth, an ice face's map texel holds the near-coplanar opaque block behind it — a
     * permanent borderline compare that painted bias-immune zebra on mixed icebergs. Water and
     * glass still discard (glass keeps the colored-tint path).
     */
    public static boolean iceCastsDepth = true;

    /** Stage D master gate (producer + receiver). Requires the opaque producer (Stage A) on — colored
     *  shadows layer on the opaque map and reuse its resolution/matrices. Off if Stage D self-disabled. */
    /** Clear the colored-shadow one-shot failure latch — called when the panel re-enables the feature,
     *  so a transient alloc/GL failure isn't a silent permanent kill for the session. */
    public static void resetColoredFailed() {
        coloredFailed = false;
    }

    public static boolean isColoredEnabled() {
        return DUShadowData.coloredEnabled && isEnabled() && !coloredFailed;
    }

    /** The translucent-occluder depth map view (Stage D), for the receiver + inspector. Null until built. */
    public static GpuTextureView coloredDepthView() {
        return DUShadowColorTarget.depthView();
    }

    /** The translucent-occluder tint view (rgb=tint, a=opacity), for the receiver + inspector. Null until built. */
    public static GpuTextureView coloredTintView() {
        return DUShadowColorTarget.colorView();
    }

    /** True once a tint map has been built this run — gates the receiver's colored sample. */
    public static boolean hasColoredMap() {
        return coloredMapReady && DUShadowColorTarget.ready();
    }

    /** Reset the per-frame clear guard. Called once per frame at {@code AfterLevel} (look-stack independent). */
    public static void beginFrame() {
        java.util.Arrays.fill(cascadeCleared, false);
        studio.elysium.api.render.backend.SodiumTerrainBackend.resetFrameState();
        // Shadow distance = render distance (capped), Complementary-style. Drives both the lateral ortho
        // extent AND (via extHoriz in lightHalfDepth) the depth bracket, so geometry out to this radius is
        // drawn into the map instead of being far-clipped to the cleared value (which read as RED in the
        // receiver debug = no occluder = no shadow past the old 64-block default).
        if (matchRenderDistance) {
            int chunks = Minecraft.getInstance().options.getEffectiveRenderDistance();
            coverageBlocks = Math.clamp(chunks * 16.0F, COVERAGE_MIN, COVERAGE_MAX);
        }
    }

    /** Trips the Stage-D latch with the shared warn-once log; public for the Sodium producer. */
    public static void coloredFailOnce(String detail, Throwable t) {
        coloredFailed = true;
        if (!coloredWarned) {
            coloredWarned = true;
            ElysiumAPI.LOGGER.warn("[Elysium's API] Colored shadows (Stage D) failed ({}); disabling "
                    + "them only — opaque shadows + the rest of the stack are unaffected.", detail, t);
        }
    }

    // ---- Light-space matrices (camera-relative, matching Sodium's camera-relative geometry) -------

    /** Small near margin (blocks) so a caster at the box's sun-facing edge doesn't clip the near plane. */
    private static final float LIGHT_NEAR = 1.0F;

    /** Section-straddle margin (blocks) added to the gather/depth extents so boundary sections still cast. */
    private static final float LIGHT_MARGIN = 16.0F;

    /** Horizontal (X/Z) half-extent of the gathered occluder box: the coverage + section margin. */
    public static float extHoriz() {
        return Math.max(1.0F, coverageBlocks) + LIGHT_MARGIN;
    }

    /** Vertical (Y) half-extent of the gathered occluder box: the (tunable) shadow-slab height + margin. */
    public static float extVert() {
        return Math.max(1.0F, depthHeight) + LIGHT_MARGIN;
    }

    /**
     * Half-depth of the gathered occluder box along the sun (view) axis. The box is camera-centred with a
     * DECOUPLED vertical extent ({@link #extVert}) much smaller than its horizontal extent ({@link #extHoriz}),
     * so the depth range brackets the thin ground+caster slab rather than the full coverage cube. The box's
     * support along the unit sun is {@code extHoriz·(|x|+|z|) + extVert·|y|}: an overhead sun collapses to
     * {@code extVert} (tight range → high caster-vs-ground contrast); a grazing sun is dominated by
     * {@code extHoriz·(|x|+|z|)} (inherent — reduce coverage there).
     */
    private static float lightHalfDepth(Vector3f sun) {
        return extHoriz() * (Math.abs(sun.x) + Math.abs(sun.z)) + extVert() * Math.abs(sun.y);
    }

    /**
     * Orthographic light projection. Lateral is the {@code coverageBlocks} half-extent box (the texel-snap
     * is tuned for it); depth is tightened to exactly bracket the occluder box: {@code [LIGHT_NEAR,
     * LIGHT_NEAR + 2·halfDepth]}. <b>Bug-B fix:</b> the old {@code far = 4·coverage} with the eye pushed
     * {@code 1.5·coverage} back left the geometry in the middle half of the range, so a few-block caster's
     * depth gap was a tiny fraction of [0,1] and the receiver bias swallowed short casters. Filling the
     * range with the box roughly doubles the caster-vs-ground contrast (overhead sun) and shrinks the
     * world-space size of the receiver's [0,1]-unit biases.
     */
    private static Matrix4f lightProjection(Vector3f sun, float extentScale) {
        // Lateral extent varies per cascade; the depth bracket does NOT (shared z semantics across
        // cascades — see the cascade field comment). The depth range must bracket occluders for the
        // full coverage regardless of the cascade's lateral extent, so it always uses the widest.
        float cov = Math.max(1.0F, coverageBlocks) * extentScale;
        float far = LIGHT_NEAR + 2.0F * lightHalfDepth(sun);
        return new Matrix4f().ortho(-cov, cov, -cov, cov, LIGHT_NEAR, far);
    }

    /** Build all cascade matrices for this frame (shared by the Sodium and vanilla producers) and
     *  refresh the widest-cascade {@code lastLight*} caches the single-map consumers read. */
    private static void computeCascades(Vector3f sun) {
        int res = Math.max(256, resolution);
        for (int c = 0; c < CASCADES; c++) {
            float scale = CASCADE_SCALE[c];
            cascadeProj[c].set(lightProjection(sun, scale));
            cascadeViewMat[c].set(lightModelView(sun, scale));
            cascadeVP[c].set(cascadeProj[c]).mul(cascadeViewMat[c]);
            cascadeTexelWorld[c] = 2.0F * Math.max(1.0F, coverageBlocks) * scale / res;
        }
        lastLightVP.set(cascadeVP[CASCADES - 1]);
        lastLightProj.set(cascadeProj[CASCADES - 1]);
        lastLightView.set(cascadeViewMat[CASCADES - 1]);
        lastSunDir.set(sun);
        lastDepthRange = 2.0F * lightHalfDepth(sun);
    }

    /** Quantized sun the light matrices were last built from (see {@link #currentSun}). */
    private static final Vector3f snappedSun = new Vector3f(0.0F, 1.0F, 0.0F);
    private static boolean snappedSunValid = false;
    /** Rebuild the light matrices only past this sun movement (radians). The day cycle advances the sun
     *  every frame; rebuilding the light VP each time made shadow edges shimmer even with a still camera
     *  (the texel snap stabilizes translation, not rotation). 0.1° ≈ a sub-texel shadow step ~3×/s. */
    private static final float SUN_SNAP_RAD = 0.0017F;

    /** The current sun direction (shared with god rays), normalized, degeneracy-guarded, and
     *  angle-quantized so the light matrices hold perfectly still between discrete sun steps. */
    private static Vector3f currentSun() {
        Vector3f sun = new Vector3f(DUFrameData.sunDir);
        if (sun.lengthSquared() < 1.0e-6F) {
            sun.set(0.0F, 1.0F, 0.0F);
        }
        sun.normalize();
        // DUFrameData.sunDir already carries the global sun-path tilt (sunPathRotationDeg), which also
        // moves the visible disc — no shadow-local tilt on top, or shadows detach from the sun.
        // Azimuth lock (see lockShadowAzimuth): keep the tilted sun's elevation, pin its compass
        // direction — shadow length follows the day, direction never rotates.
        if (lockShadowAzimuth) {
            float y = sun.y;
            float h = (float) Math.sqrt(Math.max(0.0F, 1.0F - y * y));
            float az = (float) Math.toRadians(shadowAzimuthDeg);
            sun.set(h * (float) Math.sin(az), y, h * (float) Math.cos(az));
        }
        if (!snappedSunValid || snappedSun.angle(sun) > SUN_SNAP_RAD) {
            snappedSun.set(sun);
            snappedSunValid = true;
        }
        return new Vector3f(snappedSun);
    }

    /**
     * Light view matrix in camera-relative space (camera at the origin, exactly how Sodium feeds
     * terrain vertices). Eye sits along the sun direction; the frustum looks back at the camera.
     *
     * <p><b>Texel snapping</b> stabilizes the frustum against sub-texel camera motion (the cure for
     * shadow "swim"). The ortho frustum is centred on the camera, so it slides continuously over the
     * world and shadow edges crawl as you move. We quantize the camera's world position (the frustum
     * centre) to the shadow-texel grid along the light's XY axes and apply the remainder as a light-space
     * translation, so the frustum only ever jumps in whole-texel steps. The eye sits along the sun (⊥ the
     * light's right/up axes), so it drops out of the projection — the camera world pos is the only phase.</p>
     */
    private static Matrix4f lightModelView(Vector3f sun, float extentScale) {
        // Eye just outside the box on the sun side: the box centre (camera/origin) sits at depth
        // LIGHT_NEAR + halfDepth, so the box spans exactly [LIGHT_NEAR, LIGHT_NEAR + 2·halfDepth] — matching
        // lightProjection(). (d is along the sun, ⊥ the light's right/up axes, so it doesn't affect the
        // texel snapping below.)
        float d = LIGHT_NEAR + lightHalfDepth(sun);
        float s = eyeTowardSun ? d : -d;
        float ex = sun.x * s, ey = sun.y * s, ez = sun.z * s;
        // up: avoid degeneracy when the sun is near-vertical
        float ux = 0.0F, uy = 1.0F, uz = 0.0F;
        if (Math.abs(sun.y) > 0.99F) {
            ux = 0.0F; uy = 0.0F; uz = 1.0F;
        }
        Matrix4f view = new Matrix4f().lookAt(ex, ey, ez, 0.0F, 0.0F, 0.0F, ux, uy, uz);

        // World-space light right/up axes = rows 0/1 of the view rotation.
        Vec3 cam = Minecraft.getInstance().gameRenderer.getMainCamera().position();
        double fx = cam.x * view.m00() + cam.y * view.m10() + cam.z * view.m20();   // camera · right
        double fy = cam.x * view.m01() + cam.y * view.m11() + cam.z * view.m21();   // camera · up
        // PER-CASCADE texel: each cascade snaps to its own grid (its view differs from its siblings
        // only by this snap translation).
        double texel = (2.0 * Math.max(1.0F, coverageBlocks) * extentScale) / Math.max(256, resolution);
        // Remainder of the camera projection w.r.t. the texel grid — add it back so the world maps to a
        // texel-quantized origin (the projection then only changes in whole-texel steps).
        float sx = (float) (fx - Math.round(fx / texel) * texel);
        float sy = (float) (fy - Math.round(fy / texel) * texel);
        return new Matrix4f().translation(sx, sy, 0.0F).mul(view);
    }

    // ---- Target lifecycle -------------------------------------------------------------------------

    /** (Re)allocate the depth map + its FBO at {@link #resolution}; no-op if already that size. */
    private static void ensureTarget() {
        int res = Math.max(256, resolution);
        if (textures[0] != null && allocRes == res) {
            return;
        }
        closeTarget();
        var device = RenderSystem.getDevice();
        int prevFbo = GL11C.glGetInteger(GL_FRAMEBUFFER_BINDING);
        for (int c = 0; c < CASCADES; c++) {
            final int idx = c;
            // Native depth texture (DEPTH32, the DUEntityShadow pattern). Params still set raw: the
            // sun-ice depth sample binds cascade 2 on a raw unit at draw time, bypassing sampler objects.
            textures[c] = device.createTexture(() -> "DU shadow depth c" + idx,
                    USAGE_ALL, TextureFormat.DEPTH32, res, res, 1, 1);
            texIds[c] = ((GlTexture) textures[c]).glId();
            GlStateManager._bindTexture(texIds[c]);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            GlStateManager._bindTexture(0);
            views[c] = device.createTextureView(textures[c]);

            // Own depth-only FBO per cascade. Bind via GlStateManager (cached) so we don't desync
            // Blaze3D's tracked framebuffer. Object mgmt + attachment are raw GL (uncached).
            fbos[c] = GL30C.glGenFramebuffers();
            GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, fbos[c]);
            GL30C.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, texIds[c], 0);
            GL11C.glDrawBuffer(GL_NONE);         // depth-only: discard colour, FBO stays complete (per-FBO state)
            GL11C.glReadBuffer(GL_NONE);
            int status = GL30C.glCheckFramebufferStatus(GL_FRAMEBUFFER);
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, prevFbo);
                failOnce("shadow FBO incomplete (status 0x" + Integer.toHexString(status) + ")", null);
                closeTarget();
                return;
            }
        }
        GlStateManager._glBindFramebuffer(GL_FRAMEBUFFER, prevFbo);
        allocRes = res;
    }

    private static void closeTarget() {
        for (int c = 0; c < CASCADES; c++) {
            if (fbos[c] != 0) {
                GL30C.glDeleteFramebuffers(fbos[c]);
                fbos[c] = 0;
            }
            // Deferred close (see DUGpuTrash): a resize/realloc can happen while ImGuiMC still holds the view.
            DUGpuTrash.retire(textures[c], views[c]);
            textures[c] = null;
            views[c] = null;
            texIds[c] = 0;
        }
        allocRes = -1;
    }

    public static void close() {
        closeTarget();
        DUShadowColorTarget.close();
        mapReady = false;
        coloredMapReady = false;
        // Drop the backend's cached section list; sections belong to Sodium and may be freed.
        studio.elysium.api.render.backend.SodiumTerrainBackend.resetFrameState();
    }

    /** Trips the opaque fail-soft latch; public because the Stage-B apply pass lives in DUPostChain. */
    public static void failOnce(String detail, Throwable t) {
        failed = true;
        if (!warned) {
            warned = true;
            ElysiumAPI.LOGGER.warn("[Elysium's API] DU shadow pass failed ({}); disabling shadows "
                    + "(scene unaffected — falls back to no DU shadows).", detail, t);
        }
    }
}
