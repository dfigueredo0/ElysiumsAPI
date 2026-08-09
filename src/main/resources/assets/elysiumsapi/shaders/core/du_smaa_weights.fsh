#version 330

// Dragon Universe — SMAA 1x (P2), pass 2/3: blending-weight calculation. Adapted from the mellow
// shaderpack's simplified SMAA (composite10.fsh + global/post/smaa.glsl, MIT — see NOTICE).
// For each edge pixel, search along the edge line for its ends (accelerated by the search LUT),
// then look up the precomputed coverage-area LUT to get the blend weights.
// Output: rg = top-edge weights, ba = left-edge weights.
//
// Sampler filtering matters: EdgesSampler and AreaSampler must be LINEAR (the searches decode
// bilinear-interpolated edge pairs — the 0.8281 test), SearchSampler must be NEAREST.

uniform sampler2D EdgesSampler;    // pass 1 output
uniform sampler2D AreaSampler;     // 160x560 precomputed area LUT (mellow lib/smaaArea.png)
uniform sampler2D SearchSampler;   // 64x16 search-acceleration LUT (mellow lib/smaaSearch.png)

in vec2 texCoord;
out vec4 fragColor;

const float SMAA_SEARCH_DISTANCE = 16.0;   // mellow default

float searchLength(vec2 e, float offset) {
    const vec2 SEARCH_TEX_SIZE = vec2(66.0, 33.0);
    vec2 scale = SEARCH_TEX_SIZE * vec2(0.5, -1.0) + vec2(-1.0, 1.0);
    vec2 bias = SEARCH_TEX_SIZE * vec2(offset, 1.0) + vec2(0.5, -0.5);
    scale /= vec2(64.0, 16.0);
    bias /= vec2(64.0, 16.0);
    return texture(SearchSampler, e * scale + bias).r;
}

float searchXLeft(vec2 uv, float end, vec2 invRes) {
    vec2 e = vec2(0.0, 1.0);
    while (uv.x > end && e.g > 0.8281 && e.r == 0.0) {
        e = texture(EdgesSampler, uv).rg;
        uv -= vec2(2.0, 0.0) * invRes;
    }
    float offset = -(255.0 / 127.0) * searchLength(e, 0.0) + 3.25;
    return uv.x + invRes.x * offset;
}

float searchXRight(vec2 uv, float end, vec2 invRes) {
    vec2 e = vec2(0.0, 1.0);
    while (uv.x < end && e.g > 0.8281 && e.r == 0.0) {
        e = texture(EdgesSampler, uv).rg;
        uv += vec2(2.0, 0.0) * invRes;
    }
    float offset = -(255.0 / 127.0) * searchLength(e, 0.5) + 3.25;
    return uv.x - invRes.x * offset;
}

float searchYUp(vec2 uv, float end, vec2 invRes) {
    vec2 e = vec2(1.0, 0.0);
    while (uv.y > end && e.r > 0.8281 && e.g == 0.0) {
        e = texture(EdgesSampler, uv).rg;
        uv -= vec2(0.0, 2.0) * invRes;
    }
    float offset = -(255.0 / 127.0) * searchLength(e.gr, 0.0) + 3.25;
    return uv.y + invRes.y * offset;
}

float searchYDown(vec2 uv, float end, vec2 invRes) {
    vec2 e = vec2(1.0, 0.0);
    while (uv.y < end && e.r > 0.8281 && e.g == 0.0) {
        e = texture(EdgesSampler, uv).rg;
        uv += vec2(0.0, 2.0) * invRes;
    }
    float offset = -(255.0 / 127.0) * searchLength(e.gr, 0.5) + 3.25;
    return uv.y - invRes.y * offset;
}

vec2 sampleArea(float d1, float d2, float e1, float e2) {
    vec2 coord = 16.0 * round(4.0 * vec2(e1, e2)) + vec2(d1, d2) + 0.5;
    return texture(AreaSampler, coord / vec2(160.0, 560.0)).rg;
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec2 pos = gl_FragCoord.xy;
    vec2 res = vec2(textureSize(EdgesSampler, 0));
    vec2 invRes = 1.0 / res;

    vec2 center = texelFetch(EdgesSampler, p, 0).rg;
    vec4 color = vec4(0.0);

    vec4 posOffset0 = texCoord.xyxy + invRes.xyxy * vec4(-0.25, -0.125, 1.25, -0.125);
    vec4 posOffset1 = texCoord.xyxy + invRes.xyxy * vec4(-0.125, -0.25, -0.125, 1.25);
    vec4 posOffset2 = vec4(posOffset0.xz, posOffset1.yw)
            + vec4(-1.0, 1.0, -1.0, 1.0) * SMAA_SEARCH_DISTANCE * invRes.xxyy;

    // Top edge: search left/right along it.
    if (center.g > 0.0) {
        vec3 coords;
        vec2 d;
        coords.x = searchXLeft(posOffset0.xy, posOffset2.x, invRes);
        coords.y = posOffset1.y;
        d.x = coords.x;

        float eL = texture(EdgesSampler, coords.xy).r;

        coords.z = searchXRight(posOffset0.zw, posOffset2.y, invRes);
        d.y = coords.z;

        d = abs(round(res.xx * d - pos.xx));
        d = sqrt(d);

        float eR = texture(EdgesSampler, coords.zy + vec2(1.0, 0.0) * invRes).r;

        color.rg = sampleArea(d.x, d.y, eL, eR);
    }
    // Left edge: search up/down along it.
    if (center.r > 0.0) {
        vec3 coords;
        vec2 d;
        coords.y = searchYUp(posOffset1.xy, posOffset2.z, invRes);
        coords.x = posOffset0.x;
        d.x = coords.y;

        float eL = texture(EdgesSampler, coords.xy).g;

        coords.z = searchYDown(posOffset1.zw, posOffset2.w, invRes);
        d.y = coords.z;

        d = abs(round(res.yy * d - pos.yy));
        d = sqrt(d);

        float eR = texture(EdgesSampler, coords.xz + vec2(0.0, 1.0) * invRes).g;

        color.ba = sampleArea(d.x, d.y, eL, eR);
    }

    fragColor = color;
}
