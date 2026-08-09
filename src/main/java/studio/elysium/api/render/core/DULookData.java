package studio.elysium.api.render.core;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Per-frame std140 UBO for the look stack. Sibling to {@link DUFrameData}; kept
 * separate so the cinematic-look params (exposure, tonemap operator, bloom, god-ray,
 * and grading controls) evolve independently of the scene-fog UBO.
 *
 * <p>Layout (two vec4, 32 bytes): {@code uTonemap = (exposure, operator, bloomIntensity,
 * bloomThreshold)} where {@code operator} is 0 = Reinhard, 1 = ACES; {@code uScene =
 * (sceneBloomStrength·enabled, sceneBloomThreshold, emissiveBloomStrength·enabled, pad)} — the P2-1
 * option-(a) scene bloom plus the MRT emissive bright-buffer strength.
 * Shaders that only declare the first vec4 keep working (std140 prefix rule; the buffer may be
 * larger than the declared block).</p>
 */
public final class DULookData {
    public static final int STD140_SIZE = 32;

    /** Tone-map operators (must match the branch in du_tonemap.fsh). */
    public static final int OP_REINHARD = 0;
    public static final int OP_ACES = 1;

    public static float exposure = 1.0F;
    public static int operator = OP_ACES;

    public static float bloomThreshold = 1.0F;
    public static float bloomIntensity = 0.6F;
    public static int bloomRadius = 3;

    // Scene-HDR bloom, option (a): threshold the LDR main scene pre-tone-map into the bloom
    // prefilter, so the sun, glowstone, emissive blocks, and SSR sun-glints bloom without a full
    // HDR scene target (option (b), a later rework). LDR-sourced: only near-white texels
    // contribute, ramped up by strength.
    public static boolean sceneBloomEnabled = true;
    public static float sceneBloomStrength = 0.8F;
    /** Base (nighttime) threshold — the debug slider. Daytime is clamped up: see DUPostChain. */
    public static float sceneBloomThreshold = 0.80F;
    /** Per-frame effective threshold (day/night-adaptive), set by DUPostChain before upload. */
    public static float runtimeSceneThreshold = 0.95F;

    // Scene-HDR bloom, MRT bright-buffer (DUEmissiveBuffer): per-material emissive bloom from the
    // terrain light UV — knows glowstone from sunlit snow, unlike the LDR threshold above.
    public static boolean emissiveBloomEnabled = true;
    public static float emissiveBloomStrength = 1.0F;
    /** Per-frame effective strength (zeroed when the buffer is stale/absent), set by DUPostChain. */
    public static float runtimeEmissiveStrength = 0.0F;

    private static GpuBuffer buffer;
    private static ByteBuffer cpu;

    private DULookData() {}

    private static void ensure() {
        if (buffer != null) {
            return;
        }
        cpu = MemoryUtil.memAlloc(STD140_SIZE);
        buffer = RenderSystem.getDevice().createBuffer(
                () -> "Elysium DULook UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                STD140_SIZE
        );
    }

    public static void upload() {
        ensure();
        cpu.clear();
        cpu.putFloat(exposure);
        cpu.putFloat((float) operator);
        cpu.putFloat(bloomIntensity);
        cpu.putFloat(bloomThreshold);
        cpu.putFloat(sceneBloomEnabled ? sceneBloomStrength : 0.0F);
        cpu.putFloat(runtimeSceneThreshold);
        cpu.putFloat(runtimeEmissiveStrength);
        cpu.putFloat(0.0F);
        cpu.flip();
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(0, STD140_SIZE), cpu);
    }

    public static GpuBufferSlice slice() {
        ensure();
        return buffer.slice(0, STD140_SIZE);
    }

    public static void close() {
        if (buffer != null) {
            buffer.close();
            buffer = null;
        }
        if (cpu != null) {
            MemoryUtil.memFree(cpu);
            cpu = null;
        }
    }
}
