package studio.elysium.api.render.sky;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * std140 UBOs for the skybox passes.
 *
 * <p>{@code DUSkyView} (per frame) carries the inverse view-projection matrix so each fullscreen
 * layer reconstructs a world-space view ray per pixel (robust across the whole screen — no seam),
 * plus sun direction and time. The layer params live in a second buffer with one 256-aligned slot
 * per layer (so multiple layers in one frame don't stomp each other's binding).</p>
 */
public final class DUSkyData {
    private DUSkyData() {}

    // mat4 + sunDir + misc + sun disc (2) + moonDir + moon disc (2) + aurora (7)  — P2-10 Sky FX
    public static final int VIEW_SIZE = 288;
    public static final int LAYER_SLOT = 256;     // std140 UBO offset alignment
    public static final int MAX_LAYERS = 8;

    private static GpuBuffer viewBuffer;
    private static GpuBuffer layerBuffer;
    private static ByteBuffer viewCpu;
    private static ByteBuffer layerCpu;

    private static void ensure() {
        if (viewBuffer != null) {
            return;
        }
        viewCpu = MemoryUtil.memAlloc(VIEW_SIZE);
        layerCpu = MemoryUtil.memAlloc(LAYER_SLOT * MAX_LAYERS);
        viewBuffer = RenderSystem.getDevice().createBuffer(
                () -> "Elysium DUSkyView UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, VIEW_SIZE);
        layerBuffer = RenderSystem.getDevice().createBuffer(
                () -> "Elysium DUSkyLayer UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, LAYER_SLOT * MAX_LAYERS);
    }

    /**
     * @param invViewProj inverse of (projection * rotation-only modelview); maps NDC to a world
     *                    direction for per-pixel ray reconstruction.
     */
    public static void uploadView(Matrix4f invViewProj, Vector3f sunDir, float time) {
        ensure();

        viewCpu.clear();
        // std140 mat4 = 4 columns of vec4, column-major — matches joml's get() ordering and GLSL.
        invViewProj.get(viewCpu);
        viewCpu.position(64);
        putVec3(viewCpu, sunDir.x, sunDir.y, sunDir.z);
        viewCpu.putFloat(time).putFloat(DUSkyRenderer.auroraSpeed)
                .putFloat(DUSkyRenderer.auroraBands).putFloat(DUSkyRenderer.auroraBandSpacing);
        // Sky FX (P2-10): sun/moon disc + aurora params, appended vec4s — every other sky shader
        // declares the shorter std140 prefix and is unaffected. All values read from the
        // DUSkyRenderer statics (set per frame before this upload).
        // P3-2 slice 3: the disc carries the atmosphere's transmittance (white at noon, red at
        // sunset, gone below the horizon). (1,1,1) while the LUT system is off — old look. One
        // frame of lag (prepare runs after this upload) is invisible on a sun-speed clock.
        Vector3f st = DUAtmosphereLuts.sunTransmittance;
        viewCpu.putFloat(DUSkyRenderer.sunColor.x * st.x).putFloat(DUSkyRenderer.sunColor.y * st.y)
                .putFloat(DUSkyRenderer.sunColor.z * st.z)
                .putFloat((float) Math.toRadians(DUSkyRenderer.sunRadiusDeg));
        viewCpu.putFloat(DUSkyRenderer.sunEdgeSoftness).putFloat(DUSkyRenderer.sunGlow)
                .putFloat(0f).putFloat(0f);
        putVec3(viewCpu, DUSkyRenderer.MOON_DIR.x, DUSkyRenderer.MOON_DIR.y, DUSkyRenderer.MOON_DIR.z);
        viewCpu.putFloat(DUSkyRenderer.moonColor.x).putFloat(DUSkyRenderer.moonColor.y)
                .putFloat(DUSkyRenderer.moonColor.z)
                .putFloat((float) Math.toRadians(DUSkyRenderer.moonRadiusDeg));
        viewCpu.putFloat(DUSkyRenderer.moonEdgeSoftness).putFloat(DUSkyRenderer.moonGlow)
                .putFloat(DUSkyRenderer.moonPhaseOffset).putFloat(0f);
        viewCpu.putFloat(DUSkyRenderer.auroraColorA.x).putFloat(DUSkyRenderer.auroraColorA.y)
                .putFloat(DUSkyRenderer.auroraColorA.z).putFloat(DUSkyRenderer.auroraRuntime);
        viewCpu.putFloat(DUSkyRenderer.auroraColorB.x).putFloat(DUSkyRenderer.auroraColorB.y)
                .putFloat(DUSkyRenderer.auroraColorB.z).putFloat(DUSkyRenderer.auroraScale);
        // Third gradient colour collapses onto B when the 3-colour option is off (no shader branch).
        Vector3f c3 = DUSkyRenderer.auroraUse3 ? DUSkyRenderer.auroraColorC : DUSkyRenderer.auroraColorB;
        viewCpu.putFloat(c3.x).putFloat(c3.y).putFloat(c3.z).putFloat(DUSkyRenderer.auroraWidth);
        viewCpu.putFloat(DUSkyRenderer.auroraH0Rel).putFloat(DUSkyRenderer.auroraThickness)
                .putFloat(DUSkyRenderer.auroraBottomFade).putFloat(DUSkyRenderer.auroraTilt);
        viewCpu.putFloat(DUSkyRenderer.auroraAxisYaw).putFloat(DUSkyRenderer.auroraStop1)
                .putFloat(DUSkyRenderer.auroraStop2).putFloat(DUSkyRenderer.auroraSteps);
        viewCpu.putFloat(DUSkyRenderer.auroraWaveAmp).putFloat(DUSkyRenderer.auroraWaveLen)
                .putFloat(DUSkyRenderer.auroraCamX).putFloat(DUSkyRenderer.auroraCamZ);
        viewCpu.putFloat(DUSkyRenderer.auroraSeed).putFloat(0f).putFloat(0f).putFloat(0f);
        viewCpu.flip();
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(viewBuffer.slice(0, VIEW_SIZE), viewCpu);
    }

    /** Writes every layer's params into its own aligned slot in one buffer. */
    public static void uploadLayers(List<DUSkyLayer> layers) {
        ensure();
        layerCpu.clear();
        int count = Math.min(layers.size(), MAX_LAYERS);
        for (int i = 0; i < count; i++) {
            DUSkyLayer l = layers.get(i);
            layerCpu.position(i * LAYER_SLOT);
            layerCpu.putFloat(l.r).putFloat(l.g).putFloat(l.b).putFloat(0f);
            layerCpu.putFloat(Mth.clamp(l.opacity, 0f, 1f)).putFloat(l.rotation).putFloat(l.scale).putFloat(l.seed);
        }
        layerCpu.position(0);
        layerCpu.limit(count * LAYER_SLOT);
        RenderSystem.getDevice().createCommandEncoder()
                .writeToBuffer(layerBuffer.slice(0, count * LAYER_SLOT), layerCpu);
        layerCpu.clear();
    }

    public static GpuBufferSlice viewSlice() {
        ensure();
        return viewBuffer.slice(0, VIEW_SIZE);
    }

    public static GpuBufferSlice layerSlice(int index) {
        ensure();
        return layerBuffer.slice(index * LAYER_SLOT, LAYER_SLOT);
    }

    private static void putVec3(ByteBuffer buf, float x, float y, float z) {
        buf.putFloat(x).putFloat(y).putFloat(z).putFloat(0f);
    }

    public static void close() {
        if (viewBuffer != null) { viewBuffer.close(); viewBuffer = null; }
        if (layerBuffer != null) { layerBuffer.close(); layerBuffer = null; }
        if (viewCpu != null) { MemoryUtil.memFree(viewCpu); viewCpu = null; }
        if (layerCpu != null) { MemoryUtil.memFree(layerCpu); layerCpu = null; }
    }
}
