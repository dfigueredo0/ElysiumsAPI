#version 330

// P3-2 aerial-perspective apply: per-pixel distance -> slice lerp in the AP atlas, composited
// onto the scene with blend (ONE, SRC_ALPHA): dst * meanT + inScatter * exposure. Runs on
// opaque geometry only (sky pixels already carry the sky-view LUT's full-path atmosphere);
// placed BEFORE the artistic fog pass — physical base, art direction on top.

#moj_import <elysiumsapi:du_atmosphere.glsl>

layout(std140) uniform DUView {    // prefix of the 3-mat4 DUView UBO (valid std140)
    mat4 uInvProj;
    mat4 uInvView;
};

uniform sampler2D DepthSampler;
uniform sampler2D ApSampler;

in vec2 texCoord;
out vec4 fragColor;

const float TILES = 32.0;

// Sample one 32px tile with a half-texel inset on the inner x so bilinear filtering never
// bleeds into the neighbouring depth slice.
vec4 apTile(float slice, vec2 uv) {
    float innerX = (uv.x * 31.0 + 0.5) / 32.0;
    return texture(ApSampler, vec2((slice + innerX) / TILES, uv.y));
}

void main() {
    float depth = texture(DepthSampler, texCoord).r;
    if (depth >= 1.0) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);   // sky: dst * 1 + 0 — untouched
        return;
    }
    // 26.1 projects ZERO_TO_ONE: ndc.z IS the sampled depth (the du_taa convention).
    vec4 vp = uInvProj * vec4(texCoord * 2.0 - 1.0, depth, 1.0);
    float distBlocks = length(vp.xyz / vp.w);
    float tKm = distBlocks * uAp.y;

    // Tile s holds the integral out to du_apDist((s+1)/32); below the first tile's distance,
    // fade in from "no atmosphere" (0 in-scatter, T = 1).
    float sliceF = du_apSlice01(tKm) * TILES - 1.0;
    vec4 ap;
    if (sliceF < 0.0) {
        ap = mix(vec4(0.0, 0.0, 0.0, 1.0), apTile(0.0, texCoord), sliceF + 1.0);
    } else {
        float s0 = min(floor(sliceF), TILES - 1.0);
        float s1 = min(s0 + 1.0, TILES - 1.0);
        ap = mix(apTile(s0, texCoord), apTile(s1, texCoord), sliceF - s0);
    }
    fragColor = vec4(ap.rgb * uAtmoSun.w, ap.a);
}
