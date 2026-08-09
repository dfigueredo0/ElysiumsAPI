#version 330

// Dragon Universe — SMAA 1x (P2), pass 1/3: edge detection. Adapted from the mellow shaderpack's
// simplified SMAA (composite9.fsh, MIT — see NOTICE). Redmean colour-distance edge detect with
// local contrast adaptation: an edge only survives if it's at least half as strong as the
// strongest edge in its neighbourhood, which suppresses noise on busy texels.
// Output: rg = (left edge, top edge) booleans.

uniform sampler2D InSampler;   // final LDR scene

in vec2 texCoord;
out vec4 fragColor;

// ponytail: fixed threshold (mellow default 0.30); add a DUSmaa UBO if it ever needs a slider.
const float SMAA_THRESHOLD = 0.30;

// Perceptual colour distance (redmean approximation).
float redmean(vec3 a, vec3 b) {
    float r = step(0.5, mix(a.r, b.r, 0.5));
    vec3 d = a - b;
    return sqrt(dot(d * d, vec3(2.0 + r, 4.0, 3.0 - r)));
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);

    vec3 center = texelFetch(InSampler, p, 0).rgb;
    vec3 left = texelFetch(InSampler, p + ivec2(-1, 0), 0).rgb;
    vec3 up = texelFetch(InSampler, p + ivec2(0, -1), 0).rgb;

    vec2 d = vec2(redmean(center, left), redmean(center, up));
    vec2 edges = step(SMAA_THRESHOLD, d);

    if (all(lessThan(edges, vec2(0.01)))) {
        fragColor = vec4(0.0);
        return;
    }

    vec3 right = texelFetch(InSampler, p + ivec2(1, 0), 0).rgb;
    vec3 down = texelFetch(InSampler, p + ivec2(0, 1), 0).rgb;
    vec3 left2 = texelFetch(InSampler, p + ivec2(-2, 0), 0).rgb;
    vec3 up2 = texelFetch(InSampler, p + ivec2(0, -2), 0).rgb;

    vec2 maxD = max(d, vec2(redmean(center, right), redmean(center, down)));
    maxD = max(maxD, vec2(redmean(center, left2), redmean(center, up2)));

    // Local contrast adaptation: keep only edges at least half the local maximum.
    edges *= step(max(maxD.x, maxD.y), d * 2.0);

    fragColor = vec4(edges, 0.0, 0.0);
}
