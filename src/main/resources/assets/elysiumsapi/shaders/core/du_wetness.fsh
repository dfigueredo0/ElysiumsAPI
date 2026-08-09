#version 330

// Dragon Universe — P2-7 weather wetness: rain-driven wet-ground darkening + puddles.
// Screen-space deferred over the geometry-normals G-buffer, terrain only. Two effects in one pass
// via the blend  result = src.rgb + dst.rgb * src.a :
//   * darkening — wet surfaces absorb light (alpha < 1 multiplies the scene down), stronger in
//     puddles;
//   * puddle shine — flat upward faces reflect the sky analytically (fog/atmosphere colour via the
//     DUFog block, Fresnel-weighted, plus a sun glint that dies at night with uFogWarm). Real
//     marched SSR in puddles is deferred with P1-2b.
// Wetness is gated to sky-exposed surfaces by a single-tap sun-shadow-map test when the shadow
// pass ran this frame (ponytail: sun-angle proxy for "under open sky" — under-roof surfaces near
// the sun side can still wet; a dedicated top-down rain map is the upgrade if it reads badly).

#moj_import <elysiumsapi:du_fog.glsl>   // puddle sky colour + world sun dir

uniform sampler2D DepthSampler;
uniform sampler2D NormalSampler;   // geometry normals; a = coverage tag (terrain ~1.0)
uniform sampler2D ShadowSampler;   // sun's-eye depth map (placeholder bind when occlusion off)

layout(std140) uniform DUView {    // inverse camera matrices (DUViewData)
    mat4 uInvProj;
    mat4 uInvView;
};

layout(std140) uniform DUShadow {  // DUShadowData (std140 prefix; only the members below are read)
    mat4 uLightVP;
    mat4 uInvProjBob;
    mat4 uInvViewBob;
    vec4 uBias;
    vec4 uSun;
    vec4 uTint;                    // w = texelWorld
    vec4 uPcf;
    vec4 uColored;
    vec4 uWarp;                    // x = distortion bias
};

layout(std140) uniform DUWet {     // DUWetData
    vec4 uWetA;   // x = wetness, y = puddleCoverage, z = puddleScale, w = wetDarken
    vec4 uWetB;   // xyz = camera world pos (XZ wrapped), w = glossStrength
    vec4 uWetC;   // x = specPower, y = occlusionOn, z = enabled
};

in vec2 texCoord;
out vec4 fragColor;

float hash(vec2 p) {
    return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453);
}

float vnoise(vec2 p) {
    vec2 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x),
               mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
}

void main() {
    fragColor = vec4(0.0, 0.0, 0.0, 1.0);   // identity: add nothing, keep the scene
    float wet = uWetA.x;
    if (uWetC.z < 0.5 || wet <= 0.001) {
        return;
    }

    vec4 nS = texture(NormalSampler, texCoord);
    float d = texture(DepthSampler, texCoord).r;
    if (nS.a < 0.9 || d >= 1.0) {            // terrain only; sky/entities/clouds untouched
        return;
    }
    vec3 N = normalize(nS.rgb * 2.0 - 1.0);  // world-space
    float up = smoothstep(0.55, 0.9, N.y);   // rain lands on upward faces
    if (up <= 0.0) {
        return;
    }

    // Camera-relative world position + view ray (same reconstruction as the rim pass).
    vec4 v = uInvProj * vec4(texCoord * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
    vec3 viewPos = v.xyz / v.w;
    vec3 worldRel = (uInvView * vec4(viewPos, 1.0)).xyz;
    vec3 dirWorld = normalize(worldRel);

    // Sky-exposure gate via the sun shadow map (single tap, generous normal-offset bias — this is
    // a coarse indoor/outdoor mask, not a shadow). Uses the map's own bob-inclusive matrices so the
    // lookup lands in the exact space the map was drawn in.
    float outdoor = 1.0;
    if (uWetC.y > 0.5) {
        vec4 vb = uInvProjBob * vec4(texCoord * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
        vec3 wrb = (uInvViewBob * vec4(vb.xyz / vb.w, 1.0)).xyz + N * uTint.w * 2.0;
        vec4 lc = uLightVP * vec4(wrb, 1.0);
        vec3 lndc = lc.xyz / lc.w;
        if (uWarp.x > 0.0) {
            lndc.xy /= length(lndc.xy) * uWarp.x + (1.0 - uWarp.x);
        }
        vec2 suv = lndc.xy * 0.5 + 0.5;
        float fd = lndc.z * 0.5 + 0.5;
        if (all(greaterThanEqual(suv, vec2(0.0))) && all(lessThanEqual(suv, vec2(1.0))) && fd <= 1.0) {
            outdoor = (texture(ShadowSampler, suv).r + 0.004 >= fd) ? 1.0 : 0.0;
        }
    }

    float wetHere = wet * up * outdoor;
    if (wetHere <= 0.001) {
        return;
    }

    // Puddles: two-octave value noise on world XZ (camera pos wrapped CPU-side keeps floats
    // precise), thresholded by coverage, restricted to near-flat tops.
    vec2 wxz = uWetB.xz + worldRel.xz;
    float nz = 0.65 * vnoise(wxz * uWetA.z) + 0.35 * vnoise(wxz * uWetA.z * 3.1);
    float th = 1.0 - uWetA.y;
    float puddle = smoothstep(th, th + 0.12, nz) * smoothstep(0.93, 0.985, N.y);

    // Darkening: damp surfaces absorb; puddles read darker still.
    float darken = 1.0 - uWetA.w * wetHere * (0.6 + 0.4 * puddle);

    // Puddle shine: mirror the view ray about +Y, colour it with the atmosphere (cool sky, warm
    // sun lobe — both already day/night dimmed), weight by Fresnel, add a sun glint.
    vec3 refl = reflect(dirWorld, vec3(0.0, 1.0, 0.0));
    float fres = 0.02 + 0.98 * pow(1.0 - clamp(-dirWorld.y, 0.0, 1.0), 5.0);
    vec3 sky = duFogColor(refl);
    float spec = pow(clamp(dot(refl, uFogSun.xyz), 0.0, 1.0), uWetC.x);
    vec3 shine = (sky * fres + uFogWarm.rgb * spec) * uWetB.w * puddle * wetHere;

    fragColor = vec4(shine, darken);
}
