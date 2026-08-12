package studio.elysium.api.render.sky;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import studio.elysium.api.render.core.DUFrameData;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.compat.DUIrisCompat;
import studio.elysium.api.render.post.DUPostChain;
import studio.elysium.api.render.sky.planet.DUPlanetRenderer;

import java.util.HashSet;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Composites the active {@link DUSkybox}'s layers onto the main color target at
 * {@code AfterSky} (right after vanilla draws the sky, before terrain). Each layer is a fullscreen
 * pass with no depth write, so terrain/entities still draw over the sky. Reuses the {@code DUPostChain}
 * fullscreen-pass pattern; guarded so it degrades gracefully if the hook is inside an open pass.
 */
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUSkyRenderer {
    private DUSkyRenderer() {}

    private static boolean enabled = false;
    private static boolean warnedOnce = false;
    private static DUSkybox active = DUSkybox.airlessStarfield();

    // Reused each frame so we don't churn a new Matrix4f (and its native-free analogues) per frame.
    private static final Matrix4f INV_VIEW_PROJ = new Matrix4f();
    private static final Vector3f SUN_DIR = new Vector3f();

    /**
     * Dimensions in which the custom skybox is allowed to composite. Explicit + configurable so it
     * never overrides a dimension's sky unintentionally. Defaults to the Overworld for testing;
     * for production, narrow this to your space/planet dimensions.
     */
    private static final Set<Identifier> ALLOWED_DIMENSIONS = new HashSet<>(Set.of(Level.OVERWORLD.identifier()));

    /** Equirect sampling: wrap horizontally (U), clamp at the poles (V). */
    private static GpuSampler equirectSampler() {
        return RenderSystem.getSamplerCache().getSampler(
                AddressMode.REPEAT, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR, false);
    }

    /** Cubemap sampling: clamp both axes. */
    private static GpuSampler cubeSampler() {
        return RenderSystem.getSamplerCache().getSampler(
                AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR, false);
    }

    public static boolean isDimensionAllowed(Identifier dimension) {
        return ALLOWED_DIMENSIONS.contains(dimension);
    }

    public static void setDimensionAllowed(Identifier dimension, boolean allow) {
        if (allow) {
            ALLOWED_DIMENSIONS.add(dimension);
        } else {
            ALLOWED_DIMENSIONS.remove(dimension);
        }
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
        if (!value) {
            // Deterministically release the UBOs + native ByteBuffers + cubemap textures when the
            // skybox is off; they lazily re-create on the next enabled frame.
            DUSkyData.close();
            DUCubemap.closeAll();
            DUAtmosphereLuts.close();
        }
    }

    // ---- Custom sun (P2-10): crisp disc + halo replacing vanilla's square sun sprite --------------
    /** Master toggle — the future "shaderpack setting": vanilla sun vs custom disc. */
    public static boolean customSunEnabled = false;
    public static final Vector3f sunColor = new Vector3f(1.0F, 0.98F, 0.94F);
    /** Angular radius of the disc in degrees (vanilla's square quad reads ~8.5° half-angle). */
    public static float sunRadiusDeg = 3.0F;
    /** Edge softness as a fraction of the radius (0 = razor edge). */
    public static float sunEdgeSoftness = 0.1F;
    /** Halo (forward-scatter glow) strength around the disc. */
    public static float sunGlow = 0.3F;

    // ---- Custom moon (P2-10): disc + procedural phase crescent, same replace pattern --------------
    public static boolean customMoonEnabled = false;
    public static final Vector3f moonColor = new Vector3f(0.86F, 0.90F, 1.0F);
    public static float moonRadiusDeg = 2.5F;
    public static float moonEdgeSoftness = 0.12F;
    public static float moonGlow = 0.15F;
    /** Per-frame, set in {@link #onAfterSky}: moon direction + phase shadow offset (radians). */
    public static final Vector3f MOON_DIR = new Vector3f(0.0F, -1.0F, 0.0F);
    public static float moonPhaseOffset = 0.0F;

    // ---- Aurora (P2-10, volumetric): raymarched curtains in a tilted world-space slab -------------
    public static boolean auroraEnabled = false;
    public static float auroraStrength = 1.0F;
    /** Pattern frequency multiplier for the flow/striation noise. */
    public static float auroraScale = 1.0F;
    public static float auroraSpeed = 1.0F;
    /** Only show over biomes cold enough to snow at the camera (the borealis feel). */
    public static boolean auroraColdBiomesOnly = false;
    /** Slab base altitude above SEA LEVEL (world-anchored — jumping/view-bob must not move it). */
    public static float auroraHeight = 200.0F;
    public static float auroraThickness = 80.0F;
    /** Per-frame slab base relative to the camera, from the world-anchored altitude. */
    public static float auroraH0Rel = 150.0F;
    /** Fraction of the slab height over which the bright bottom edge fades in. */
    public static float auroraBottomFade = 0.15F;
    /** Slab tilt (degrees) and the world-yaw of the tilt axis — the band needn't be horizontal. */
    public static float auroraTilt = 0.0F;
    public static float auroraAxisYaw = 0.0F;
    /** Sinuous band: sideways amplitude and wavelength (blocks), and curtain half-width. */
    public static float auroraWaveAmp = 250.0F;
    public static float auroraWaveLen = 900.0F;
    public static float auroraWidth = 35.0F;
    /** Multiple parallel curtains (real aurora is never a single band) and their spacing. */
    public static int auroraBands = 3;
    public static float auroraBandSpacing = 450.0F;
    /** Raymarch sample count — THE quality/cost dial (lower for weaker GPUs). */
    public static int auroraSteps = 24;
    /** 3-colour height gradient (bottom -> mid -> top) with two editable stops. */
    public static final Vector3f auroraColorA = new Vector3f(0.10F, 1.00F, 0.45F);
    public static final Vector3f auroraColorB = new Vector3f(0.20F, 0.55F, 1.00F);
    public static final Vector3f auroraColorC = new Vector3f(0.80F, 0.20F, 0.90F);
    public static boolean auroraUse3 = true;
    public static float auroraStop1 = 0.35F;
    public static float auroraStop2 = 0.75F;
    /** Per-frame effective strength (all gates applied); 0 skips the pass. */
    public static float auroraRuntime = 0.0F;
    /** Per-frame wrapped camera XZ — anchors the volume to the world for real parallax. */
    public static float auroraCamX = 0.0F;
    public static float auroraCamZ = 0.0F;
    /** Per-night seed (MC day number): every band re-rolls its wave shape each night. */
    public static float auroraSeed = 0.0F;

    /**
     * True when the custom sun will actually draw this frame — the EXACT condition the
     * {@code SkyRendererSunMixin} uses to suppress vanilla's sprite, so there is never a frame with
     * both suns or no sun (Iris active, disallowed dimension, or a sky-pass failure all fall back
     * to the vanilla sprite).
     */
    public static boolean customSunReplacesVanilla() {
        return customSunEnabled && skyFxDimensionActive();
    }

    /** Same contract as {@link #customSunReplacesVanilla} for the moon sprite. */
    public static boolean customMoonReplacesVanilla() {
        return customMoonEnabled && skyFxDimensionActive();
    }

    private static boolean skyFxDimensionActive() {
        Minecraft mc = Minecraft.getInstance();
        return !DUIrisCompat.shaderPackActive()
                && mc.level != null
                && ALLOWED_DIMENSIONS.contains(mc.level.dimension().identifier());
    }

    public static DUSkybox active() {
        return active;
    }

    public static void setActive(DUSkybox skybox) {
        active = skybox;
    }

    @SubscribeEvent
    public static void onAfterSky(RenderLevelStageEvent.AfterSky event) {
        boolean planets = DUPlanetRenderer.isEnabled();
        boolean sun = customSunEnabled;
        boolean moon = customMoonEnabled;
        if (!enabled && !planets && !sun && !moon && !auroraEnabled) {
            return;
        }
        // When an Iris shaderpack is active it replaces the sky pass; stand down and let it drive.
        if (DUIrisCompat.shaderPackActive()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        // Dimension gate: only composite where explicitly allowed (don't override other skies).
        if (mc.level == null || !ALLOWED_DIMENSIONS.contains(mc.level.dimension().identifier())) {
            return;
        }
        RenderTarget main = mc.getMainRenderTarget();
        GpuTextureView colorView = main.getColorTextureView();
        if (colorView == null) {
            return;
        }

        List<DUSkyLayer> layers = active.layers();

        // Count drawable sky layers; planets are tracked separately so the planet pass can run even
        // when no sky layer will draw (and vice-versa).
        int drawable = 0;
        if (enabled) {
            for (DUSkyLayer l : layers) {
                if (l.enabled && l.opacity > 0.0f) {
                    drawable++;
                }
            }
        }
        // Nothing to draw at all -> skip every per-frame GPU op (uploads, encoder, passes).
        if (drawable == 0 && !planets && !sun && !moon && !auroraEnabled) {
            return;
        }

        float partialTick = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);

        // Real, dimension-aware sun: use the same SUN_ANGLE the vanilla sky renderer uses, and the
        // same rotation math (YP -90 then XP(sunAngle) applied to local up) -> (-sin, cos, 0).
        Camera camera = mc.gameRenderer.getMainCamera();
        float sunAngle = camera.attributeProbe().getValue(EnvironmentAttributes.SUN_ANGLE, partialTick)
                * (float) (Math.PI / 180.0);
        SUN_DIR.set(-(float) Math.sin(sunAngle), (float) Math.cos(sunAngle), 0f);
        DUFrameData.applySunPath(SUN_DIR);

        // Moon: same rotation math off the MOON_ANGLE attribute, phase from the MOON_PHASE attribute.
        // Phase shadow: a same-size circle offset along the orbit tangent — 2.2r fully clears the
        // disc at full moon (index 0), 0 covers it at new moon (index 4); waning/waxing flip sides.
        if (moon) {
            float moonAngle = camera.attributeProbe().getValue(EnvironmentAttributes.MOON_ANGLE, partialTick)
                    * (float) (Math.PI / 180.0);
            MOON_DIR.set(-(float) Math.sin(moonAngle), (float) Math.cos(moonAngle), 0f);
            DUFrameData.applySunPath(MOON_DIR);
            int p = camera.attributeProbe().getValue(EnvironmentAttributes.MOON_PHASE, partialTick).index();
            float coverage = 1.0F - Math.min(p, 8 - p) / 4.0F;      // 1 = full, 0 = new
            float side = (p >= 1 && p <= 3) ? 1.0F : -1.0F;         // waning vs waxing
            moonPhaseOffset = side * coverage * 2.2F * (float) Math.toRadians(moonRadiusDeg);
        }

        // Aurora gates (all CPU-side): night (sun well below the horizon), clear-ish weather, and
        // optionally a cold-biome check at the camera. Zero result skips the pass entirely.
        auroraRuntime = 0.0F;
        if (auroraEnabled) {
            float night = Mth.clamp((-SUN_DIR.y - 0.05F) / 0.15F, 0.0F, 1.0F);
            float weather = 1.0F - 0.7F * mc.level.getRainLevel(partialTick);
            float biome = 1.0F;
            if (auroraColdBiomesOnly) {
                BlockPos bp = BlockPos.containing(camera.position());
                biome = mc.level.getBiome(bp).value().coldEnoughToSnow(bp, mc.level.getSeaLevel()) ? 1.0F : 0.0F;
            }
            auroraRuntime = auroraStrength * night * weather * biome;
            // World-anchored volume: wrapped camera XZ keeps shader floats precise while giving real
            // parallax as the camera moves. The slab base is anchored to ABSOLUTE world Y (sea level
            // + altitude) — computed camera-relative per frame, so jumping or the view-bob's eye
            // wobble no longer drags the aurora along. May go NEGATIVE (camera inside/above the
            // slab): the shader's general slab intersection handles all cases, so players flying
            // past the aurora — or up toward the space-dimension handoff — see it correctly below.
            auroraCamX = (float) (camera.position().x % 8192.0);
            auroraCamZ = (float) (camera.position().z % 8192.0);
            auroraH0Rel = 63.0F + auroraHeight - (float) camera.position().y;
            // New wave shapes every night: seed from the CLOCK time's day number (26.1's rename of
            // day time) — it follows /time and the visible day/night cycle, unlike getGameTime()
            // which is monotonic world ticks and never re-rolled the seed. Constant across one
            // night (increments at the morning boundary).
            auroraSeed = (float) ((mc.level.getDefaultClockTime() / 24000L) % 1024L);
        }
        boolean aurora = auroraRuntime > 0.001F;

        // Robust per-pixel ray reconstruction: invert (projection * rotation-only modelview). The
        // event's modelview is the camera view rotation (no translation) at the sky pass, so the
        // unprojected far point is a pure world-space direction. Projection comes from the level's
        // camera render state (the event has no projection getter), with the view-bob/hurt-tilt
        // transform re-applied (DUPostChain.applyBob) — the scene renders with a bobbed projection
        // that never lands CPU-side, and reconstructing with the clean one made the sun/moon discs
        // bob against the world. Reuses INV_VIEW_PROJ.
        var camState = event.getLevelRenderState().cameraRenderState;
        Matrix4f invViewProj = DUPostChain
                .applyBob(mc, camState, INV_VIEW_PROJ.set(camState.projectionMatrix))
                .mul(event.getModelViewMatrix())
                .invert();
        float time = mc.level.getGameTime() + partialTick;

        try {
            DUSkyData.uploadView(invViewProj, SUN_DIR, time);

            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();

            // P3-2: (re)generate the atmosphere LUTs before any layer samples them. Fail-soft
            // inside; when it latches off, the atmosphere layer below is skipped.
            DUAtmosphereLuts.prepare(encoder, SUN_DIR);

            if (drawable > 0) {
                DUSkyData.uploadLayers(layers);
                for (int i = 0; i < layers.size() && i < DUSkyData.MAX_LAYERS; i++) {
                    DUSkyLayer layer = layers.get(i);
                    if (!layer.enabled || layer.opacity <= 0.0f) {
                        continue;
                    }
                    RenderPipeline pipeline = DUSkyPipelines.forLayer(layer);

                    // Texture/cubemap layers bind their image to Sampler0; skip if not loaded yet.
                    GpuTextureView bindView = null;
                    GpuSampler bindSampler = null;
                    if (layer.type == DUSkyLayer.Type.TEXTURE && layer.texture != null) {
                        AbstractTexture tex = mc.getTextureManager().getTexture(layer.texture);
                        bindView = tex == null ? null : tex.getTextureView();
                        bindSampler = equirectSampler();
                    } else if (layer.type == DUSkyLayer.Type.CUBEMAP && layer.texture != null) {
                        bindView = DUCubemap.getOrLoad(layer.texture);
                        bindSampler = cubeSampler();
                    }
                    boolean sampled = layer.type == DUSkyLayer.Type.TEXTURE || layer.type == DUSkyLayer.Type.CUBEMAP;
                    if (sampled && bindView == null) {
                        continue;
                    }
                    // P3-2: the atmosphere layer draws from the sky-view LUT; without it (gen
                    // failed/latched) there is nothing correct to draw — skip, vanilla sky shows.
                    boolean atmosphere = layer.type == DUSkyLayer.Type.ATMOSPHERE;
                    if (atmosphere && !DUAtmosphereLuts.ready()) {
                        continue;
                    }

                    int idx = i;
                    GpuTextureView view = bindView;
                    GpuSampler sampler = bindSampler;
                    try (RenderPass pass = encoder.createRenderPass(
                            () -> "DU sky layer", colorView, OptionalInt.empty(), null, OptionalDouble.empty())) {
                        pass.setPipeline(pipeline);
                        pass.setUniform("DUSkyView", DUSkyData.viewSlice());
                        pass.setUniform("DUSkyLayer", DUSkyData.layerSlice(idx));
                        if (atmosphere) {
                            pass.setUniform("DUAtmo", DUAtmosphereLuts.uboSlice());
                            pass.bindTexture("SkyViewSampler", DUAtmosphereLuts.skyViewView(),
                                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
                        }
                        if (view != null) {
                            pass.bindTexture("Sampler0", view, sampler);
                        }
                        pass.draw(0, 3);
                    }
                }
            }

            // Sky FX (P2-10), after the layers (on top of the atmosphere gradient), before the
            // planets so a transiting body can occlude them. Vanilla's sun/moon sprites are
            // suppressed by SkyRendererSunMixin under the identical *ReplacesVanilla() gates.
            // Order: aurora (highest atmosphere) behind the celestial discs.
            if (aurora) {
                runSkyFxPass(encoder, colorView, "DU sky aurora", DUSkyPipelines.AURORA);
            }
            if (moon) {
                runSkyFxPass(encoder, colorView, "DU sky moon", DUSkyPipelines.MOON);
            }
            if (sun) {
                runSkyFxPass(encoder, colorView, "DU sky sun", DUSkyPipelines.SUN);
            }

            // Planets composite after the sky layers (so they sit in front of the starfield) but at
            // the same AfterSky stage, so terrain still overdraws them (correct occlusion for orbital
            // bodies beyond render distance — no depth sampling needed; terrain depth isn't populated
            // at AfterSky anyway). Decision 4 (ratified): keep this. If a future effect needs a planet
            // partially occluded by a NEAR hill while still in front of mid-scene geometry, add a
            // sibling pass at AfterSolidBlocks that samples the now-populated depth buffer (reuse
            // du_fog.fsh's linearizeDepth) — do NOT build it now. The per-planet light source is
            // SUN_DIR here (a normal dimension); a space dimension would pass the star direction.
            if (planets) {
                DUPlanetRenderer.composite(encoder, colorView, camera.position(), SUN_DIR);
            }
        } catch (Exception e) {
            if (!warnedOnce) {
                warnedOnce = true;
                ElysiumAPI.LOGGER.warn("[Elysium's API] Sky/planet composite failed; disabling. "
                        + "The AFTER_SKY hook may need to move.", e);
            }
            enabled = false;
            DUPlanetRenderer.setEnabled(false);
            customSunEnabled = false;   // fall back to the vanilla sprites (the mixin gates read these)
            customMoonEnabled = false;
            auroraEnabled = false;
        }
    }

    private static void runSkyFxPass(CommandEncoder encoder, GpuTextureView colorView,
                                     String label, RenderPipeline pipeline) {
        try (RenderPass pass = encoder.createRenderPass(
                () -> label, colorView, OptionalInt.empty(), null, OptionalDouble.empty())) {
            pass.setPipeline(pipeline);
            pass.setUniform("DUSkyView", DUSkyData.viewSlice());
            pass.draw(0, 3);
        }
    }
}
