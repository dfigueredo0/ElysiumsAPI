#version 330

// Dragon Universe — raymarched volumetric clouds (half-res march into cloudRaw).
//
// Analytic flat-slab entry/exit (NOT a spherical shell — a finite-radius shell has a tangent
// singularity: dark seam + bright over-integrated flanks + clouds below the horizon), fBm of a
// 2D atlas faking 3D via coprime-offset Z slices, subtractive vertical shaping, front-to-back
// premultiplied compositing with early-out, IGN per-ray + per-step stratified jitter.
//
// No cloud-side temporal history ON PURPOSE: every half-res pixel marches fresh each frame and
// the single main TAA is the only accumulator (a bespoke cloud EMA never fully killed horizon
// mottle and stacking two accumulators smeared the sun/moon discs).
//
// Output is PREMULTIPLIED (rgb = scatter already weighted by transmittance, a = opacity); the
// composite pass blends with (ONE, ONE_MINUS_SRC_ALPHA).

uniform sampler2D DepthSampler;   // full-res scene depth, NEAREST clamp
uniform sampler2D NoiseSampler;   // du_noise_pack: R/G smooth fBm (warp/water), B perlin-worley (shape), REPEAT LINEAR
uniform sampler2D BlueSampler;    // 64x64 blue noise for the jitter phase (texelFetch)

layout(std140) uniform DUView {
    mat4 uInvProj;
    mat4 uInvView;
};

layout(std140) uniform DUCloud {  // MUST mirror DUCloudData's std140 layout
    vec4 uCloudA;   // camX, camY, camZ, time
    vec4 uCloudB;   // windOffX, windOffZ, near, far
    vec4 uCloudC;   // baseAlt, topAlt, coverage, density
    vec4 uCloudD;   // noiseScale, maxDist, maxSteps, enabled
    vec4 uCloudE;   // lightDir.xyz, phaseG
    vec4 uCloudF;   // sunColor.rgb, sunIntensity
    vec4 uCloudG;   // ambColor.rgb, ambientK
    vec4 uCloudH;   // powderK, multiK, windShear, ignOffset
    vec4 uCloudI;   // distFadeStart, dissolveReach, altPenaltyK, jitterAmplitude
    vec4 uCloudJ;   // detailLod, billowMix, edgeWidth, shapeWarp
};

in vec2 texCoord;
out vec4 fragColor;

// ---- 3D noise faked from the 2D atlas -----------------------------------------------------------
// Two lookups at adjacent Z slices, lerped by the slice fraction. Slice index × a coprime pair
// (17, 59) wrapped over 96 slices lands consecutive slices on decorrelated atlas regions.
// Texel-smoothed atlas lookup: snap to texel centers with a smoothstep-eased fraction so the
// hardware bilinear approximates C1 interpolation. Plain bilinear on the hugely magnified
// atlas (one texel can span ~20 blocks) is piecewise-linear, and its derivative kinks read as
// Mach-band contour "scanlines" across smooth decks. Texel grid from textureSize — a hardcoded
// size that mismatches the PNG snaps to a phantom grid and tiles a scale/tessellation artifact
// over the deck.
vec4 duNoiseTex(vec2 uv) {
    vec2 sz = vec2(textureSize(NoiseSampler, 0));
    vec2 t = uv * sz - 0.5;
    vec2 i = floor(t);
    vec2 f = t - i;
    f = f * f * (3.0 - 2.0 * f);
    return texture(NoiseSampler, (i + 0.5 + f) / sz);
}

float duNoise3D(vec3 p) {
    float zi = floor(p.z);
    float zf = p.z - zi;
    // Eased slice blend: adjacent slices are DECORRELATED patterns, and a linear cross-fade
    // spends half its span with both patterns superimposed at ~50% — which reads as two cloud
    // sheets sliding through each other ("slicing"). The smoothstep concentrates the morph into
    // a short transition and dwells near pure slices.
    zf = zf * zf * (3.0 - 2.0 * zf);
    vec2 off0 = fract(vec2(zi * 17.0, zi * 59.0) / 96.0);
    vec2 off1 = fract(vec2((zi + 1.0) * 17.0, (zi + 1.0) * 59.0) / 96.0);
    // .b = baked perlin-worley: value-fBm remapped by inverted worley F1 — real cellular
    // billow with hard zeros, replacing the old single-octave value noise + billow fake.
    return mix(duNoiseTex(p.xy + off0).b, duNoiseTex(p.xy + off1).b, zf);
}

