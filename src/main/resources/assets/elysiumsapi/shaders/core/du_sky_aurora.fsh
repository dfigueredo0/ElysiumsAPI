#version 330

// Dragon Universe — P2-10 aurora, volumetric rewrite. A true raymarch through a world-anchored,
// optionally TILTED slab high above the camera (concept per the classic raymarch+noise aurora,
// cf. the Godot spatial-shader reference): the curtain is a flowing multi-sine band whose centre
// line snakes through the slab, distorted by fbm flow noise, with fine sweeping striations ("rays")
// and a bright bottom edge fading upward. Fully procedural — every wave is generated in real time;
// the STEP COUNT (uAurora5.w) is the quality/cost dial. Camera XZ anchors the volume to the world,
// and per-step depth gives real parallax between near and far parts of the curtain.
//
// Colour: 3-stop height gradient (bottom -> mid -> top) with two editable stops; the third colour
// collapses onto the second CPU-side when the 3-colour option is off.
// All gating (night/weather/biome/strength) is CPU-side in uAurora1.w.

layout(std140) uniform DUSkyView {
    mat4 uInvViewProj;
    vec4 uSunDir;
    vec4 uMisc;        // x = time (ticks), y = aurora speed, z = band count, w = band spacing
    vec4 uSunDisc;
    vec4 uSunDisc2;
    vec4 uMoonDir;
    vec4 uMoonDisc;
    vec4 uMoonDisc2;
    vec4 uAurora1;     // rgb bottom colour, w = effective strength (all gates applied)
    vec4 uAurora2;     // rgb mid colour,    w = pattern scale
    vec4 uAurora3;     // rgb top colour,    w = curtain half-width (blocks)
    vec4 uAurora4;     // x = base altitude, y = thickness, z = bottom fade, w = tilt (deg)
    vec4 uAurora5;     // x = tilt-axis yaw (deg), y = stop1, z = stop2, w = steps
    vec4 uAurora6;     // x = wave amplitude, y = wavelength, z/w = wrapped camera XZ
    vec4 uAurora7;     // x = per-night seed (MC day number) — bands re-roll their waves nightly
};

in vec2 texCoord;
out vec4 fragColor;

const int MAX_STEPS = 64;

float hash(vec2 p) {
    return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453);
}

float vnoise(vec2 p) {
    vec2 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x),
               mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
}

float fbm(vec2 p) {
    return 0.55 * vnoise(p) + 0.28 * vnoise(p * 2.13 + 17.0) + 0.17 * vnoise(p * 4.41 + 47.0);
}

