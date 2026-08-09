#version 330

// Dragon Universe — SSAO composite (stop 2).
//
// Multiplies the (blurred) ambient-occlusion factor into the scene colour. Drawn under a MULTIPLY
// blend (result = src * dst), so this shader only outputs the AO factor as rgb and the blend does
// scene *= ao. Runs BEFORE the additive passes (bloom/tonemap/godray/rim) so light those passes add
// isn't darkened by the occlusion. Uncovered pixels (sky/entities/water) carry AO = 1 in the buffer,
// so multiplying leaves them untouched.

uniform sampler2D InSampler;      // blurred AO (grayscale; read .r)
uniform sampler2D DepthSampler;   // scene depth AFTER translucents (ice/water surfaces included)
uniform sampler2D OpaqueDepthSampler;   // pre-translucent depth snapshot (DUWater's copy)

in vec2 texCoord;
out vec4 fragColor;

void main() {
    float ao = texture(InSampler, texCoord).r;
    // Translucent-cover gate: where a translucent surface (ice, water) sits in front of the opaque
    // geometry, the AO buffer holds the SEABED's occlusion (translucents are excluded from the
    // normals MRT), which would multiply seabed-shaped dark patches onto the surface. Post-translucent
    // depth nearer than the opaque snapshot = covered -> force AO to 1 there.
    float sceneD = texture(DepthSampler, texCoord).r;
    float opaqueD = texture(OpaqueDepthSampler, texCoord).r;
    if (opaqueD - sceneD > 1.0e-6) {
        ao = 1.0;
    }
    fragColor = vec4(vec3(ao), 1.0);
}