// 3-octave fBm: freq ×3, amp ×0.5, normalized. Wind is a texture-space offset applied per
// octave, shrunk ×0.6 each pass so detail octaves drift slower than the base shape.
//
// BAND-LIMITED: each octave fades out where its wavelength drops under ~2× the march sample
// step (Nyquist) — without this, detail octaves finer than the step alias into per-pixel
// "static", worst on grazing rays and standing inside the layer. cellWorld is the base
// octave's lattice cell in blocks. The base octave keeps a 0.1 weight floor so a coarse far
// step never band-limits the whole field to nothing.
//
// The primitive is baked perlin-worley (pack .b), already cellular; uCloudJ.y billow
// (1 - |2n-1|) remains as OPTIONAL extra ridging on the base octave, default 0.
float duCloudFbm(vec3 p, vec3 wind, float cellWorld, float sampleDt) {
    float sd = max(sampleDt, uCloudJ.x);   // detail-LOD floor: raise to trade detail for calm
    float sum = 0.0;
    float amp = 1.0;
    float freq = 1.0;
    float norm = 0.0;
    float windK = 1.0;
    for (int i = 0; i < 3; i++) {
        float w = smoothstep(1.0, 2.0, (cellWorld / freq) / sd);
        if (i == 0) {
            w = max(w, 0.1);
        }
        if (w > 1.0e-3) {
            float n = duNoise3D(vec3(p.xy * freq + wind.xy * windK, p.z * freq + wind.z * windK));
            if (i == 0) {
                n = mix(n, 1.0 - abs(2.0 * n - 1.0), uCloudJ.y);   // billow base
            }
            sum += amp * w * n;
            norm += amp * w;
        }
        amp *= 0.5;
        freq *= 3.0;
        windK *= 0.6;
    }
    return sum / max(norm, 1.0e-4);
}

// Density at a world position. Vertical shape is a SUBTRACTIVE height penalty (^4) — subtracting
// before the threshold makes the deck's top/bottom iso-surfaces of the horizontal field (lumpy,
// field-dependent tops); multiplying by an envelope gives every column the same flat mesa top.
// (^8 is so flat the tops re-flatten; ^4 measured right for this slab.)
float duCloudDensityW(vec3 wp, float sampleDt, float edgeW) {
    float baseA = uCloudC.x;
    float span = max(uCloudC.y - baseA, 1.0);
    float hf = clamp((wp.y - baseA) / span, 0.0, 1.0);
    // World x,y -> atlas uv, world z -> slice axis (unswizzled: vertical structure comes from the
    // subtractive threshold, not the noise). Base uv scale is noiseScale × 0.1 so the base
    // lattice cell lands at ~45 blocks (raw noiseScale put octave 3 at 0.5-block cells —
    // subpixel static). ×32 slices per tile ≈ one slice per base cell along z. Horizontal wind
    // (x drifts the uv, z the slice), sheared taller with height.
    float s = uCloudD.x * 0.1;
    // 32 lattice cells per tile — MUST match the bake (tools/CloudNoiseBake.java bakePack:
    // B's perlin base + worley grid are 32 cells over 256px). Slices run 2x the cell frequency
    // so a slice morph spans half a feature, texture-scale rather than cloud-scale.
    float cellWorld = 1.0 / (32.0 * s);
    vec3 wind = vec3(uCloudB.x, 0.0, uCloudB.y * 64.0) * (s * (1.0 + uCloudH.z * hf));
    vec3 p = wp * s;
    // Domain warp: bend the sample domain by a low-frequency vector field so shapes billow and
    // curl instead of reading as straight texture drift. Static in world space (clouds morph as
    // the wind carries them through it).
    vec2 dw = duNoiseTex(p.xy * 0.4 + 0.37).rg - 0.5;   // smooth fBm pair, one tap
    p.xy += dw * uCloudJ.w;
    float n = duCloudFbm(vec3(p.xy, p.z * 64.0), wind, cellWorld, sampleDt);
    float vd = clamp(abs(hf - 0.5) * 2.0, 0.0, 0.999);
    float altPenalty = vd * vd;
    altPenalty *= altPenalty;                                        // ^4
    // Coverage remap straddles the perlin-worley field's stats (mean ~0.21, sd ~0.2 pre-fBm):
    // high end ≈ mean+2sd (empty sky), low end ≈ 0 (overcast).
    float thresh = mix(0.55, 0.02, uCloudC.z);
    // edgeW: the density remap's soft band — lower = crisper, more separated puffs.
    return smoothstep(0.0, max(edgeW, 0.005), n - altPenalty * uCloudI.z - thresh) * uCloudC.w;
}

