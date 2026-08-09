package studio.elysium.api.render.core;

import org.joml.Vector3f;

/**
 * Water-material parameters for the depth-aware water injected into Sodium's translucent terrain
 * pass (see {@code mixin/sodium/SodiumShaderLoaderMixin} for the GLSL inject and
 * {@code client/render/water/DUWater} for the per-frame uniform binding).
 *
 * <p>Unlike the look-stack UBOs ({@link DULookData}), these are <b>not</b> a std140 buffer: we
 * bind them as plain GL uniforms straight onto Sodium's shared terrain program, whose UBO binding space
 * we don't own. So this class is just a tunable holder the debug panel writes and {@code DUWater} reads.</p>
 *
 * <p>All values are independent, clean-room defaults (standard depth-fade / fresnel / foam constants);</p>
 */
public final class DUWaterData {
    private DUWaterData() {}

    public static boolean enabled = true;
    /** Debug: paints every fragment the water material branch touches solid magenta. */
    public static boolean debugProbe = false;

    // --- Depth-fade material (drives surface alpha + fog from the through-water path length) ---
    /** Exponential falloff rate for surface alpha vs. the view-ray path through water (per block). */
    public static float alphaK = 0.35F;
    /** Shoreline clarity floor (thin water never fully opaque). Also the body-colour floor over
     *  unlit deep voids: raised 0.18 -> 0.30 so vanilla's zero-skylight seabed reads as water
     *  colour instead of black (a screen-space lift can't recover written zeros). */
    public static float alphaMin = 0.30F;
    /** Deep-water opacity ceiling. */
    public static float alphaMax = 0.92F;
    /** Exponential falloff rate for the deep-water fog tint (per block). */
    public static float fogDensity = 0.18F;
    /** Tint deep water settles toward as the path length grows. */
    public static final Vector3f deepColor = new Vector3f(0.015F, 0.11F, 0.16F);
    /** Multiplier applied to the lit scene colour for shallow (clear) water. */
    public static final Vector3f shallowColor = new Vector3f(0.55F, 0.85F, 0.92F);

    // --- Shoreline foam (from the world-up Y-delta between the water surface and the geometry behind) ---
    /** Vertical separation (blocks) over which the foam band fades out. */
    public static float foamWidth = 0.55F;
    /** Foam colour. */
    public static final Vector3f foamColor = new Vector3f(0.95F, 0.98F, 1.0F);

    // --- Fresnel + sun glint ---
    /** Normal-incidence reflectance. Artistically raised — physical water is ~0.02, which reads
     *  as near-clear glass from standing height; 0.10 gives the surface a visible sky sheen. */
    public static float fresnelF0 = 0.10F;
    /** Schlick exponent: 5.0 is physical, lower broadens the reflective band toward mid angles. */
    public static float fresnelPow = 3.0F;
    /** Master gloss dial: scales the WHOLE fresnel (planar blend, glint, SSR gbuf) — F0 only
     *  sets the Schlick floor and barely moves the visible mid/grazing sheen. */
    public static float reflectivity = 0.65F;
    /** How strongly the biome water tint (via the sprite's v_Color) colours the refraction
     *  path's in-scatter: 0 = the global scatterColor everywhere, 1 = full biome hue. */
    public static float biomeTint = 0.7F;
    /** GGX roughness for the sun specular (~0.08 matches the old exponent-220 lobe width). */
    public static float roughness = 0.08F;
    /** Deprecated no-op: the Phong glint exponent, superseded by GGX {@link #roughness}. Kept so
     *  the debug panel doesn't break; the shader no longer reads it. */
    public static float glint = 220.0F;