// Interleaved gradient noise — per-pixel march jitter, hides the step banding.
float ign(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

// Rodrigues rotation of v around unit axis by ang.
vec3 rotAxis(vec3 v, vec3 ax, float ang) {
    float c = cos(ang), s = sin(ang);
    return v * c + cross(ax, v) * s + ax * dot(ax, v) * (1.0 - c);
}

// 3-stop height gradient: 0..stop1 bottom->mid, stop1..stop2 mid->top, then top.
vec3 gradient(float t) {
    float s1 = max(uAurora5.y, 1.0e-3);
    float s2 = max(uAurora5.z, s1 + 1.0e-3);
    return t < s1 ? mix(uAurora1.rgb, uAurora2.rgb, clamp(t / s1, 0.0, 1.0))
                  : mix(uAurora2.rgb, uAurora3.rgb, clamp((t - s1) / (s2 - s1), 0.0, 1.0));
}

void main() {
    float strength = uAurora1.w;
    if (strength <= 0.0) {
        fragColor = vec4(0.0);
        return;
    }
    vec4 world = uInvViewProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
    vec3 d = normalize(world.xyz / world.w);

    // Tilt: rotate the RAY into the slab's local frame (inverse rotation), so the slab itself can
    // lean by tilt degrees around a horizontal axis at the chosen world yaw.
    float tilt = radians(uAurora4.w);
    vec3 dl = d;
    if (abs(tilt) > 1.0e-3) {
        float yaw = radians(uAurora5.x);
        dl = rotAxis(d, vec3(cos(yaw), 0.0, sin(yaw)), -tilt);
    }
    // General slab intersection: h0 is camera-relative and may be NEGATIVE (camera inside or
    // above the slab — players can fly past the slab base). Handles below/inside/above and
    // near-horizontal rays; the segment is capped so grazing rays don't march kilometres.
    float h0 = uAurora4.x;
    float th = max(uAurora4.y, 1.0);
    float h1 = h0 + th;
    const float MAX_DIST = 6000.0;
    float t0, t1;
    if (abs(dl.y) < 1.0e-4) {
        if (h0 > 0.0 || h1 < 0.0) {    // horizontal ray outside the slab
            fragColor = vec4(0.0);
            return;
        }
        t0 = 0.0;                      // horizontal ray inside the slab
        t1 = MAX_DIST;
    } else {
        float tA = h0 / dl.y;
        float tB = h1 / dl.y;
        t0 = max(min(tA, tB), 0.0);
        t1 = min(max(tA, tB), t0 + MAX_DIST);
        if (t1 <= t0) {                // slab entirely behind the ray
            fragColor = vec4(0.0);
            return;
        }
    }
    int steps = clamp(int(uAurora5.w), 4, MAX_STEPS);
    float dt = (t1 - t0) / float(steps);

    float T = uMisc.x * 0.002 * uMisc.y;       // ticks -> slow drift, speed-scaled
    float scale = max(uAurora2.w, 0.05);
    float width = max(uAurora3.w, 1.0);
    float jitter = ign(gl_FragCoord.xy);

    // Per-band, per-NIGHT random parameters (seeded by the MC day number): every band gets its own
    // wave frequency, phase, amplitude, position, width, brightness, and drift speeds — so no two
    // bands (and no two nights) share a shape. Hoisted out of the march so the per-step cost is
    // just the same two sins + gaussian per band as before.
    int bands = clamp(int(uMisc.z), 1, 5);
    float bPhMul[5]; float bPhOff[5]; float bAmp[5]; float bZ[5]; float bW[5];
    float bBr[5]; float bT1[5]; float bT2[5]; float bFreq2[5];
    for (int b = 0; b < 5; b++) {
        if (b >= bands) break;
        float fb = float(b);
        float s1 = hash(vec2(uAurora7.x + fb * 7.31, fb * 3.17 + 0.5));
        float s2 = hash(vec2(fb * 13.7 + 2.0, uAurora7.x * 1.618 + 5.0));
        bPhMul[b] = 0.8 + 0.5 * s1;                                   // wavelength variation
        bPhOff[b] = s1 * 6.2831853;                                   // phase
        bAmp[b] = uAurora6.x * (0.7 + 0.5 * s2) * (1.0 - 0.12 * fb);  // sway amplitude
        bZ[b] = (fb - float(bands - 1) * 0.5) * uMisc.w * (0.75 + 0.5 * s2);
        bW[b] = width * (0.7 + 0.6 * s1);
        bBr[b] = 0.7 + 0.3 * s2;
        bT1[b] = 0.4 + 0.3 * s1;                                      // drift speeds
        bT2[b] = 0.2 + 0.15 * s2;
        bFreq2[b] = 2.1 + s2;                                         // secondary sine frequency
    }

    float densSum = 0.0;
    vec3 colSum = vec3(0.0);
    for (int i = 0; i < MAX_STEPS; i++) {
        if (i >= steps) break;
        float t = t0 + (float(i) + jitter) * dt;
        vec3 p = dl * t;
        p.x += uAurora6.z;                     // world anchoring -> parallax while flying
        p.z += uAurora6.w;

        // Multiple sinuous bands (real aurora is never a single curtain), each with its own seeded
        // wave (tables above); distance is warped by shared fbm flow noise — the "streams".
        float flow = (fbm(p.xz * (0.004 * scale) + vec2(T * 0.15, -T * 0.10)) - 0.5) * width * 3.0;
        float basePh = p.x / max(uAurora6.y, 1.0) * 6.2831853;
        float curtain = 0.0;
        for (int b = 0; b < 5; b++) {
            if (b >= bands) break;
            float ph = basePh * bPhMul[b] + bPhOff[b];
            float centre = bAmp[b] * (0.6 * sin(ph + T * bT1[b]) + 0.4 * sin(ph * bFreq2[b] - T * bT2[b]));
            float dz = p.z - bZ[b] - centre + flow;
            curtain += exp(-(dz * dz) / (bW[b] * bW[b])) * bBr[b];
        }
        curtain = min(curtain, 1.2);

        // Fine vertical striations sweeping along the band, two frequencies.
        float stria = 0.5 + 0.5 * vnoise(vec2(p.x * 0.030 * scale - T * 2.0, p.z * 0.004));
        stria *= 0.7 + 0.3 * vnoise(vec2(p.x * 0.110 * scale + T * 3.7, 7.0));

        // Vertical profile: sharp bright bottom edge (bottom-fade fraction), decaying upward.
        float yn = (p.y - h0) / th;
        float vert = smoothstep(0.0, max(uAurora4.z, 1.0e-3), yn) * exp(-yn * 2.0);

        float dens = curtain * stria * vert;
        densSum += dens;
        colSum += gradient(yn) * dens;
    }
    if (densSum <= 1.0e-5) {
        fragColor = vec4(0.0);
        return;
    }
    vec3 col = colSum / densSum;                                  // density-weighted gradient colour
    float a = densSum / float(steps) * strength * 2.2
            * exp(-t0 * 0.0006);                                  // distant bands thin toward the horizon
    fragColor = vec4(col * a, 1.0);
}
