#version 330

// Dragon Universe — Stage C: PCF-soft shadow apply. Screen-space deferred: reconstruct each terrain
// fragment's camera-relative world position from the main depth buffer, project it into the sun's-eye
// light space, then MULTI-TAP percentage-closer-filter the shadow map and MULTIPLY-darken lit,
// sun-facing surfaces by the shadowed fraction. Soft edges (Vogel-spiral PCF, per-pixel rotated by
// interleaved-gradient noise — the same textureless dither as SSAO, purely SPATIAL so it's identical
// every frame -> temporally stable with no TAA to converge a per-frame rotation). Terrain only for now
// (entities/clouds are skipped via the coverage tag). Lit/identity pixels output 1.0 (multiply no-op).


uniform sampler2D DepthSampler;    // main scene depth (.r)
uniform sampler2D NormalSampler;   // geometry-normals MRT: rgb = world-space normal (terrain), a = coverage
uniform sampler2D Shadow0Sampler;  // cascade 0 (tightest/near) sun's-eye depth (.r), ortho linear depth
uniform sampler2D Shadow1Sampler;  // cascade 1
uniform sampler2D Shadow2Sampler;  // cascade 2 (widest — old single-map semantics)
uniform sampler2D ColoredDepthSampler; // Stage D: translucent-occluder sun's-eye depth (.r), cascade-2 extent
uniform sampler2D ColoredTintSampler;  // Stage D: translucent-occluder tint (rgb) + opacity (a)
uniform sampler2D OpaqueDepthSampler;  // pre-translucent depth snapshot (translucent-cover gate)
uniform sampler2D CausticSampler;      // packed noise (REPEAT) — caustic pattern source

layout(std140) uniform DUView {
    mat4 uInvProj;   // clip -> view (for covered-pixel normal reconstruction)
    mat4 uInvView;   // view -> world rotation
    mat4 uProj;
};

layout(std140) uniform DUShadow {  // DUShadowData (448 B)
    mat4 uCascadeVP[3];             // camera-relative light view-projections (shared view/z; xy extent varies)
    mat4 uInvProjBob;               // bob-inclusive inverse projection (matches the depth buffer)
    mat4 uInvViewBob;               // bob-inclusive inverse modelview (-> camera-relative world)
    vec4 uBias;                     // x=depthBias, y=normalOffset, z=slopeBias, w=strength
    vec4 uSun;                      // xyz = world sun dir, w = horizon fade
    vec4 uTint;                     // rgb = shadow tint, w = free
    vec4 uPcf;                      // x=filter radius (texels), y=tap count, z=penumbra scale, w=temporal IGN offset
    vec4 uColored;                  // Stage D: x=strength, y=filter taps, z=filter radius (texels), w=enabled
    vec4 uCascadeTexel;             // xyz = world blocks-per-texel per cascade, w = depth range (world blocks)
    vec4 uDebug;                    // x = water-shadow probe, y = camera-relative sea level, zw = camera abs XZ
    vec4 uCaustic;                  // x = strength (0 = off), y = pattern scale (cycles/block), z = scroll offset, w = unused
};

// GLSL 330: sampler arrays cannot be indexed per-fragment, so cascade access branches explicitly.
float du_shadowTap(int c, vec2 uv) {
    return c == 0 ? texture(Shadow0Sampler, uv).r
         : c == 1 ? texture(Shadow1Sampler, uv).r
         :          texture(Shadow2Sampler, uv).r;
}

in vec2 texCoord;
out vec4 fragColor;

const float PI = 3.14159265359;
const float GOLDEN_ANGLE = 2.39996323;     // Vogel-spiral increment (same kernel as SSAO)

// Depth remap: 2d-1. Empirically calibrated with the ruler probe (rings at real block
// distances): feeding raw d overshot distances 2x — the projection/viewport pair here wants
// the [-1,1] remap. (du_fog's z=1 far-ray works under both conventions; not a counterexample.)
vec3 viewPosFromDepth(vec2 uv, float depth) {
    vec4 ndc = vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 v = uInvProjBob * ndc;
    return v.xyz / v.w;            // linear view-space position
}

