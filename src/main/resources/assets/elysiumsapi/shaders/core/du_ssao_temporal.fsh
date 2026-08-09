#version 330

// Dragon Universe — P2-2 Stage C: SSAO temporal filter. Reprojected EMA of the raw AO (before the
// bilateral blur): each pixel reprojects into last frame's accumulated AO via depth + the previous
// view-projection, clamps the history to the current 3x3 neighborhood (kills disocclusion ghosts),
// and blends. Converges the IGN sample noise — and, with the temporal IGN rotation + TAA jitter
// active, integrates a different sample set every frame into a far cleaner AO than one frame can
// produce. Same reprojection scheme as du_taa.fsh.

uniform sampler2D InSampler;       // this frame's raw AO (du_ssao output)
uniform sampler2D HistorySampler;  // accumulated AO from last frame
uniform sampler2D DepthSampler;    // main depth

layout(std140) uniform DUView {    // prefix of the 3-mat4 DUView UBO (valid std140)
    mat4 uInvProj;
    mat4 uInvView;
};

layout(std140) uniform DUTaa {
    mat4 uPrevViewProj;            // previous frame's projection * viewRotation (camera-relative)
    vec4 uCamDelta;                // xyz = current camera world pos - previous
    vec4 uTaaParams;               // TAA resolve params (unused here)
};

layout(std140) uniform DUSsao {
    vec4 uParams;                  // (radius, bias, intensity, power) — unused here
    vec4 uParams2;                 // z = temporal feedback (0 = pass through), w = IGN offset
    vec4 uParams3;
};

in vec2 texCoord;
out vec4 fragColor;

void main() {
    float current = texture(InSampler, texCoord).r;
    fragColor = vec4(vec3(current), 1.0);
    float feedback = uParams2.z;
    if (feedback <= 0.0) {
        return;                    // filter off or no valid history yet
    }

    float depth = texture(DepthSampler, texCoord).r;
    if (depth >= 1.0) {
        return;                    // sky: AO is 1 there anyway, nothing to accumulate
    }
    vec4 ndc = vec4(texCoord * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 vp = uInvProj * ndc;
    vec3 camRel = mat3(uInvView) * (vp.xyz / vp.w) + uCamDelta.xyz;
    vec4 clip = uPrevViewProj * vec4(camRel, 1.0);
    if (clip.w <= 0.0) {
        return;
    }
    vec2 prevUV = (clip.xy / clip.w) * 0.5 + 0.5;
    if (any(lessThan(prevUV, vec2(0.0))) || any(greaterThan(prevUV, vec2(1.0)))) {
        return;
    }

    float history = texture(HistorySampler, prevUV).r;

    // Neighborhood clamp (scalar AO: min/max box is exact) — disocclusions can't drag stale AO in.
    float lo = current;
    float hi = current;
    for (int x = -1; x <= 1; x++) {
        for (int y = -1; y <= 1; y++) {
            if (x == 0 && y == 0) continue;
            float a = texelFetch(InSampler, ivec2(gl_FragCoord.xy) + ivec2(x, y), 0).r;
            lo = min(lo, a);
            hi = max(hi, a);
        }
    }
    history = clamp(history, lo, hi);

    fragColor = vec4(vec3(mix(current, history, feedback)), 1.0);
}
