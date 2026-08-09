package studio.elysium.api.render.core;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * std140 UBO for the weather wetness pass (P2-7): rain-driven wet-ground darkening + puddles with
 * an analytic sky/sun reflection (real SSR puddles stay deferred with P1-2b). Also holds the
 * CPU-side rain-ripple knobs consumed by {@code DUWaterSim}. Sibling to {@link DUFogData}.
 *
 * <p>Wetness is smoothed CPU-side toward the rain level (fast wetting, slow drying) so surfaces
 * stay damp for a while after rain stops — the mellow "wetness smoothing" idea.</p>
 *
 * <p>Layout (three vec4, 48 bytes):</p>
 * <ol start="0">
 *   <li>{@code uWetA = (wetness, puddleCoverage, puddleScale, wetDarken)}</li>
 *   <li>{@code uWetB = (camX, camY, camZ, glossStrength)} — camera world position, XZ wrapped to
 *       4096 blocks so the float puddle noise stays precise far from the origin.</li>
 *   <li>{@code uWetC = (specPower, occlusionOn, enabled, pad)} — occlusionOn = the sun shadow map
 *       is available this frame and gates wetness to sky-exposed surfaces.</li>
 * </ol>
 */
public final class DUWetData {
    public static final int STD140_SIZE = 48; // three vec4

    public static boolean enabled = true;
    /** -1 = auto (smoothed rain level); >= 0 forces wetness for testing without weather. */
    public static float wetnessOverride = -1.0F;
    /** Puddle area fraction at full wetness (0..1). */
    public static float puddleCoverage = 0.45F;
    /** Puddle noise frequency (1/blocks — 0.07 ≈ 14-block features). */
    public static float puddleScale = 0.07F;
    /** Max albedo darkening on fully wet surfaces. */
    public static float wetDarken = 0.35F;
    /** Puddle sky-reflection gain. */
    public static float glossStrength = 1.0F;
    /** Sun-glint sharpness on puddles. */
    public static float specPower = 64.0F;

    // Rain ripples (consumed by DUWaterSim's injection step, tick-gated there).
    public static boolean rainRipples = true;
    public static int rainDropsPerTick = 10;
    public static float rainDropStrength = 0.15F;
    public static float rainDropRadius = 0.35F;

    /** Smoothed wetness (the auto path). Public for the debug readout. */
    public static float wetness = 0.0F;

    private static final float TAU_WET = 8.0F;    // seconds to wet up in rain
    private static final float TAU_DRY = 40.0F;   // seconds to dry after rain
    private static long lastNanos = 0L;

    private static GpuBuffer buffer;
    private static ByteBuffer cpu;

    private DUWetData() {}

    /** Advance the smoothed wetness toward {@code target} (0..1, the biome-gated rain level). */
    public static void update(float target) {
        long now = System.nanoTime();
        float dt = lastNanos == 0L ? 0.016F : Math.min((now - lastNanos) * 1.0e-9F, 0.25F);
        lastNanos = now;
        float tau = target > wetness ? TAU_WET : TAU_DRY;
        wetness += (target - wetness) * (1.0F - (float) Math.exp(-dt / tau));
    }

    /** The wetness the shader sees: the override when set, else the smoothed rain level. */
    public static float effectiveWetness() {
        return wetnessOverride >= 0.0F ? wetnessOverride : wetness;
    }

    private static void ensure() {
        if (buffer != null) {
            return;
        }
        cpu = MemoryUtil.memAlloc(STD140_SIZE);
        buffer = RenderSystem.getDevice().createBuffer(
                () -> "Elysium DUWet UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                STD140_SIZE
        );
    }

    public static void upload(double camX, double camY, double camZ, boolean occlusionOn) {
        ensure();
        cpu.clear();
        cpu.putFloat(effectiveWetness()).putFloat(puddleCoverage).putFloat(puddleScale).putFloat(wetDarken);
        cpu.putFloat((float) (camX % 4096.0)).putFloat((float) camY).putFloat((float) (camZ % 4096.0))
                .putFloat(glossStrength);
        cpu.putFloat(specPower).putFloat(occlusionOn ? 1.0F : 0.0F).putFloat(enabled ? 1.0F : 0.0F).putFloat(0F);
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
