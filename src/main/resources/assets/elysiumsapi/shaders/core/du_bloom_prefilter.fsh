#version 330

// Dragon Universe — Task 2 bloom: bright-extract from the float HDR overlay. Now meaningful because
// the overlay holds additive VFX values that exceed 1.0. Soft-knee threshold (Unity-style) so the
// transition into bloom is smooth rather than a hard cutoff. Output stays HDR (RGBA16F target).

uniform sampler2D InSampler;       // HDR overlay (VFX)
uniform sampler2D SceneSampler;    // LDR main scene, pre-tonemap (scene-HDR bloom option (a))
uniform sampler2D EmissiveSampler; // MRT emissive bright-buffer (rgb; a = emitter depth at write time)
uniform sampler2D DepthSampler;    // final main depth (includes entities drawn after terrain)

// Matches DULookData: uTonemap = (exposure, operator, bloomIntensity, bloomThreshold);
// uScene = (sceneBloomStrength [0 = off], sceneBloomThreshold, emissiveBloomStrength [0 = off], pad).
layout(std140) uniform DULook {
    vec4 uTonemap;
    vec4 uScene;
};

in vec2 texCoord;
out vec4 fragColor;

void main() {
    vec3 c = texture(InSampler, texCoord).rgb;
    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));

    float threshold = uTonemap.w;
    const float knee = 0.5;

    // Soft knee: quadratic ramp across [threshold-knee, threshold+knee], then hard above.
    float soft = clamp(luma - threshold + knee, 0.0, 2.0 * knee);
    soft = soft * soft / (4.0 * knee + 1e-4);
    float contribution = max(soft, luma - threshold) / max(luma, 1e-4);
    vec3 outc = c * contribution;

    // Scene bloom (LDR-sourced): only near-white scene texels (sun disc, glowstone, emissive,
    // SSR sun glints) contribute — quadratic ramp from the threshold to pure white, scaled by
    // strength so they push past 1.0 and read as HDR through the blur + tonemap.
    if (uScene.x > 0.0) {
        vec3 s = texture(SceneSampler, texCoord).rgb;
        float sl = dot(s, vec3(0.2126, 0.7152, 0.0722));
        float sc = max(sl - uScene.y, 0.0) / max(1.0 - uScene.y, 1e-4);
        outc += s * sc * sc * uScene.x;
    }

    // MRT emissive bright-buffer: per-material terrain emissive (glowstone, lava, sea lanterns) —
    // already isolated at the source (blocklight-15 faces only), so no threshold: add directly,
    // scaled past 1.0 so it survives the blur + tonemap as real HDR. The buffer is TERRAIN-pass
    // data: entities drawn after cover the emitter in color+depth but not here — compare the
    // stored emitter depth (a) against the final scene depth so glow never shines through an
    // entity standing in front of it (epsilon sized for the RGBA16F half-float alpha).
    if (uScene.z > 0.0) {
        vec4 e = texture(EmissiveSampler, texCoord);
        // Tight epsilon: only the emitter's own fragment (identical stored depth) should pass. The
        // old 1e-3 was huge in raw nonlinear depth at distance — an ice/glass surface in front of a
        // far torch landed inside it, so the glow bled through translucents as a light smear.
        if (texture(DepthSampler, texCoord).r >= e.a - 1.0e-5) {
            outc += e.rgb * uScene.z;
        }
    }

    fragColor = vec4(outc, 1.0);
}
