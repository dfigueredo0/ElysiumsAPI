package studio.elysium.api.render.backend;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import net.minecraft.client.Minecraft;
import com.mojang.blaze3d.ProjectionType;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * The vanilla backend's sun's-eye terrain depth render — the Phase 2 gate-check trick, realized:
 * {@code LevelRenderer.prepareChunkRenders(Matrix4fc)} takes the modelview as a parameter and
 * returns a {@code ChunkSectionsToRender} record with PUBLIC draw lists, so a light-space depth
 * pass is that method called with the light view and the record replayed into our own render
 * pass. No reflection, no globals steering, no batch invalidation.
 *
 * <p>The visible set is the camera-frustum {@code visibleSections} — casters fully behind the
 * camera don't cast, the same limitation the Sodium path's camera list has without its own-box
 * gather. Solid + cutout layers only (foliage casts; translucent water never draws into the
 * depth map). The injected terrain program's extra outputs (normals, emissive) go to unbound
 * draw buffers and are discarded; foliage sway uniforms persist on the program, so the shadow
 * map sways in step, matching the Sodium path.</p>
 *
 * <p>The blaze3d render-pass API requires a color attachment, so a scratch RGBA8 rides along at
 * map resolution.</p>
 */
// ponytail: scratch color costs map-resolution RGBA8 VRAM; share it with the colored-shadow
// tint target when colored shadows land on this backend.
final class VanillaTerrainDepth {

    private static ProjectionMatrixBuffer projBuffer;
    private static GpuTexture colorTex;
    private static GpuTextureView colorView;
    private static GpuSampler atlasSampler;
    private static int width = -1;
    private static int height = -1;

    private static final Matrix4f TMP_MV = new Matrix4f();
    private static final Matrix4f TMP_PROJ = new Matrix4f();

    private VanillaTerrainDepth() {}

    static boolean render(Matrix4fc lightModelView, Matrix4fc lightProj, GpuTextureView depthTarget) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.levelRenderer == null || mc.level == null || depthTarget == null) {
            return false;
        }
        ensure(depthTarget.getWidth(0), depthTarget.getHeight(0));
        if (colorView == null) {
            return false;
        }
        ChunkSectionsToRender sections = mc.levelRenderer.prepareChunkRenders(TMP_MV.set(lightModelView));
        GpuBufferSlice prevProj = RenderSystem.getProjectionMatrixBuffer();
        ProjectionType prevType = RenderSystem.getProjectionType();
        try {
            RenderSystem.setProjectionMatrix(
                    projBuffer.getBuffer(TMP_PROJ.set(lightProj)), ProjectionType.ORTHOGRAPHIC);
            RenderSystem.AutoStorageIndexBuffer autoIndices =
                    RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
            GpuBuffer defaultIndexBuffer =
                    sections.maxIndicesRequired() == 0 ? null : autoIndices.getBuffer(sections.maxIndicesRequired());
            VertexFormat.IndexType defaultIndexType =
                    sections.maxIndicesRequired() == 0 ? null : autoIndices.type();
            try (RenderPass pass = RenderSystem.getDevice()
                    .createCommandEncoder()
                    .createRenderPass(() -> "Elysium sun terrain depth", colorView,
                            OptionalInt.empty(), depthTarget, OptionalDouble.of(1.0))) {
                RenderSystem.bindDefaultUniforms(pass);
                pass.bindTexture("Sampler0", sections.textureView(), atlasSampler);
                pass.bindTexture("Sampler2", mc.gameRenderer.lightmap(),
                        RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
                for (ChunkSectionLayer layer : List.of(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT)) {
                    pass.setPipeline(layer.pipeline());
                    var drawGroup = sections.drawGroupsPerLayer().get(layer);
                    if (drawGroup == null) {
                        continue;
                    }
                    for (List<RenderPass.Draw<GpuBufferSlice[]>> draws : drawGroup.values()) {
                        if (!draws.isEmpty()) {
                            pass.drawMultipleIndexed(draws, defaultIndexBuffer, defaultIndexType,
                                    List.of("ChunkSection"), sections.chunkSectionInfos());
                        }
                    }
                }
            }
            return true;
        } finally {
            if (prevProj != null) {
                RenderSystem.setProjectionMatrix(prevProj, prevType);
            }
        }
    }

    private static void ensure(int w, int h) {
        if (w <= 0 || h <= 0) {
            return;
        }
        if (colorView != null && w == width && h == height) {
            return;
        }
        close();
        var device = RenderSystem.getDevice();
        colorTex = device.createTexture(() -> "Elysium sun terrain color sink",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                TextureFormat.RGBA8, w, h, 1, 1);
        colorView = device.createTextureView(colorTex);
        projBuffer = new ProjectionMatrixBuffer("elysium sun terrain");
        atlasSampler = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                FilterMode.LINEAR, FilterMode.LINEAR, 1, OptionalDouble.empty());
        width = w;
        height = h;
    }

    static void close() {
        studio.elysium.api.render.post.DUGpuTrash.retire(colorTex, colorView);
        colorTex = null;
        colorView = null;
        if (projBuffer != null) {
            projBuffer.close();
            projBuffer = null;
        }
        if (atlasSampler != null) {
            atlasSampler.close();
            atlasSampler = null;
        }
        width = -1;
        height = -1;
    }
}
