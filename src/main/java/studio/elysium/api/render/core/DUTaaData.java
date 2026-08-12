package studio.elysium.api.render.core;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * std140 UBO for the temporal resolve pass (P2-2 Stage A: camera-only reprojection + history
 * blend; jitter/TAA proper is Stage B). Sibling to {@link DUViewData}, which carries the
 * <i>current</i> frame's inverse matrices — this one carries the <i>previous</i> frame's forward
 * view-projection plus the camera's world-space delta, so the resolve shader can reproject a
 * current-frame pixel into last frame's screen UV.
 *
 * <p>Layout (96 bytes): {@code uPrevViewProj} (mat4, 64) — previous frame's
 * {@code projection * viewRotation} (both camera-relative, matching the {@link DUViewData}
 * capture convention); {@code uCamDelta} (vec4, 16) — {@code currentCamPos - previousCamPos}
 * in world space (w = velocity G-buffer usable this frame); {@code uParams} (vec4, 16) — {@code (blendFactor,
 * clipGamma, historyValid, waterDamp)}.</p>
 *
 * <p>{@link #setFrame} must be called every frame (even while disabled) right after the camera
 * matrices are captured, so the "previous" state is never stale when the effect is toggled on.</p>
 */
public final class DUTaaData {
    public static final int STD140_SIZE = 96;

    /** Stage A defaults: off until in-game verified. */
    public static boolean enabled = false;
    /** History weight: higher = smoother/more converged, more ghosting risk. */
    public static float blendFactor = 0.65F;
    /** Variance-clip width in sigmas (the gamma in mu ± gamma*sigma). Lower = tighter box, less
     *  ghosting, more flicker; higher = the reverse. ~1.0-1.5 is the useful range. */
    public static float clipGamma = 1.25F;
    /**
     * History-weight multiplier on water pixels (water G-buffer mask). Water is animated geometry
     * with no motion vectors, so full-strength history low-passes the wave animation into a cloudy
     * smear at a still camera — damp it instead. 1.0 = no damping.
     */
    public static float waterDamp = 0.3F;

    // Stage B — sub-pixel projection jitter (real TAA). Applied by CameraJitterMixin at the single
    // projection source (Camera.extractRenderState -> cameraState.projectionMatrix), so vanilla,
    // Sodium, and every depth-based pass render — and DUViewData/DUTaaData capture — the SAME
    // jittered matrix. The cull frustum uses a separate matrix and stays unjittered.
    public static boolean jitterEnabled = true;
    /** Jitter amplitude in pixels (1.0 = the standard ±0.5px spread). */
    public static float jitterScale = 1.0F;
    /** Current frame's jitter in NDC units, for debug readout (0 while inactive). */
    public static float jitterX = 0.0F;
    public static float jitterY = 0.0F;
    private static int jitterFrame = 0;

    /**
     * Advance the R2 (2D golden-ratio) sequence and compute this frame's NDC jitter. Called once
     * per frame by the mixin, before the jitter is folded into the projection matrix.
     */
    public static void advanceJitter(int width, int height) {
        prevJitterXv = jitterX;
        prevJitterYv = jitterY;
        jitterFrame = (jitterFrame + 1) & 1023;
        float px = fract(jitterFrame * 0.7548776662F) - 0.5F;   // R2 low-discrepancy sequence
        float py = fract(jitterFrame * 0.5698402910F) - 0.5F;
        jitterX = px * jitterScale * 2.0F / width;              // pixels -> NDC (span is 2)
        jitterY = py * jitterScale * 2.0F / height;
    }

    /** This frame's camera translation magnitude (world blocks), from {@link #setFrame}. */
    public static float camDeltaLength() {
        return (float) Math.sqrt(deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ);
    }

    /** Zero the published jitter (rendering unjittered this frame). */
    public static void clearJitter() {
        jitterX = 0.0F;
        jitterY = 0.0F;
    }

    private static float fract(float v) {
        return v - (float) Math.floor(v);
    }

    private static final Matrix4f prevViewProj = new Matrix4f();
    private static final Matrix4f currViewProj = new Matrix4f();
    private static boolean havePrev = false;
    private static double prevX, prevY, prevZ;
    private static float deltaX, deltaY, deltaZ;

    private static GpuBuffer buffer;
    private static ByteBuffer cpu;

    private DUTaaData() {}

    /**
     * Record this frame's camera state and rotate last frame's into the "previous" slots.
     * Call once per frame at matrix-capture time, before {@link #upload}.
     */
    /** Plain frame counter (always advances, unlike the jitter sequence). Drives temporal IGN. */
    private static int frameCounter = 0;

    /**
     * Golden-ratio temporal offset for interleaved-gradient-noise rotation (shadow PCF, SSAO).
     * Non-zero only while the TAA resolve is on — without it a per-frame rotation just boils.
     */
    public static float temporalIgnOffset() {
        return enabled ? (float) ((frameCounter * 0.61803398875) % 1.0) : 0.0F;
    }

    // ---- P3-1 velocity: the last COMPLETED frame's capture, read at terrain-draw time -------------
    // (During frame N's terrain draw, currViewProj/prev* still hold frame N-1's setFrame values.)

    /** The last captured frame's {@code proj * viewRotation} (prev-camera-relative, jitter included). */
    public static Matrix4f lastCapturedViewProj() {
        return currViewProj;
    }

    /** True once a frame has been captured (the velocity binds are meaningless before). */
    public static boolean hasCapture() {
        return havePrev;
    }

    public static double lastCamX() {
        return prevX;
    }

    public static double lastCamY() {
        return prevY;
    }

    public static double lastCamZ() {
        return prevZ;
    }

    // Previous frame's jitter (stashed by nextJitter before it advances), for the velocity
    // write's jitter-delta correction — both stored matrices carry their own frame's jitter.
    private static float prevJitterXv = 0.0F;
    private static float prevJitterYv = 0.0F;

    public static float prevJitterX() {
        return prevJitterXv;
    }

    public static float prevJitterY() {
        return prevJitterYv;
    }

    public static void setFrame(Matrix4fc projection, Matrix4fc viewRotation, Vec3 camPos) {
        frameCounter = (frameCounter + 1) & 0xFFFF;
        prevViewProj.set(currViewProj);
        currViewProj.set(projection).mul(viewRotation);
        if (havePrev) {
            deltaX = (float) (camPos.x - prevX);
            deltaY = (float) (camPos.y - prevY);
            deltaZ = (float) (camPos.z - prevZ);
        } else {
            prevViewProj.set(currViewProj);   // first frame: prev == current, delta 0
            deltaX = deltaY = deltaZ = 0.0F;
            havePrev = true;
        }
        prevX = camPos.x;
        prevY = camPos.y;
        prevZ = camPos.z;
    }

    private static void ensure() {
        if (buffer != null) {
            return;
        }
        cpu = MemoryUtil.memAlloc(STD140_SIZE);
        buffer = RenderSystem.getDevice().createBuffer(
                () -> "Elysium DUTaa UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                STD140_SIZE
        );
    }

    /**
     * Upload for this frame's resolve pass. {@code historyValid} gates the very first blend;
     * {@code waterMaskUsable} is whether the bound water G-buffer holds fresh mask data this frame
     * (otherwise the damp factor is forced to 1 = no-op, so a stale/absent mask never damps);
     * {@code velocityUsable} (rides {@code uCamDelta.w}) is whether the bound velocity G-buffer
     * holds fresh terrain motion vectors this frame.
     */
    public static void upload(boolean historyValid, boolean waterMaskUsable, boolean velocityUsable) {
        ensure();
        cpu.clear();
        prevViewProj.get(0, cpu);            // absolute write, column-major
        cpu.position(64);
        cpu.putFloat(deltaX).putFloat(deltaY).putFloat(deltaZ).putFloat(velocityUsable ? 1.0F : 0.0F);
        cpu.putFloat(blendFactor);
        cpu.putFloat(clipGamma);
        cpu.putFloat(historyValid ? 1.0F : 0.0F);
        cpu.putFloat(waterMaskUsable ? waterDamp : 1.0F);
        cpu.flip();
        cpu.limit(STD140_SIZE);
        cpu.position(0);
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
