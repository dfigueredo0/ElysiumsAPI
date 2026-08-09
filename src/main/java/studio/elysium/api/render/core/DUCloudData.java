package studio.elysium.api.render.core;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;
import studio.elysium.api.render.post.DUPostChain;

import java.nio.ByteBuffer;

/**
 * std140 UBO for the raymarched volumetric cloud pass ({@code du_clouds.fsh}). Sibling to
 * {@link DUFogData}/{@link DUSsaoData}. All light/ambient colours, weather modulation and the
 * day/night light flip are resolved CPU-side here so the shader stays branch-light.
 *
 * <p>Layout (nine vec4, 144 bytes):</p>
 * <ol start="0">
 *   <li>{@code uCloudA = (camX, camY, camZ, time)} — world camera position + game time in ticks.</li>
 *   <li>{@code uCloudB = (windOffX, windOffZ, near, far)} — CPU-accumulated wind offset (blocks)
 *       and the depth-linearization planes.</li>
 *   <li>{@code uCloudC = (baseAlt, topAlt, coverage, density)} — slab altitudes; coverage/density
 *       already rain-modulated.</li>
 *   <li>{@code uCloudD = (noiseScale, maxDist, maxSteps, enabled)}.</li>
 *   <li>{@code uCloudE = (lightDir.xyz, phaseG)} — sun by day, its antipode (moon) by night.</li>
 *   <li>{@code uCloudF = (sunColor.rgb, sunIntensity)} — white → sunset orange → dim moonlight.</li>
 *   <li>{@code uCloudG = (ambColor.rgb, ambientK)} — sky-tinted ambient, incl. lightning flash.</li>
 *   <li>{@code uCloudH = (powderK, multiK, windShear, ignOffset)} — ignOffset is the golden-ratio
 *       temporal jitter phase, 0 while TAA is off (static grain, no crawl).</li>
 *   <li>{@code uCloudI = (distFadeStart, dissolveReach, altPenaltyK, jitterAmplitude)}.</li>
 *   <li>{@code uCloudJ = (detailLod, billowMix, edgeWidth, pad)} — octave band-limit floor
 *       (blocks), the Worley-ish billow mix on the base octave, and the density remap's soft
 *       band (lower = crisper, more separated puffs).</li>
 * </ol>
 */
public final class DUCloudData {
    public static final int STD140_SIZE = 160; // ten vec4

    public static boolean enabled = true;
    /** Cloud slab altitudes. Thin (~26 blocks) on purpose: a thick layer puts the player inside it
     *  and reads as an edge-on band across the horizon; density carries the optical depth instead
     *  (invariant: density × span ≈ const — rescale density when changing the span). */
    public static float baseAltitude = 192.0F;
    public static float topAltitude = 218.0F;
    /** 0 = empty sky … 1 = overcast (remapped in-shader to the noise threshold). */
    public static float coverage = 0.45F;
    /** Per-block extinction inside cloud. Tuned against the 26-block slab. */
    public static float density = 0.35F;
    /** World-to-noise scale (smaller = bigger clouds). */
    public static float noiseScale = 0.007F;
    /** March budget: ray length cap (blocks) and step cap (per-step length is capped in-shader). */
    public static float maxDistance = 12000.0F;
    public static int maxSteps = 32;
    /** Henyey-Greenstein forward-scatter eccentricity. */
    public static float phaseG = 0.75F;
    public static float sunIntensity = 1.2F;
    public static float ambientK = 0.7F;
    /** Powder (dark-edge-toward-light) strength. */
    public static float powderK = 0.6F;
    /** Phase-independent white-body fill so away-from-sun faces aren't dead grey. */
    public static float multiK = 0.4F;
    /** Wind drift speed, blocks per tick. */
    public static float windSpeed = 0.1F;
    /** Vertical wind shear: wind ×(1 + shear · heightFrac). */
    public static float windShear = 1.0F;
    /** Density starts dissolving at this fraction of the march budget (hides far-step jitter noise). */
    public static float distFadeStart = 0.6F;
    /** Horizontal distance at which grazing rays dissolve into the sky (blocks). */
    public static float dissolveReach = 2500.0F;
    /** Subtractive vertical-shape penalty strength (subtracted, never multiplied — a multiplicative
     *  envelope gives every column the same top = flat mesas). */
    public static float altPenaltyK = 0.35F;
    /** Octave band-limit floor in blocks — THE detail-vs-grain dial. Every fBm octave fades out
     *  where its wavelength drops under ~2× max(march step, this). If march grain comes back,
     *  raise this before touching anything else; never detune an octave frequency to fit it. */
    public static float detailLod = 1.5F;
    /** Billow (Worley-ish cauliflower) mix on the base octave, 0 = plain value noise. */
    public static float billowMix = 0.0F;   // pack .b is already perlin-worley; billow = extra ridging only
    /** Density remap softness — the noise band over which density ramps 0→full. Lower = crisper
     *  edges and more separated puffs; higher = merged hazy decks. */
    public static float edgeWidth = 0.08F;
    /** Domain-warp strength (atlas-tile units): bends the noise domain by a low-frequency vector
     *  field so shapes billow and curl instead of straight texture drift. 0 = off. */
    public static float shapeWarp = 0.25F;
    /** March-comb jitter amplitude (0 = none, 1 = full stratum). Lower = calmer residual grain
     *  but step banding creeps back below ~0.4. */
    public static float jitterAmplitude = 0.7F;