    // --- Multi-octave normal perturbation (small-scale surface detail) ---
    /** Base ripple spatial frequency (cycles per block). */
    public static float normalScale = 0.35F;
    /** Slope amount of the perturbation (constant; the old fresnel/skylight scaling is gone —
     *  angular response lives in the SSR grazing roughness boost). Retuned 1.4 → 0.85: the old
     *  effective gain ranged ~0.5 top-down to ~1.4 grazing, so a constant near the middle keeps
     *  the from-above look while cutting the grazing shimmer the old form amplified. */
    public static float normalStrength = 0.85F;
    /** Scroll speed of the octaves over time. */
    public static float normalSpeed = 0.255F;
    /** Regional sea-state variation: 0 = statistically uniform everywhere, higher = calm lanes
     *  and gusty patches (~250-block features; ±this on detail amplitude, ±a third on scale). */
    public static float regionalVariation = 0.45F;

    // --- Gerstner vertex displacement; analytic normal feeds the fsh ---
    /** Whether the water surface is geometrically displaced by the Gerstner sum. */
    public static boolean wavesEnabled = true;
    /** Base wave amplitude (blocks) — the longest wave; shorter waves scale down from this. */
    public static float waveAmplitude = 0.12F;
    /** Base wavelength (blocks) — the longest wave; shorter waves scale down from this. */
    public static float waveLength = 6.0F;
    /** Phase speed multiplier on true deep-water dispersion (omega = speed * sqrt(g*k)); 1.0 is
     *  physical. Default 1.5: the physical base-octave period (~2 s at 6-block wavelength) reads
     *  slow for game feel; 1.5 keeps the dispersion ratios while tightening the tempo. The old
     *  0.275 belonged to the pre-dispersion law (phi = speed * w) and is meaningless here. */
    public static float waveSpeed = 1.5F;
    /** Steepness/sharpness of the trochoidal crests (0 = round sine, →1 = sharp; clamped to avoid loops). */
    public static float waveSteepness = 0.5F;

    // --- Refraction + per-channel surface absorption (opaque-color snapshot path) ---
    /** Screen-space refraction of the opaque scene behind the surface. Off = legacy alpha blend.
     *  Known limit: translucents behind the water (glass, entities) don't show through. */
    public static boolean refractionEnabled = true;
    /** Refraction UV offset gain (FOV-compensated, perspective- and depth-attenuated). */
    public static float refractStrength = 0.5F;
    /** Per-channel Beer-Lambert extinction of the scene seen THROUGH the surface (per block).
     *  Red slope softened from the physical 0.45 — at game scale it blackened every warm-
     *  coloured block (corals) within a ~10-block path; the RATIO still reads as water. */
    public static final Vector3f absorbSigma = new Vector3f(0.28F, 0.08F, 0.045F);
    /** Overall multiplier on {@link #absorbSigma}: lower = clearer water, seabed visible
     *  further down. 0.55 still read as black seabeds from above; 0.30 keeps coral colour
     *  alive through ~15-20 blocks of path. */
    public static float absorptionScale = 0.30F;
    /** In-scatter CHROMA (max-normalized hue, not a lit colour) the column settles toward where
     *  the biome tint doesn't cover; luminance comes from {@link #scatterBright}. */
    public static final Vector3f scatterColor = new Vector3f(0.14F, 0.71F, 1.0F);
    /** Gain on the scatter's luminance (flatAlb's max component × this, clamped to 1): the deep-
     *  water floor colour. Sprite average is dark, so 1.0 reads as navy-black depths; 2.2 blew
     *  out to flat cartoon cyan — 1.6 sits between, still darkening at night via the lightmap. */
    public static float scatterBright = 1.6F;
    /** Per-block-of-depth luminance lift on the scene SEEN THROUGH the surface, countering
     *  vanilla's underwater skylight falloff (submerged blocks/entities render darker with
     *  depth and read "blacked out" through clear water). Capped at 3x. */
    public static float behindLift = 0.12F;

    // --- Underwater surface (camera below the surface: surface seen from below) ---
    /** Tint the underside reflects toward at grazing angles (total internal reflection). */
    public static final Vector3f underColor = new Vector3f(0.02F, 0.10F, 0.14F);
    /** Inverted-fresnel exponent: lower = sharper rise to total internal reflection at grazing. */
    public static float underFresnelPow = 3.0F;
    /** Underside alpha looking straight up (transmissive). */
    public static float underAlphaMin = 0.25F;
    /** Underside alpha at grazing (near-opaque mirror). */
    public static float underAlphaMax = 0.92F;