// The SHAPE field: extinction/silhouettes use the user's (possibly knife-edge) remap.
float duCloudDensity(vec3 wp, float sampleDt) {
    return duCloudDensityW(wp, sampleDt, uCloudJ.z);
}

// The LIGHT field: same clouds through a floor-widened remap. Lighting evaluated on a
// near-binary field from jitter-shifted positions is a per-pixel radiance lottery (salt);
// evaluated at deterministic per-step positions it quantizes into onion-shell bands at every
// step boundary. A smooth light field is the fix for BOTH: the jittered origin only shifts a
// gently varying function. Shapes stay crisp — only the lighting reads soft.
float duCloudDensityLight(vec3 wp, float sampleDt) {
    return duCloudDensityW(wp, sampleDt, max(uCloudJ.z, 0.15));
}

// Beer-Lambert transmittance toward the light: 3 density taps along lightDir.
float duLightTransmittance(vec3 wp) {
    float span = max(uCloudC.y - uCloudC.x, 1.0);
    float ls = span * 0.25;
    float od = 0.0;
    for (int i = 1; i <= 3; i++) {
        od += duCloudDensityLight(wp + uCloudE.xyz * (ls * float(i)), ls) * ls;
    }
    return exp(-od);
}

void main() {
    if (uCloudD.w < 0.5) {
        fragColor = vec4(0.0);
        return;
    }

    // View ray (far-plane unproject; MC 26.1 ZERO_TO_ONE clip).
    vec4 v4 = uInvProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
    vec3 dirView = normalize(v4.xyz / v4.w);
    vec3 dir = normalize(mat3(uInvView) * dirView);
    vec3 cam = uCloudA.xyz;

    float baseA = uCloudC.x;
    float topA = uCloudC.y;
    float span = max(topA - baseA, 1.0);

    // Analytic slab entry/exit. Sign-preserving epsilon keeps level rays finite.
    float dy = abs(dir.y) < 1.0e-5 ? (dir.y < 0.0 ? -1.0e-5 : 1.0e-5) : dir.y;
    float tA = (baseA - cam.y) / dy;
    float tB = (topA - cam.y) / dy;
    float t0 = max(min(tA, tB), 0.0);
    float t1 = max(tA, tB);

    // 32-blocks/step budget cap: uncapped far spans give ~190-block steps whose shells alias
    // into concentric rings and whose single hits saturate alpha into a milky veil.
    float maxSteps = uCloudD.z;
    float tFar = min(uCloudD.y, t0 + 32.0 * maxSteps);
    t1 = min(t1, tFar);
    if (t1 <= t0) {
        fragColor = vec4(0.0);
        return;
    }
    // Adaptive step count (~24-block target, min 8): near-vertical rays through the thin slab
    // get short fine steps instead of burning the full cap on a 26-block span, and step length
    // stays comparable across view angles (a huge dt gap between horizontal and downward rays
    // is what renders the same cloud in two different styles).
    float steps = clamp(ceil((t1 - t0) / 24.0), 8.0, maxSteps);
    float dt = (t1 - t0) / steps;

    // Scene depth cull (full-res depth sampled at this half-res pixel's uv).
    float d = texture(DepthSampler, texCoord).r;
    float sceneDist = 1.0e9;
    if (d < 1.0) {
        float near = uCloudB.z;
        float far = uCloudB.w;
        sceneDist = (near * far / (far - d * (far - near))) / max(abs(dirView.z), 1.0e-4);
    }
    // Softened cull window, wider toward the zenith, so a cloud just behind a ridge fades
    // instead of popping.
    float cullSoft = 24.0 + 40.0 * clamp(dir.y, 0.0, 1.0);

    // ALL elevation/horizon fades gate on the same camera-region key. One ungated fade re-opens
    // the artifact the others closed: an ungated grazing extinction once zeroed step opacity in a
    // ±7° eye-level band and split the deck in half when standing inside the layer.
    float camBelow = clamp((baseA - cam.y) / span, 0.0, 1.0);
    float grazeExt = mix(1.0, smoothstep(0.0, 0.12, abs(dir.y)), camBelow);
    float dissolveDist = mix(uCloudI.y * mix(1.0, 0.12, camBelow), uCloudI.y,
                             smoothstep(0.0, 0.8, abs(dir.y)));

    // Per-ray jitter phase, advanced by the golden ratio per frame while TAA runs (uCloudH.w = 0
    // with TAA off: static grain, no crawl). BLUE NOISE, not IGN and not a hash: IGN's phase
    // varies slowly down a screen column and striped the stratified jitter; a white-noise hash
    // decorrelates but its low-frequency energy clumps into visible grain. Blue noise keeps the
    // error high-frequency where the composite bilateral + TAA average it away.
    float ign = fract(texelFetch(BlueSampler, ivec2(gl_FragCoord.xy) % 64, 0).r + uCloudH.w);

    // Phase: HG lobe on view·light + phase-independent multi-scatter fill.
    float g = uCloudE.w;
    float mu = dot(dir, uCloudE.xyz);
    float phase = (1.0 - g * g) / pow(1.0 + g * g - 2.0 * g * mu, 1.5) * 0.0795775;  // 1/(4π)

    vec3 acc = vec3(0.0);
    float T = 1.0;
    float horizXZ = length(dir.xz);
    float prevT = t0;
    bool hit = false;
    for (int i = 0; i < 96; i++) {
        if (float(i) >= steps) break;
        // RIGID comb: one shared blue-noise offset shifts the whole sample train together, so a
        // ray's accumulated alpha is a smooth function of a single scalar — pixel-to-pixel error
        // stays smooth and bounded. Per-step stratified jitter (tried) decorrelates every sample
        // and turns each field boundary into an independent per-pixel coin flip = white salt all
        // over the deck. The historical scanline-band argument for stratification was actually
        // the IGN column artifact, which the blue-noise phase already fixed.
        // Amplitude pulls the comb offset toward stratum center: calmer residual grain, at the
        // cost of step banding creeping back if pushed near 0.
        float t = t0 + dt * (float(i) + mix(0.5, ign, uCloudI.w));
        if (t > sceneDist + cullSoft) break;
        if (t * horizXZ > dissolveDist) break;        // horizontal march break bounds grazing paths
        vec3 wp = cam + dir * t;
        float dens = duCloudDensity(wp, dt);
        if (dens <= 1.0e-4) {
            prevT = t;
            continue;
        }
        // Entry bisection: relocate the ray's FIRST hit toward the true cloud edge. Without it
        // the silhouette alpha flips per pixel with the jitter (a whole step's opacity hinges on
        // one coin-flip sample) — salt speckle along every cloud edge.
        if (!hit) {
            hit = true;
            float lo = prevT;
            float hi = t;
            for (int b = 0; b < 2; b++) {
                float mid = 0.5 * (lo + hi);
                if (duCloudDensity(cam + dir * mid, dt) > 1.0e-4) hi = mid; else lo = mid;
            }
            t = hi;
            wp = cam + dir * t;
            dens = duCloudDensity(wp, dt);
            if (dens <= 1.0e-4) {
                prevT = t;
                continue;
            }
        }
        prevT = t;
        // Distance fade: far steps get huge and the jitter decorrelates into visible noise —
        // dissolve density into the fog before the noise floor shows.
        dens *= 1.0 - smoothstep(uCloudI.x * tFar, tFar, t);
        dens *= 1.0 - smoothstep(sceneDist - cullSoft, sceneDist, t);   // soft scene cull
        if (dens <= 1.0e-4) continue;

        float stepT = exp(-dens * grazeExt * dt);
        // Shade at the jittered position (deterministic per-step shading quantizes into onion-
        // shell bands at every step boundary) — but all lighting terms read the SOFT light
        // field, so the jittered origin only shifts a gently varying function instead of
        // rolling a near-binary lottery (the old salt).
        float hf = clamp((wp.y - baseA) / span, 0.0, 1.0);
        float grad = mix(0.5, 1.0, hf);
        float Tl = duLightTransmittance(wp);
        float densL = duCloudDensityLight(wp, dt);
        float powder = mix(1.0, 1.0 - exp(-densL * 8.0), uCloudH.x);
        vec3 S = uCloudG.rgb * (uCloudG.w * mix(0.7, 1.0, grad))
               + uCloudF.rgb * (uCloudF.w * Tl * grad * powder * (phase * 6.0 + uCloudH.y));
        // Radiance clamp: the forward phase lobe peaks high enough that one lucky backlit
        // sample clips to pure white — the against-the-light salt noise. The lobe survives as
        // an area effect; only single-sample blowouts are cut.
        S = min(S, vec3(2.0));
        acc += T * S * (1.0 - stepT);                 // energy-conserving front-to-back
        T *= stepT;
        if (T < 0.1) {                                // early-out: rest of the ray is invisible
            T = 0.0;
            break;
        }
    }
    vec3 whiteCol = uCloudG.rgb * uCloudG.w + uCloudF.rgb * uCloudF.w * 0.5;

    // Budget-truncation fill: a grazing ray never exits the slab within the 32·steps march
    // budget, and the distance fade dissolves its density to zero — leaving a see-through band
    // (a bright eye-level stripe from inside the layer, a flat sky-colored horizon band from
    // above) while neighbouring rays exit the slab and read opaque. Extinguish the remaining
    // transmittance analytically over the untraced in-slab path with the deck's mean density
    // (density × coverage, scaled for gaps + the vertical profile). The fill color leans on the
    // ray's OWN accumulated cloud color so the filled region matches the marched deck instead
    // of seaming against it as a different tint. Off-grazing rays have no untraced path (no-op).
    // The fill starts at the distance-fade midpoint (not the budget end) so the fade-thinned
    // marched tail doesn't leave a dimmer seam just ahead of the filled region, and its color
    // is the DEEP-CLOUD limit — ambient only (direct sun is transmittance-killed inside a thick
    // deck; a sun term here tints the band orange at low sun against the grey marched deck) —
    // leaning on the ray's own accumulated color when there is one.
    float exitT = min(max(tA, tB), dissolveDist / max(horizXZ, 1.0e-4));
    float fillStart = mix(uCloudI.x, 1.0, 0.5) * tFar;
    if (exitT > fillStart && T > 0.01) {
        float remaining = clamp(exitT - fillStart, 0.0, 8192.0);
        float meanDens = uCloudC.w * uCloudC.z * 0.25;
        float Tn = T * exp(-meanDens * remaining);
        float aSoFar = 1.0 - T;
        vec3 deepCol = uCloudG.rgb * (uCloudG.w * 0.85);
        vec3 fillCol = aSoFar > 0.05 ? mix(deepCol, acc / aSoFar, 0.7) : deepCol;
        acc += (T - Tn) * fillCol;
        T = Tn;
    }
    float alpha = 1.0 - T;

    // In-cloud whiteout: standing inside the slab in dense cloud, the edge-on band is replaced
    // by a lit white fog (the fly-through-cloud look).
    if (cam.y > baseA && cam.y < topA) {
        float eyeDens = duCloudDensity(cam, 2.0) / max(uCloudC.w, 1.0e-4);
        float white = smoothstep(0.15, 0.6, eyeDens);
        acc = mix(acc, whiteCol, white);
        alpha = mix(alpha, 1.0, white);
    }

    // Sub-LSB dither on rgb AND alpha: cloudRaw is RGBA8 — undithered alpha posterizes the soft
    // edge ramps into visible contour rings.
    float dith = (ign - 0.5) / 255.0;
    fragColor = vec4(max(acc + dith, 0.0), clamp(alpha + dith, 0.0, 1.0));
}
