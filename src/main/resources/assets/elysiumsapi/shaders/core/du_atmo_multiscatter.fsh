#version 330

// P3-2 multi-scatter LUT (32x32): Psi_ms over (sun zenith cosine, altitude). Hillaire's closed
// form — orders >= 2 are isotropic and each returns a roughly constant fraction f_ms of the
// previous order's energy, so the infinite series collapses to L2 / (1 - f_ms). This is what
// replaces the 2008 lineage's 250 ms per-order LUT iteration and lets every parameter be a live
// slider. Rebuilt only when the atmosphere parameters change.

#moj_import <elysiumsapi:du_atmosphere.glsl>

uniform sampler2D TransSampler;

in vec2 texCoord;
out vec4 fragColor;

const int DIRS = 64;
const int STEPS = 20;
const float GROUND_ALBEDO = 0.3;

void main() {
    float muSun = texCoord.x * 2.0 - 1.0;
    float h = texCoord.y * (uRadii.y - uRadii.x);
    float r = clamp(uRadii.x + h, uRadii.x + 1.0e-3, uRadii.y - 1.0e-3);
    vec3 sunDir = vec3(sqrt(max(0.0, 1.0 - muSun * muSun)), muSun, 0.0);

    // Integrate second-order luminance L2 and the transfer factor f_ms over the sphere with a
    // Fibonacci direction set. Uniform phase 1/(4pi) folded with the solid angle 4pi/DIRS gives
    // the plain 1/DIRS average.
    vec3 l2 = vec3(0.0);
    vec3 fms = vec3(0.0);
    for (int i = 0; i < DIRS; i++) {
        float fi = (float(i) + 0.5) / float(DIRS);
        float cosT = 1.0 - 2.0 * fi;                       // uniform in cos(theta)
        float sinT = sqrt(max(0.0, 1.0 - cosT * cosT));
        float phi = float(i) * 2.399963229728653;          // golden angle
        vec3 dir = vec3(sinT * cos(phi), cosT, sinT * sin(phi));

        float mu = dir.y;
        float tGround = du_raySphere(r, mu, uRadii.x);
        float tMax = tGround >= 0.0 ? tGround : du_raySphere(r, mu, uRadii.y);
        float dt = tMax / float(STEPS);

        vec3 trans = vec3(1.0);
        for (int s = 0; s < STEPS; s++) {
            float t = (float(s) + 0.5) * dt;
            float rt = sqrt(r * r + t * t + 2.0 * r * t * mu);
            float muSunT = (r * muSun + t * dot(dir, sunDir)) / rt;   // sun cosine at the sample
            vec3 scatR;
            float scatM;
            vec3 ext;
            du_media(rt - uRadii.x, scatR, scatM, ext);
            vec3 scat = scatR + vec3(scatM);
            vec3 stepT = exp(-ext * dt);
            // Energy-conserving step integral of S over the segment (S constant per step).
            vec3 seg = (vec3(1.0) - stepT) / max(ext, vec3(1.0e-6));
            l2 += trans * scat * du_sunTransmittance(TransSampler, rt, muSunT) * seg / float(DIRS);
            fms += trans * scat * seg / float(DIRS);
            trans *= stepT;
        }
        // Diffuse ground bounce keeps twilight from going pitch black (albedo term from the paper).
        if (tGround >= 0.0) {
            float rg = uRadii.x;
            float muSunG = (r * muSun + tGround * dot(dir, sunDir)) / rg;
            l2 += trans * du_sunTransmittance(TransSampler, rg, muSunG)
                    * max(muSunG, 0.0) * (GROUND_ALBEDO / DU_PI) / float(DIRS);
        }
    }
    vec3 psi = l2 / max(vec3(1.0) - fms, vec3(1.0e-4));
    fragColor = vec4(psi, 1.0);
}