    // Temporal jitter phase, advanced by a SMALL irrational step per frame (φ² conjugate ÷ 2)
    // rather than the golden ratio: golden maximizes frame-to-frame decorrelation, which is
    // optimal for convergence and maximally sparkly to the eye — residual grain crawls at full
    // speed. A slow drift covers the same range over a longer window that TAA still integrates.
    private static float jitterPhase;
    /** Base ambient colour before sky tint / day-night dimming. */
    public static final Vector3f ambientColor = new Vector3f(0.55F, 0.62F, 0.75F);
    /** Ambient brightness floor at night. */
    public static float nightFloor = 0.25F;

    // Wind accumulated CPU-side so slider changes don't rescale/teleport the field.
    private static float windOffX, windOffZ;
    private static float lastWindTime = Float.NaN;
    private static final float WIND_DIR_X = 0.9578F, WIND_DIR_Z = 0.2873F; // normalize(1, 0.3)

    // Lightning interior flash: game time the current sky flash ends at (mirrors ClientLevel's
    // private countdown via the setSkyFlashTime mixin).
    private static long flashEndGameTime = Long.MIN_VALUE;

    private static GpuBuffer buffer;
    private static ByteBuffer cpu;

    private DUCloudData() {}

    /** Called by {@code ClientLevelFlashMixin} whenever vanilla starts a sky flash. */
    public static void onSkyFlash(int ticks) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null) {
            flashEndGameTime = mc.level.getGameTime() + ticks;
        }
    }

    /** Gate for the vanilla-cloud suppression mixin: our clouds own the sky this frame. */
    public static boolean replacesVanilla() {
        return enabled && DUPostChain.isEnabled();
    }

    private static void ensure() {
        if (buffer != null) {
            return;
        }
        cpu = MemoryUtil.memAlloc(STD140_SIZE);
        buffer = RenderSystem.getDevice().createBuffer(
                () -> "Elysium DUCloud UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                STD140_SIZE
        );
    }

    /**
     * Upload this frame's cloud parameters. CPU-resolved: wind accumulation, day/night light flip
     * (sun antipode tracks the moon), sun colour across the sunset band, sky-tinted ambient,
     * rain/thunder modulation (coverage/density up, ambient/sun down), lightning interior flash.
     */
    public static void upload(double camX, double camY, double camZ, float near, float far,
                              float rain, float thunder) {
        ensure();
        Minecraft mc = Minecraft.getInstance();
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        float time = (mc.level == null ? 0L : mc.level.getGameTime()) + partial;

        // Wind: integrate from delta ticks (frozen gameTime = frozen clouds, matching vanilla).
        if (!Float.isNaN(lastWindTime)) {
            float dTicks = Math.max(0.0F, time - lastWindTime);
            windOffX += WIND_DIR_X * windSpeed * dTicks;
            windOffZ += WIND_DIR_Z * windSpeed * dTicks;
        }
        lastWindTime = time;

        float elev = DUFrameData.sunDir.y;
        float day = Math.clamp((elev + 0.1F) / 0.25F, 0.0F, 1.0F);
        // Light source: sun above the horizon, its antipode (the moon) below.
        boolean nightLight = elev < -0.05F;
        float lx = nightLight ? -DUFrameData.sunDir.x : DUFrameData.sunDir.x;
        float ly = nightLight ? -DUFrameData.sunDir.y : DUFrameData.sunDir.y;
        float lz = nightLight ? -DUFrameData.sunDir.z : DUFrameData.sunDir.z;

        // Sun colour: white at noon, orange across the sunset band, dim cool moonlight at night.
        float band = Math.clamp(Math.abs(elev) / 0.35F, 0.0F, 1.0F);
        float sunR, sunG, sunB;
        if (nightLight) {
            sunR = 0.12F; sunG = 0.15F; sunB = 0.22F;
        } else {
            sunR = 1.0F + (1.0F - band) * 0.0F;
            sunG = 1.0F - (1.0F - band) * 0.40F;
            sunB = 0.95F - (1.0F - band) * 0.60F;
        }

        // Ambient: sky-tinted (dimension Rayleigh cool), day/night dimmed, weather-darkened.
        float bright = nightFloor + (1.0F - nightFloor) * day;
        float ambR = ambientColor.x, ambG = ambientColor.y, ambB = ambientColor.z;
        if (DUFogData.atmosphereTint) {
            ambR *= DUGradeData.autoSkyCool.x; ambG *= DUGradeData.autoSkyCool.y; ambB *= DUGradeData.autoSkyCool.z;
        }
        float weatherDim = 1.0F - 0.45F * rain - 0.2F * thunder;
        ambR *= bright * weatherDim; ambG *= bright * weatherDim; ambB *= bright * weatherDim;
        float sunDim = 1.0F - 0.7F * rain;

        // Lightning interior flash (unless the accessibility option hides flashes).
        if (mc.level != null && !mc.options.hideLightningFlash().get()) {
            float remain = flashEndGameTime - (mc.level.getGameTime() + partial);
            float flash = Math.clamp(remain / 2.0F, 0.0F, 1.0F) * 1.5F;
            ambR += flash; ambG += flash * 1.1F; ambB += flash * 1.5F;
        }

        float effCoverage = Math.min(0.95F, coverage + 0.25F * rain);
        float effDensity = density * (1.0F + 0.5F * rain);

        cpu.clear();
        cpu.putFloat((float) camX).putFloat((float) camY).putFloat((float) camZ).putFloat(time);
        cpu.putFloat(windOffX).putFloat(windOffZ).putFloat(near).putFloat(far);
        cpu.putFloat(baseAltitude).putFloat(topAltitude).putFloat(effCoverage).putFloat(effDensity);
        cpu.putFloat(noiseScale).putFloat(maxDistance).putFloat(Math.clamp(maxSteps, 8, 96)).putFloat(1.0F);
        cpu.putFloat(lx).putFloat(ly).putFloat(lz).putFloat(phaseG);
        cpu.putFloat(sunR * sunDim).putFloat(sunG * sunDim).putFloat(sunB * sunDim).putFloat(sunIntensity);
        cpu.putFloat(ambR).putFloat(ambG).putFloat(ambB).putFloat(ambientK);
        if (DUTaaData.enabled) {
            jitterPhase = (jitterPhase + 0.19098F) % 1.0F;   // slow drift; 0 = static when TAA off
        }
        cpu.putFloat(powderK).putFloat(multiK).putFloat(windShear)
                .putFloat(DUTaaData.enabled ? jitterPhase : 0.0F);
        cpu.putFloat(distFadeStart).putFloat(dissolveReach).putFloat(altPenaltyK).putFloat(jitterAmplitude);
        cpu.putFloat(detailLod).putFloat(billowMix).putFloat(edgeWidth).putFloat(shapeWarp);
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
