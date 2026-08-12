#version 330

// P3-2 aerial-perspective LUT, rebuilt every frame. Hillaire's froxel volume flattened into a
// 2D atlas for the GL 4.1 floor (no compute, no layered-FBO plumbing): 32 tiles of 32x32 laid
// out horizontally (1024x32), tile s = the in-scatter integral from the camera out to
// du_apDist((s+1)/32) along that screen direction. RGB = in-scattered radiance (sun units),
// A = mean transmittance (per-channel T collapsed to luminance — Hillaire's alpha compromise).
// The apply pass (du_atmo_aerial_apply) reconstructs per-pixel distance and lerps between tiles.

#moj_import <elysiumsapi:du_atmosphere.glsl>

layout(std140) uniform DUSkyView {
    mat4 uInvViewProj;  // inverse(projection * rotation-only modelview) — world ray dirs
    vec4 uSunDir;
    vec4 uMisc;
};

uniform sampler2D TransSampler;
uniform sampler2D MsSampler;

in vec2 texCoord;
out vec4 fragColor;

const float TILES = 32.0;
const int STEPS = 16;

void main() {
    float ax = texCoord.x * TILES;
    float slice = floor(ax);                       // 0..31
    vec2 screenUv = vec2(fract(ax), texCoord.y);   // froxel column's screen position

    vec4 clip = vec4(screenUv * 2.0 - 1.0, 1.0, 1.0);
    vec4 world = uInvViewProj * clip;
    vec3 dir = normalize(world.xyz / world.w);
    vec3 sun = normalize(uAtmoSun.xyz);

    float r = uRadii.z;
    float mu = dir.y;                              // planet-local up == world up at MC scale
    float se = clamp(sun.y, -1.0, 1.0);
    float c = dot(dir, sun);
    float phaseR = du_phaseRayleigh(c);
    float phaseM = du_phaseMie(c, uMie.w);

    float tEnd = du_apDist((slice + 1.0) / TILES);
    // The medium ends at the ground / atmosphere top even when the slice reaches further.
    float tGround = du_raySphere(r, mu, uRadii.x);
    float tTop = du_raySphere(r, mu, uRadii.y);
    if (tGround >= 0.0) {
        tEnd = min(tEnd, tGround);
    } else if (tTop >= 0.0) {
        tEnd = min(tEnd, tTop);
    }

    vec3 lum = vec3(0.0);
    vec3 trans = vec3(1.0);
    float dt = tEnd / float(STEPS);
    for (int i = 0; i < STEPS; i++) {
        float t = (float(i) + 0.5) * dt;
        float rt = sqrt(r * r + t * t + 2.0 * r * t * mu);
        float h = rt - uRadii.x;
        float muSunT = (r * se + t * c) / rt;
        vec3 scatR;
        float scatM;
        vec3 ext;
        du_media(h, scatR, scatM, ext);
        vec3 s = (scatR * phaseR + vec3(scatM * phaseM))
                        * du_sunTransmittance(TransSampler, rt, muSunT)
                + (scatR + vec3(scatM)) * texture(MsSampler, du_msUv(h, muSunT)).rgb;
        vec3 stepT = exp(-ext * dt);
        lum += trans * s * (vec3(1.0) - stepT) / max(ext, vec3(1.0e-6));
        trans *= stepT;
    }
    float meanT = dot(trans, vec3(0.2126, 0.7152, 0.0722));
    fragColor = vec4(lum, meanT);
}
