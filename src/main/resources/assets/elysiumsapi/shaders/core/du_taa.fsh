#version 330

// Dragon Universe — P2-2 Stage A: temporal resolve with camera-only reprojection. Reprojects each
// pixel into last frame's screen UV via depth + the previous view-projection, samples the history
// buffer there, clamps it to the current 3x3 neighborhood (clipAABB), and blends. Converges SSR
// boil / PCF & IGN noise across frames; sub-pixel jitter (TAA proper) is Stage B.
//
// The clipAABB and off-center-rejection logic is adapted from the mellow shaderpack
// (https://github.com/TheCMK/mellow, MIT License, Copyright (c) 2026 TheCMK) — see NOTICE.
// Ported to the hand-rolled look stack: no Iris uniforms, camera-relative matrix conventions.

uniform sampler2D InSampler;       // current frame (pre-resolve copy of the main target)
uniform sampler2D HistorySampler;  // last frame's resolved output
uniform sampler2D DepthSampler;    // main depth
uniform sampler2D WaterMaskSampler; // water SSR G-buffer (a > 0 = water surface); dummy when unused

layout(std140) uniform DUView {    // prefix of the 3-mat4 DUView UBO (valid std140)
    mat4 uInvProj;
    mat4 uInvView;
};

layout(std140) uniform DUTaa {
    mat4 uPrevViewProj;            // previous frame's projection * viewRotation (camera-relative)
    vec4 uCamDelta;                // xyz = current camera world pos - previous (w unused)
    vec4 uParams;                  // (blendFactor, offcenterRejection, historyValid, waterDamp)
};

in vec2 texCoord;
out vec4 fragColor;

// Clamp the history color into the current neighborhood's AABB, preserving direction (mellow, MIT).
vec3 clipAABB(vec3 prevColor, vec3 minColor, vec3 maxColor) {
    vec3 pClip = 0.5 * (maxColor + minColor);
    vec3 eClip = 0.5 * (maxColor - minColor) + 1e-5;
    vec3 vClip = prevColor - pClip;
    vec3 aUnit = abs(vClip / eClip);
    float denom = max(aUnit.x, max(aUnit.y, aUnit.z));
    return denom > 1.0 ? pClip + vClip / denom : prevColor;
}

void main() {
    vec3 current = texture(InSampler, texCoord).rgb;
    fragColor = vec4(current, 1.0);
    if (uParams.z < 0.5) {
        return;                    // no valid history yet (first frame / resize / just enabled)
    }

    // Reproject: depth -> view space -> camera-relative world -> previous frame's clip space.
    float depth = texture(DepthSampler, texCoord).r;
    vec4 ndc = vec4(texCoord * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 vp = uInvProj * ndc;
    vec3 viewPos = vp.xyz / vp.w;
    vec3 camRel = mat3(uInvView) * viewPos;
    // Sky (depth == 1): infinitely far, rotation-only — adding the camera delta would smear it.
    if (depth < 1.0) {
        camRel += uCamDelta.xyz;
    }
    vec4 clip = uPrevViewProj * vec4(camRel, 1.0);
    if (clip.w <= 0.0) {
        return;                    // was behind the previous camera
    }
    vec2 prevUV = (clip.xy / clip.w) * 0.5 + 0.5;
    if (any(lessThan(prevUV, vec2(0.0))) || any(greaterThan(prevUV, vec2(1.0)))) {
        return;                    // off-screen last frame: no history to blend
    }

    vec3 history = texture(HistorySampler, prevUV).rgb;

    // 3x3 neighborhood min/max of the current frame, then clip the history into it — the variance
    // clamp that kills ghosting from disocclusions and moving objects (we have no object velocity).
    vec3 minC = current;
    vec3 maxC = current;
    for (int x = -1; x <= 1; x++) {
        for (int y = -1; y <= 1; y++) {
            if (x == 0 && y == 0) continue;
            vec3 c = texelFetch(InSampler, ivec2(gl_FragCoord.xy) + ivec2(x, y), 0).rgb;
            minC = min(minC, c);
            maxC = max(maxC, c);
        }
    }
    // Volumetric clouds live at sky depth and are marched stochastically: their per-frame
    // variance fills the 3x3 box, so the tight clamp rejects exactly the history that would
    // converge them — the edges shimmer forever. Pad the box for sky pixels. Safe: sky
    // reprojection is rotation-only and exact, so loose clamping can't ghost geometry; it just
    // lets the cloud dither accumulate.
    if (depth >= 1.0) {
        vec3 pad = 0.75 * (maxC - minC) + 0.02;
        minC -= pad;
        maxC += pad;
    }
    vec3 clamped = clipAABB(history, minC, maxC);

    // Jessie's off-center rejection (mellow, MIT): the further the reprojected UV sits from the
    // history texel center, the more the bilinear fetch smears — damp the blend accordingly.
    vec2 res = vec2(textureSize(HistorySampler, 0));
    vec2 pixelOffset = 1.0 - abs(2.0 * fract(prevUV * res) - 1.0);
    float offcenter = sqrt(max(pixelOffset.x * pixelOffset.y, 0.0)) * uParams.y + (1.0 - uParams.y);

    float blend = uParams.x * offcenter;
    // Sky/cloud pixels converge on a longer history: exact rotation reprojection means the extra
    // feedback costs nothing in ghosting, and the stochastic cloud march needs ~2x the samples.
    if (depth >= 1.0) {
        blend = min(blend + 0.25, 0.95);
    }

    // Water is animated with no motion vectors: full history low-passes the wave animation into a
    // cloudy smear at a still camera. Damp the blend where the water G-buffer mask says water.
    // uParams.w is forced to 1.0 (no-op) when the mask buffer is stale or absent.
    if (texture(WaterMaskSampler, texCoord).a > 0.0) {
        blend *= uParams.w;
    }

    fragColor = vec4(mix(current, clamped, blend), 1.0);
}
