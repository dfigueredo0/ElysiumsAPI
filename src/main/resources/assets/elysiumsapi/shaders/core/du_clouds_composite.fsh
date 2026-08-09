#version 330

// Dragon Universe — cloud composite: denoise + upsample the half-res premultiplied march
// (cloudRaw) onto the main target. The pipeline blends (ONE, ONE_MINUS_SRC_ALPHA).
//
// 5x5 Gaussian weighted by alpha similarity (a cheap bilateral): smooths the stochastic
// per-step-jitter grain inside cloud bodies while cloud/sky and cloud/terrain silhouettes
// (where alpha steps) keep their edge. Half-res input, so 25 taps is cheap; 3x3 left a
// visible 2px mesh after the bilinear upsample.

uniform sampler2D InSampler;

in vec2 texCoord;
out vec4 fragColor;

const float GW[5] = float[5](1.0, 4.0, 6.0, 4.0, 1.0);   // binomial

void main() {
    vec2 ts = 1.0 / vec2(textureSize(InSampler, 0));
    vec4 c = texture(InSampler, texCoord);
    vec4 sum = vec4(0.0);
    float wsum = 0.0;
    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            float gw = GW[dx + 2] * GW[dy + 2];
            vec4 s = texture(InSampler, texCoord + vec2(float(dx), float(dy)) * ts);
            // Weight floor: pure edge-preservation refuses to smooth at silhouettes — exactly
            // where the march's hit-or-miss speckle lives. The floor despeckles edges at the
            // cost of ~1px softness there.
            float w = gw * (0.15 + 0.85 * exp(-abs(s.a - c.a) * 6.0));
            sum += s * w;
            wsum += w;
        }
    }
    fragColor = sum / max(wsum, 1.0e-4);
}