// Interleaved gradient noise -> per-pixel rotation angle (decorrelates the PCF kernel without a texture).
// SPATIAL ONLY (no frame term): identical every frame, so the dither never boils — the static spatial
// pattern is hidden by the multi-tap spiral + the per-pixel rotation, the same trade SSAO makes.
float ign(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

void main() {
    vec4 nSample = texture(NormalSampler, texCoord);
    float coverage = nSample.a;
    float d = texture(DepthSampler, texCoord).r;

    if (d >= 1.0) {
        fragColor = vec4(1.0);   // sky
        return;
    }

    // Covered pixels (water/ice/glass in front of the opaque depth) are OWNED at DRAW time by the
    // terrain shader (WATER_BODY/ICE_BODY): the true normal, the exact camera-relative world
    // position, and self-depth all exist there. Composite-side shadowing reconstructed the surface
    // from the quantized hyperbolic depth buffer — at grazing incidence a microscopic depth error
    // slid the point whole blocks ALONG the view ray (the shore gap / camera-height-dependent
    // terminator / guard-band machinery). That whole path is retired; this receiver shadows
    // OPAQUE land only. Probe checkbox: paint the draw-time ownership region.
    bool covered = texture(OpaqueDepthSampler, texCoord).r - d > 1.0e-6;
    if (covered) {
        fragColor = uDebug.x > 0.5 ? vec4(0.3, 0.6, 1.0, 1.0) : vec4(1.0);
        return;
    }
    // Terrain-only coverage gate: sky/entities/clouds carry no MRT normal -> identity.
    if (coverage < 0.9) {
        fragColor = vec4(1.0);
        return;
    }
    vec3 N = normalize(nSample.rgb * 2.0 - 1.0);   // world-space from the MRT
    vec3 L = normalize(uSun.xyz);
    float NdotL = dot(N, L);

    // Horizon fade only — NO N·L gate: vanilla shading barely darkens back-faces, so gating on
    // sun-facing left every away-facing surface at full vanilla brightness inside shaded areas
    // (the bright-ice patchwork). Back-faces self-shadow stably via their own map depth (the
    // normal offset pushes them anti-sun = solidly behind themselves — binary shadow, no acne).
    float gate = uSun.w;
    if (gate <= 0.0) {
        fragColor = vec4(1.0);
        return;
    }

    // Camera-relative world position (bob-inclusive) — the exact space the light matrix was built in.
    vec4 wr = uInvViewBob * vec4(viewPosFromDepth(texCoord, d), 1.0);
    vec3 worldRel = wr.xyz / wr.w;

    // Cascade selection FIRST (unbiased projection): take the tightest cascade whose light-space
    // UV sits inside a small margin — the margin keeps the PCF kernel + bias reprojection from
    // sampling across the cascade edge. Entities are in cascade 0 too (flushed after terrain), so
    // one selection covers everything; the old separate entity map + max() combine are gone.
    float graze = clamp(tan(acos(clamp(NdotL, 0.0, 1.0))), 0.0, 8.0);
    vec3 du_worldBase = worldRel;
    int cascade = 2;
    for (int c = 0; c < 2; c++) {
        vec4 plc = uCascadeVP[c] * vec4(worldRel, 1.0);
        vec2 puv = (plc.xy / plc.w) * 0.5 + 0.5;
        if (all(greaterThanEqual(puv, vec2(0.02))) && all(lessThanEqual(puv, vec2(0.98)))) {
            cascade = c;
            break;
        }
    }
    // Normal-offset bias (the ONLY range-independent bias), sized to the SELECTED cascade's texel
    // (uCascadeTexel[c], world blocks per texel) times the grazing slope — the near cascade's small
    // texel keeps contact shadows tight, the far cascade's big texel still clears acne. uBias.y =
    // base texels, uBias.z = extra texels per unit grazing slope; graze capped at 8 (see history).
    float du_texelW = uCascadeTexel[cascade];
    worldRel += N * du_texelW * (uBias.y + uBias.z * graze);
    vec4 lc = uCascadeVP[cascade] * vec4(worldRel, 1.0);
    vec3 ndc = lc.xyz / lc.w;
    vec2 suv = ndc.xy * 0.5 + 0.5;
    float fragDepth = ndc.z * 0.5 + 0.5;

    // Outside the last map (or behind the light) -> lit. A cascaded scheme still needs a rule for
    // "past the last cascade": clamp-margin selection above guarantees 0/1 are in-bounds; only the
    // widest can run out here.
    if (any(lessThan(suv, vec2(0.0))) || any(greaterThan(suv, vec2(1.0))) || fragDepth > 1.0) {
        fragColor = vec4(1.0);
        return;
    }

    // Depth-compare bias is fully baked into the world-space normal offset above; compare nearly raw.
    // uBias.x stays as a tiny optional normalized-depth nudge for stubborn acne — keep it ~0.
    // Slope-scaled LIGHT-SPACE depth bias: the world-space normal offset degenerates on faces
    // edge-on to the sun (push ⊥ light = zero depth separation — the waterline hatching on
    // vertical faces). Grows with graze; ~0.08 world blocks per graze unit, divided by the live
    // depth range (uCascadeTexel.w) so it survives coverage rescaling with render distance.
    float du_range = max(uCascadeTexel.w, 32.0);
    float refDepth = fragDepth - uBias.x - graze * (0.08 / du_range);

    // ---- PCF ---------------------------------------------------------------------------------------
    // Same resolution on all cascades, so one texel size serves the kernels.
    vec2 texel = 1.0 / vec2(textureSize(Shadow0Sampler, 0));
    int taps = int(max(1.0, uPcf.y));
    float radius = uPcf.x;                              // filter half-extent, in shadow-map texels
    // Per-pixel kernel rotation. uPcf.w is the golden-ratio temporal offset: 0 without the TAA
    // resolve (static spatial dither, never boils), rotating per frame with it (TAA converges the
    // rotation into a cleaner penumbra than any static pattern).
    float rot = fract(ign(gl_FragCoord.xy) + uPcf.w) * 2.0 * PI;

    // Optional distance-scaled penumbra (PCSS-lite): a cheap blocker search widens the filter where the
    // occluder sits far in front of the receiver (contact stays crisp, far casts soften). Off when
    // uPcf.z <= 0 -> constant-radius PCF, the single loop below at zero extra cost. The ortho map's depth
    // is LINEAR, so the receiver–blocker gap (light-clip units) scales the radius directly; penumbra is a
    // raw texels-per-unit-gap dial tuned by eye in the panel (not physically calibrated — ~100–300 reads
    // well at the default coverage/res), clamped so a deep gap can't blow the tap spread up unboundedly.
    if (uPcf.z > 0.0) {
        float blockerSum = 0.0;
        float blockerCount = 0.0;
        int bsTaps = max(4, taps / 2);
        float bsRadius = radius * 2.0;
        for (int i = 0; i < bsTaps; i++) {
            float fi = float(i) + 0.5;
            float r = sqrt(fi / float(bsTaps));
            float theta = fi * GOLDEN_ANGLE + rot;
            vec2 off = vec2(cos(theta), sin(theta)) * (r * bsRadius) * texel;
            float occ = du_shadowTap(cascade, suv + off);
            if (occ < refDepth) { blockerSum += occ; blockerCount += 1.0; }
        }
        // "Nothing in front -> fully lit" fast-out (entities live in the cascades now, so the
        // blocker search already saw them — no fall-through exception needed).
        if (blockerCount < 0.5) { fragColor = vec4(1.0); return; }
        if (blockerCount >= 0.5) {
            float avgBlocker = blockerSum / blockerCount;
            radius = min(radius + (refDepth - avgBlocker) * uPcf.z, 48.0);
        }
    }

    float shadowed = 0.0;
    for (int i = 0; i < taps; i++) {
        float fi = float(i) + 0.5;
        float r = sqrt(fi / float(taps));               // even disk-area coverage (matches SSAO)
        float theta = fi * GOLDEN_ANGLE + rot;          // golden-angle spiral + per-pixel rotation
        vec2 off = vec2(cos(theta), sin(theta)) * (r * radius) * texel;
        float occ = du_shadowTap(cascade, suv + off);
        shadowed += (refDepth <= occ) ? 0.0 : 1.0;      // 1 per occluded tap
    }
    float shadowFrac = shadowed / float(taps);          // 0 lit .. 1 fully shadowed (the soft penumbra)

    // Fade the shadow out near the WIDEST cascade's edge only (the shadow-distance boundary reads as
    // a soft ramp, not a ring). Inner cascades hand over to the next cascade before their edge — the
    // 0.02 selection margin guarantees it — so fading them would just dim valid shadow.
    float distFade = 1.0;
    if (cascade == 2) {
        float edge = min(min(suv.x, 1.0 - suv.x), min(suv.y, 1.0 - suv.y));
        distFade = smoothstep(0.0, 0.06, edge);
    }
    float shadow = shadowFrac * gate * uBias.w * distFade;

    // Start from the opaque shadow multiply (lit -> white, shadowed -> dark uTint).
    vec3 mult = mix(vec3(1.0), uTint.rgb, shadow);

    // ---- Stage D: colored shadows ------------------------------------------------------------------
    // Where the OPAQUE map says lit but a translucent occluder is between the fragment and the sun, tint the
    // sunlight by the occluder's stored color instead of darkening. Same Vogel spiral + same per-pixel `rot`
    // as the opaque PCF (so the colored edge's penumbra matches), but its own (cheaper) tap count/radius —
    // the soft edge comes from the coverage filter; the tint COLOR is a single center tap (it doesn't alias
    // like the coverage edge does). Only applied in the sun-lit fraction (1 - shadowFrac) so it never
    // double-tints under the opaque shadow. (Covered pixels — the surface being ITSELF in the
    // colored occluder map — never reach here; they returned identity above.)
    if (uColored.w > 0.5) {
        // The tint map is drawn at the WIDEST cascade's extent — project into IT explicitly (the
        // selected cascade's suv would land on the wrong texels whenever cascade != 2). Depth
        // semantics are shared across cascades, so refDepth carries over unchanged.
        vec4 du_clc = uCascadeVP[2] * vec4(worldRel, 1.0);
        vec2 csuv = (du_clc.xy / du_clc.w) * 0.5 + 0.5;
        int ctaps = int(max(1.0, uColored.y));
        float crad = uColored.z;
        float coloredFrac = 0.0;
        for (int i = 0; i < ctaps; i++) {
            float fi = float(i) + 0.5;
            float r = sqrt(fi / float(ctaps));
            float theta = fi * GOLDEN_ANGLE + rot;
            vec2 off = vec2(cos(theta), sin(theta)) * (r * crad) * texel;
            float cocc = texture(ColoredDepthSampler, csuv + off).r;
            coloredFrac += (refDepth <= cocc) ? 0.0 : 1.0;   // translucent occluder closer than the receiver
        }
        coloredFrac /= float(ctaps);
        vec4 ctint = texture(ColoredTintSampler, csuv);      // rgb = occluder tint, a = opacity
        // No (1 - shadowFrac) gate: the tint also recolors OPAQUE shadows under the translucent
        // occluder (a cactus shadow under red glass reads dark-red, not plain dark) — stylized
        // church-interior look over strict physics, per design choice 2026-07-16.
        float camt = coloredFrac * ctint.a * uColored.x * gate * distFade;
        mult *= mix(vec3(1.0), ctint.rgb, camt);

        // ---- Caustics -----------------------------------------------------------------------------
        // Sunlight transmitted through a translucent occluder onto a receiver BELOW sea level gets a
        // scrolling ripple-focus pattern: two counter-scrolling taps of the packed noise at ~2:1
        // scales, summed (mean ~1) and contrast-stretched — bright focus lines where both peak,
        // gentle dimming elsewhere. Weighted by the same colored-shadow fraction (camt), so it only
        // shows where water actually filters the sun, and fades with the map edge/horizon like the
        // tint. Sea-level gate keeps it off glass-shadowed dry floors.
        if (uCaustic.x > 0.0 && du_worldBase.y < uDebug.y && camt > 0.001) {
            vec2 cw = du_worldBase.xz + uDebug.zw;
            float cn = texture(CausticSampler, cw * uCaustic.y + vec2(-uCaustic.z, 0.0)).g
                     + texture(CausticSampler, cw * uCaustic.y * 0.47
                               + vec2(uCaustic.z * 0.6, uCaustic.z * 0.25)).r;
            float du_ca = clamp((cn - 1.0) * 2.6, -0.9, 1.6);
            mult *= 1.0 + du_ca * uCaustic.x * camt;
        }
    }


    fragColor = vec4(mult, 1.0);
}
