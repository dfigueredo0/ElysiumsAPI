#version 330

// Dragon Universe — SMAA 1x (P2), pass 3/3: neighbourhood blend. Adapted from the mellow
// shaderpack's simplified SMAA (composite11.fsh, MIT — see NOTICE). Each pixel gathers the blend
// weights that its four neighbouring edges assigned to it, picks the dominant axis, and blends
// the scene along it. Non-edge pixels pass through untouched (mellow's to_linear is dropped —
// our chain has no gamma step here).

uniform sampler2D InSampler;        // scene copy (a pass can't read & write the same attachment)
uniform sampler2D WeightsSampler;   // pass 2 output

in vec2 texCoord;
out vec4 fragColor;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec2 invRes = 1.0 / vec2(textureSize(InSampler, 0));

    float l = texelFetch(WeightsSampler, p, 0).b;
    float r = texelFetch(WeightsSampler, p + ivec2(1, 0), 0).a;
    float u = texelFetch(WeightsSampler, p, 0).r;
    float d = texelFetch(WeightsSampler, p + ivec2(0, 1), 0).g;

    if (l + u + r + d > 0.01) {
        bool horizontal = max(l, r) > max(d, u);
        vec4 offsets = horizontal ? vec4(-l, 0.0, r, 0.0) : vec4(0.0, -u, 0.0, d);
        vec2 blend = horizontal ? vec2(l, r) : vec2(u, d);
        blend /= dot(blend, vec2(1.0));

        vec3 c = textureLod(InSampler, texCoord + offsets.xy * invRes, 0.0).rgb * blend.x
               + textureLod(InSampler, texCoord + offsets.zw * invRes, 0.0).rgb * blend.y;
        fragColor = vec4(c, 1.0);
    } else {
        fragColor = textureLod(InSampler, texCoord, 0.0);
    }
}
