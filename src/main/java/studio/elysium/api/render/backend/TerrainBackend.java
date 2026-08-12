package studio.elysium.api.render.backend;

/**
 * The terrain-renderer integration seam. ElysiumAPI's terrain-coupled features (feature GLSL
 * injected into the terrain shader, G-buffer MRT widening, per-pass uniform delivery, the
 * sun's-eye depth re-invoke) all ride on SOME terrain renderer; this interface names which one
 * is live and reports whether its shader-side integration took.
 *
 * <p>Selected once at client setup by mod presence ({@link TerrainBackends#select()}); generic
 * render code must not probe for Sodium classes or Sodium latches directly.</p>
 *
 * <p>Deliberately small for now. The depth-replay entry point (the shadow map build) is NOT
 * declared yet: the Sodium path is push-driven — its re-invoke only exists inside
 * {@code DefaultChunkRenderer.render()}'s TAIL with Sodium frame objects in hand — so a pull
 * method here would be unimplementable on the only existing backend. It joins this interface
 * with the {@code DUShadowPass} rewrite (Phase 2 shadow item), where the vanilla backend's
 * {@code prepareChunkRenders} replay gives it a second, pull-capable implementation. The
 * G-buffer views stay on their owning buffer classes ({@code DUNormalBuffer} et al.) — the
 * buffers are backend-neutral; only the attach mechanics differ, and those live inside each
 * backend's own hooks.</p>
 */
public interface TerrainBackend {

    /** Stable identifier: {@code "sodium"}, {@code "vanilla"} (Phase 2), or {@code "none"}. */
    String id();

    /** The backing terrain renderer is present in this game instance. */
    boolean available();

    /**
     * The terrain shader transform landed: the backend's injection point ran and the base
     * feature GLSL (at minimum the geometry-normals MRT write) compiled into the live terrain
     * program. False before world load, after an anchor mismatch, or when {@link #available()}
     * is false.
     */
    boolean shaderReady();

    /**
     * One human-readable line for the startup self-check summary (Phase 2): which feature
     * injections are live and which latched a failure. Never throws; safe before world load.
     */
    String statusSummary();

    /**
     * Whether {@link #renderTerrainDepth} works as a pull. The Sodium backend's depth re-invoke
     * is push-driven from its mixin trigger (frame objects only exist inside
     * {@code DefaultChunkRenderer.render()}) and returns false until the Phase 2 shadow rewrite
     * moves it behind this seam.
     */
    default boolean supportsTerrainDepthPull() {
        return false;
    }

    /**
     * Render the terrain (solid + cutout) from the given light-space view/projection into
     * {@code depthTarget}, depth-tested, cleared to 1.0. Call once per shadow map (per cascade,
     * once cascades land). Returns false if this backend could not serve the render.
     */
    default boolean renderTerrainDepth(org.joml.Matrix4fc lightModelView, org.joml.Matrix4fc lightProj,
                                       com.mojang.blaze3d.textures.GpuTextureView depthTarget) {
        return false;
    }
}
