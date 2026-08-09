#version 330

// Dragon Universe — Stage 1.5 underwater scene fog. When the camera eye is submerged, tint the whole
// scene toward an underwater colour by view-space distance (exponential), so submerged terrain fades
// into the water with depth. Screen-space; reads a copy of the composited scene + the depth buffer.
// This is the volume tint — distinct from the water *surface* material (the Sodium terrain inject),
// which shades only the boundary. Runs only while the eye is in water.

uniform sampler2D InSampler;     // a copy of the composited scene colour
uniform sampler2D DepthSampler;  // scene depth (NEAREST)
uniform sampler2D ShadowSampler; // sun's-eye depth map (light-shaft march; may be inert)

layout(std140) uniform DUView {
    mat4 uInvProj;   // clip -> view
    mat4 uInvView;
    mat4 uProj;
};

layout(std140) uniform DUWaterFog {
    vec4 uFog;       // rgb = underwater colour, a = fog enabled (0/1)
    vec4 uSigma;     // rgb = per-channel extinction (per block, density-scaled), a = unused
    vec4 uShaft;     // x = shaft strength (0 = off), y = march distance (blocks), zw = unused
};

layout(std140) uniform DUShadow {  // DUShadowData — MUST mirror du_shadow_apply's declaration
    mat4 uLightVP;
    mat4 uInvProjBob;
    mat4 uInvViewBob;
    vec4 uBias;
    vec4 uSun;       // xyz = world sun dir, w = horizon fade
    vec4 uTint;
    vec4 uPcf;
    vec4 uColored;
    vec4 uWarp;      // x = near-packing warp bias
    mat4 uEntityVP;
    vec4 uDebug;
    vec4 uCaustic;
};

in vec2 texCoord;
out vec4 fragColor;

float ign(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

// Lit fraction of the sun's-eye map at a camera-relative world point (single tap; the march's
// per-pixel dither + sample count do the filtering). Outside the map counts as lit.
float duShaftLit(vec3 worldRel) {
    vec4 lc = uLightVP * vec4(worldRel, 1.0);
    if (abs(lc.w) < 1.0e-6) {
        return 1.0;   // degenerate matrix (never uploaded): treat as lit, adds plain haze
    }
    vec3 ndc = lc.xyz / lc.w;
    if (uWarp.x > 0.0) {
        ndc.xy /= length(ndc.xy) * uWarp.x + (1.0 - uWarp.x);
    }
    vec2 suv = ndc.xy * 0.5 + 0.5;
    float fd = ndc.z * 0.5 + 0.5;
    if (any(lessThan(suv, vec2(0.0))) || any(greaterThan(suv, vec2(1.0))) || fd > 1.0) {
        return 1.0;
    }
    return (fd - 1.0e-4 <= texture(ShadowSampler, suv).r) ? 1.0 : 0.0;
}

void main() {
    vec3 scene = texture(InSampler, texCoord).rgb;
    float d = texture(DepthSampler, texCoord).r;

    float dist;
    vec3 viewDir;
    {
        vec4 ndc = vec4(texCoord * 2.0 - 1.0, max(d, 0.9999) * 2.0 - 1.0, 1.0);
        vec4 v = uInvProj * ndc;
        viewDir = normalize(v.xyz / v.w);
    }
    if (d >= 1.0) {
        dist = 1.0e6;   // far plane / sky gap: fully fogged (underwater there's no clear sky)
    } else {
        vec4 ndc = vec4(texCoord * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
        vec4 v = uInvProj * ndc;
        dist = length(v.xyz / v.w);   // view-space distance from the camera
    }

    // Per-channel Beer-Lambert: red dies in a couple of blocks, green ~10, blue ~40 — the
    // channel ratio is what reads as "underwater"; a scalar density fades everything toward
    // one teal at one rate. The sky case (dist = 1e6) still resolves: T -> 0 = pure fog colour.
    // Gated by uFog.a so the shaft-only configuration leaves the scene untinted.
    vec3 col = scene;
    if (uFog.a > 0.5) {
        vec3 T = exp(-uSigma.rgb * dist);
        col = scene * T + uFog.rgb * (1.0 - T);
    }

    // ---- Underwater light shafts -------------------------------------------------------------
    // Screen-space march of the sun's-eye shadow map along the view ray (reference mechanism):
    // each dithered sample is lit or shadowed; the lit fraction, phase-boosted toward the sun and
    // scaled by how much water the ray crosses, adds the fog colour on top. Rays wave with the
    // shadow map itself as the surface's draw-time shadows shift.
    if (uShaft.x > 0.0 && uSun.w > 0.0) {
        float dd = min(dist, uShaft.y);
        float dither = ign(gl_FragCoord.xy);
        vec3 worldDir = mat3(uInvViewBob) * viewDir;
        float lit = 0.0;
        for (int i = 0; i < 12; i++) {
            float t = (float(i) + dither) / 12.0 * dd;
            lit += duShaftLit((uInvViewBob * vec4(viewDir * t, 1.0)).xyz);
        }
        lit /= 12.0;
        float ph = pow(clamp(dot(worldDir, normalize(uSun.xyz)), 0.0, 1.0), 4.0) * 0.85 + 0.15;
        float path = 1.0 - exp(-dd * 0.06);
        col += uFog.rgb * (lit * ph * path * uShaft.x * uSun.w);
    }

    fragColor = vec4(col, 1.0);
}
