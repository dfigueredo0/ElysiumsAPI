#version 330

// P3-2 transmittance LUT (256x64): optical depth from (r, mu) to the top of the atmosphere,
// Bruneton parameterization (rays that never hit ground). Rebuilt only when the atmosphere
// parameters change.

#moj_import <elysiumsapi:du_atmosphere.glsl>

in vec2 texCoord;
out vec4 fragColor;

const int STEPS = 40;

void main() {
    float r;
    float mu;
    du_transRMu(texCoord, r, mu);

    float tMax = du_raySphere(r, mu, uRadii.y);
    vec3 od = vec3(0.0);
    float dt = tMax / float(STEPS);
    for (int i = 0; i < STEPS; i++) {
        float t = (float(i) + 0.5) * dt;                       // midpoint sampling
        float rt = sqrt(r * r + t * t + 2.0 * r * t * mu);     // radius at distance t
        vec3 scatR;
        float scatM;
        vec3 ext;
        du_media(rt - uRadii.x, scatR, scatM, ext);
        od += ext * dt;
    }
    fragColor = vec4(exp(-od), 1.0);
}
