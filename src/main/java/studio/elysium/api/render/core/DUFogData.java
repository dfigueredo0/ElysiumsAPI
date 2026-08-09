package studio.elysium.api.render.core;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * std140 UBO for the atmospheric fog pass (P2 volumetric/atmospheric fog) and the god-ray fog
 * coupling. Sibling to {@link DULookData}/{@link DUGodrayData}; consumed by {@code du_fog.fsh} and
 * {@code du_godray_mask.fsh} via the shared {@code include/du_fog.glsl} block.
 *
 * <p>The fog model is a dual-axis analytic exponential: density falls off with world height
 * ({@code density(y) = density * exp(-heightFalloff * (y - baseHeight))}, clamped to the base
 * density below {@code baseHeight} so caves don't saturate), integrated in closed form along the
 * view ray — no marching, O(1) per pixel. A border-fog smoothstep at the render-distance edge
 * multiplies in on geometry pixels.</p>
 *
 * <p>Layout (six vec4, 96 bytes):</p>
 * <ol start="0">
 *   <li>{@code uFogA    = (density, heightFalloff, baseHeight, camY)} — camY is the camera's world
 *       height, set per frame.</li>
 *   <li>{@code uFogB    = (near, far, renderDist, enabled)} — depth-linearization planes, the
 *       actual block render distance for border fog, and the runtime enable flag.</li>
 *   <li>{@code uFogCool = (r, g, b, borderStart)} — ambient/away-from-sun fog colour (already
 *       day/night dimmed and atmosphere-tinted at upload); border-fog start as a renderDist fraction.</li>
 *   <li>{@code uFogWarm = (r, g, b, borderEnd)} — sun-forward fog colour; border-fog end fraction.</li>
 *   <li>{@code uFogSun  = (x, y, z, warmPower)} — world-space sun direction + forward-scatter phase
 *       sharpness for the warm blend.</li>
 *   <li>{@code uFogMisc = (skyFogAmount, godrayCoupling, cloudBase, cloudTop)} — how much fog
 *       applies to sky pixels (horizon melt), how strongly fog inscatter feeds the god-ray mask, and
 *       the volumetric-cloud slab altitudes (both 0 when clouds didn't render — fog then treats
 *       cloud pixels as plain sky instead of fogging them by their slab distance).</li>
 * </ol>
 */
public final class DUFogData {
    public static final int STD140_SIZE = 96; // six vec4

    public static boolean enabled = true;
    /** Per-block extinction at {@link #baseHeight}. */
    public static float density = 0.004F;
    /** Exponential falloff per block of altitude above {@link #baseHeight}. */
    public static float heightFalloff = 0.02F;
    /** World Y where density equals {@link #density} (sea level); constant below. */
    public static float baseHeight = 62.0F;
    /** Border fog start/end as fractions of the block render distance. */
    public static float borderStart = 0.85F;
    public static float borderEnd = 1.0F;
    /** Base fog colour before atmosphere tint + day/night dimming. */
    public static final Vector3f baseColor = new Vector3f(0.75F, 0.80F, 0.90F);
    /** Tint the fog by the current dimension's Rayleigh-derived warm/cool (DUAtmosphereTint). */
    public static boolean atmosphereTint = true;
    /** Forward-scatter phase sharpness of the sunward warm colour. */
    public static float warmPower = 8.0F;
    /** Extra density multiplier at full rain: effective = density * (1 + rainBoost * rainLevel). */
    public static float rainBoost = 2.5F;
    /** Fog brightness floor at night (1 = full daytime brightness). */
    public static float nightFloor = 0.15F;
    /** How much fog applies to sky pixels (1 = full horizon melt, 0 = terrain only). */
    public static float skyFogAmount = 1.0F;
    /** God-ray coupling: occluded pixels feed the ray mask by their fog inscatter * this. */
    public static float godrayCoupling = 0.7F;

    /** Set by DUPostChain per frame: enabled && not underwater (the shader-visible flag). */
    public static boolean runtimeEnabled = false;
    /** Volumetric-cloud slab altitudes, set by DUPostChain when the cloud pass ran this frame
     *  (both 0 otherwise). Cloud pixels sit at sky depth; fog uses the ray's slab-entry distance
     *  for them so the deck melts into the horizon like geometry, not like infinite sky. */
    public static float runtimeCloudBase = 0.0F;
    public static float runtimeCloudTop = 0.0F;

    private static GpuBuffer buffer;
    private static ByteBuffer cpu;

    private DUFogData() {}

    private static void ensure() {
        if (buffer != null) {
            return;
        }
        cpu = MemoryUtil.memAlloc(STD140_SIZE);
        buffer = RenderSystem.getDevice().createBuffer(
                () -> "Elysium DUFog UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                STD140_SIZE
        );
    }

    /**
     * Upload this frame's fog parameters. Colours are resolved CPU-side: base colour, tinted by the
     * dimension atmosphere's Rayleigh warm/cool ({@link DUGradeData#autoSkyWarm}/{@code autoSkyCool},
     * refreshed by the caller), dimmed toward {@link #nightFloor} as the sun sets; the warm lobe
     * additionally dies with sun elevation so night fog has no sunward glow.
     */
    public static void upload(float camY, float near, float far, float renderDist, float rainLevel,
                              boolean celestialSky) {
        ensure();
        // No skylight (Nether/End) = no sun: night-floor brightness, no sunward warm lobe.
        float day = celestialSky ? Math.clamp((DUFrameData.sunDir.y + 0.1F) / 0.25F, 0.0F, 1.0F) : 0.0F;
        float bright = nightFloor + (1.0F - nightFloor) * day;
        float coolR = baseColor.x, coolG = baseColor.y, coolB = baseColor.z;
        float warmR = baseColor.x, warmG = baseColor.y, warmB = baseColor.z;
        if (atmosphereTint) {
            coolR *= DUGradeData.autoSkyCool.x; coolG *= DUGradeData.autoSkyCool.y; coolB *= DUGradeData.autoSkyCool.z;
            warmR *= DUGradeData.autoSkyWarm.x; warmG *= DUGradeData.autoSkyWarm.y; warmB *= DUGradeData.autoSkyWarm.z;
        }
        float effDensity = density * (1.0F + rainBoost * rainLevel);

        cpu.clear();
        cpu.putFloat(effDensity).putFloat(heightFalloff).putFloat(baseHeight).putFloat(camY);
        cpu.putFloat(near).putFloat(far).putFloat(renderDist).putFloat(runtimeEnabled ? 1.0F : 0.0F);
        cpu.putFloat(coolR * bright).putFloat(coolG * bright).putFloat(coolB * bright).putFloat(borderStart);
        cpu.putFloat(warmR * bright * day).putFloat(warmG * bright * day).putFloat(warmB * bright * day).putFloat(borderEnd);
        cpu.putFloat(DUFrameData.sunDir.x).putFloat(DUFrameData.sunDir.y).putFloat(DUFrameData.sunDir.z).putFloat(warmPower);
        cpu.putFloat(skyFogAmount).putFloat(godrayCoupling).putFloat(runtimeCloudBase).putFloat(runtimeCloudTop);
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
