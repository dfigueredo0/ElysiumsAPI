package studio.elysium.api.render.backend;

import studio.elysium.api.render.post.DUEntityNormals;

/**
 * The vanilla-terrain integration: the {@code core/terrain} shader transform rides the same
 * {@code GlDevice.compileShader} redirect as the entity/cloud normals, and the MRT widening rides
 * the same {@code GlRenderPass} pipeline-scoped lifecycle ({@link DUEntityNormals}). Selected only
 * when Sodium is absent — with Sodium installed, terrain never reaches the vanilla pipelines.
 *
 * <p>Feature parity with the Sodium backend except shadows: normals G-buffer, foliage sway,
 * Gerstner water + water G-buffer + opaque depth/color snapshot, emissive bright-buffer, and
 * material-atlas binds all ride the shared {@code TerrainFeatureGlsl} bodies with vanilla token
 * adaptation. The shadow re-invoke arrives with the Phase 2 shadow rewrite.</p>
 */
final class VanillaTerrainBackend implements TerrainBackend {

    @Override
    public String id() {
        return "vanilla";
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public boolean shaderReady() {
        return DUEntityNormals.terrainReady();
    }

    @Override
    public boolean supportsTerrainDepthPull() {
        return true;
    }

    @Override
    public boolean renderTerrainDepth(org.joml.Matrix4fc lightModelView, org.joml.Matrix4fc lightProj,
                                      com.mojang.blaze3d.textures.GpuTextureView depthTarget) {
        return VanillaTerrainDepth.render(lightModelView, lightProj, depthTarget);
    }

    @Override
    public String statusSummary() {
        return "terrain backend: vanilla"
                + " | normals+foliage+water+emissive+material "
                + (DUEntityNormals.terrainReady() ? "OK" : "NOT READY")
                + " | velocity " + (studio.elysium.api.render.post.DUVelocityBuffer.shaderReady()
                        ? "OK" : "NOT READY")
                + " | shadows not yet on this backend (Phase 2 shadow rewrite)";
    }
}