    // --- Underwater scene fog (a look-stack pass, NOT the surface material) ---
    /** Underwater sun-shaft strength (shadow-map march in the underwater pass; 0 = off). */
    public static float shaftStrength = 0.5F;
    /** Multiplier on VANILLA's submerged-camera fog distances (WaterFogClarityMixin): vanilla's
     *  ~15-30-block dark shroud swallows the scene before our material gets a say. ~3 pushes it
     *  out for a clear bright column; 1 restores vanilla. */
    public static float underwaterClarity = 3.0F;
    /** Whether the submerged scene is tinted by distance toward the underwater colour.
     *  Default OFF — the surface absorption + vanilla underwater visibility read closer to the
     *  reference without a second volume tint; turn on for murkier/moodier water. */
    public static boolean underwaterFog = false;
    /** Base colour the submerged scene fades toward with distance (blended toward the live sky
     *  colour by {@link #underwaterSkyMix} — the bright milky look instead of black depths). */
    public static final Vector3f underwaterFogColor = new Vector3f(0.10F, 0.35F, 0.45F);
    /** How much the LIVE sky colour bleeds into the underwater fog target: sunset turns the
     *  column pink-hazy, night darkens it — the reference look's fog tracks the sky. */
    public static float underwaterSkyMix = 0.55F;
    /** Per-channel extinction (per block) — red dies first, then green, blue carries furthest;
     *  the channel RATIO is what makes submerged scenes read as underwater. Source of truth. */
    public static final Vector3f underwaterSigma = new Vector3f(0.45F, 0.09F, 0.045F);
    /** Overall multiplier on {@link #underwaterSigma} (one debug slider scales all channels).
     *  0.55 keeps colour alive to ~20 blocks; 1.0 read as pitch black past ~10. */
    public static float underwaterFogDensity = 0.55F;

    // --- Ripple simulation (persistent ping-pong height field, world-anchored) ---
    /** Whether the sim runs, displaces the surface, and is layered into the water normal. */
    public static boolean rippleEnabled = true;
    /** Velocity damping per step (energy loss; <1 so ripples fade). */
    public static float rippleDamping = 0.996F;
    /** Lattice propagation coefficient C = (c·dt/dx)² — stability requires < 0.5. */
    public static float ripplePropagation = 0.25F;
    /** Slow per-step height decay so still water settles flat. */
    public static float rippleHeightDecay = 0.999F;
    /** Slope gain when the sim height field is turned into a normal perturbation in the water material. */
    public static float rippleNormalStrength = 6.0F;
    /** World-Y displacement applied to the water surface per unit of simulated height (vertex stage). */
    public static float rippleDisplaceScale = 0.2F;
    /** Debug/source injection amplitude. */
    public static float rippleInjectStrength = 0.6F;
    /** Debug/source injection radius, in world blocks. */
    public static float rippleInjectRadius = 1.0F;
    /** Debug: continuously inject at the captured test-source world point (steady ripple rings). */
    public static boolean rippleTestSource = false;

    // --- Real disturbance sources ---
    /** Moving entities in water leave a wake (a per-frame disturbance at their feet, scaled by speed). */
    public static boolean wakesEnabled = true;
    /** Wake amplitude per (block/tick) of an entity's horizontal speed. */
    public static float wakeStrength = 4.0F;
    /** Wake disturbance radius, in world blocks. */
    public static float wakeRadius = 0.8F;
    /** Minimum horizontal speed (blocks/tick) below which an entity makes no wake. */
    public static float wakeSpeedThreshold = 0.02F;

    /** Player charge radiates ripples from under them onto the water below (event-driven). */
    public static boolean chargeEnabled = true;
    /** Debug: force the "charging" state on (otherwise driven by the player using an item). */
    public static boolean debugCharge = false;
    /** Charge-ripple amplitude per frame while charging. */
    public static float chargeStrength = 0.5F;
    /** Charge-ripple radius, in world blocks. */
    public static float chargeRadius = 1.5F;
}
