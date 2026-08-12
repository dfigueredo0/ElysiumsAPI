#version 330

// P3-2 sky-view LUT (192x108): the distant sky ray-marched once per frame at low resolution,
// lat/long around the camera's up vector with the latitude warp pinning the horizon to the
// v=0.5 row (which is also what hides the low resolution). Azimuth u is relative to the sun's
// azimuth — the sky is symmetric about the sun plane, so the u=0/1 wrap seam lands where both
// sides are equal and a CLAMP sampler shows no seam. The sun disc is deliberately excluded
// (far too small for this resolution); the existing du_sky_sun pass composites it after.

#moj_import <elysiumsapi:du_atmosphere.glsl>

uniform sampler2D TransSampler;
uniform sampler2D MsSampler;

in vec2 texCoord;
out vec4 fragColor;

const int STEPS = 40;

void main() {
    float l = du_skyViewL(texCoord.y);                       // elevation angle
    float phi = (texCoord.x - 0.5) * 2.0 * DU_PI;            // azimuth relative to the sun's

    float r = uRadii.z;
    // Planet-local frame: camera on the +y axis, sun in the xz=0 plane toward +x.
    float se = clamp(uAtmoSun.y, -1.0, 1.0);
    vec3 sunDir = vec3(sqrt(max(0.0, 1.0 - se * se)), se, 0.0);
    vec3 dir = vec3(cos(l) * cos(phi), sin(l), cos(l) * sin(phi));

    float mu = dir.y;
    float tGround = du_raySphere(r, mu, uRadii.x);
    float tMax = tGround >= 0.0 ? tGround : du_raySphere(r, mu, uRadii.y);
    if (tMax <= 0.0) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    float c = dot(dir, sunDir);                              // constant along the ray
    float phaseR = du_phaseRayleigh(c);
    float phaseM = du_phaseMie(c, uMie.w);

    vec3 lum = vec3(0.0);
    vec3 trans = vec3(1.0);
    float dt = tMax / float(STEPS);
    for (int i = 0; i < STEPS; i++) {
        float t = (float(i) + 0.5) * dt;
        float rt = sqrt(r * r + t * t + 2.0 * r * t * mu);
        float h = rt - uRadii.x;
        float muSunT = (r * se + t * c) / rt;
        vec3 scatR;
        float scatM;
        vec3 ext;
        du_media(h, scatR, scatM, ext);
        // Single scattering with its phase functions, plus the multi-scatter LUT (isotropic by
        // construction — no phase) driving the total scattering coefficient.
        vec3 s = (scatR * phaseR + vec3(scatM * phaseM))
                        * du_sunTransmittance(TransSampler, rt, muSunT)
                + (scatR + vec3(scatM)) * texture(MsSampler, du_msUv(h, muSunT)).rgb;
        vec3 stepT = exp(-ext * dt);
        lum += trans * s * (vec3(1.0) - stepT) / max(ext, vec3(1.0e-6));
        trans *= stepT;
    }
    fragColor = vec4(lum, 1.0);
}
