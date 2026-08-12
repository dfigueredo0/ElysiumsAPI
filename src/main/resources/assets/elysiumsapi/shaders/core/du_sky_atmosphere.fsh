#version 330

// ElysiumAPI P3-2 atmosphere sky layer (alpha-blended): samples the per-frame sky-view LUT
// (physically based Rayleigh + Mie + ozone with infinite multiple scattering — see
// du_atmo_skyview.fsh) instead of the old two-stop gradient + pow(sd, 64) fake glow. The layer's
// rgb color is intentionally IGNORED now — the sky's color comes from the atmosphere itself;
// only the layer's opacity survives as the compositing control. Sun disc lives in du_sky_sun.

#moj_import <elysiumsapi:du_atmosphere.glsl>

layout(std140) uniform DUSkyView {
    mat4 uInvViewProj;  // inverse(projection * rotation-only modelview)
    vec4 uSunDir;       // xyz sun direction
    vec4 uMisc;         // x=time
};

layout(std140) uniform DUSkyLayer {
    vec4 uColor;
    vec4 uParams;   // x=opacity
};

uniform sampler2D SkyViewSampler;

in vec2 texCoord;
out vec4 fragColor;

vec3 rayDir() {
    vec4 clip = vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
    vec4 world = uInvViewProj * clip;
    return normalize(world.xyz / world.w);
}

void main() {
    vec3 d = rayDir();
    vec3 sun = normalize(uSunDir.xyz);

    // Ray direction -> sky-view LUT uv: elevation via the latitude warp, azimuth relative to the
    // sun's azimuth (the LUT's frame). Degenerate sun-at-zenith azimuth is fine: the LUT is then
    // azimuth-uniform.
    float l = asin(clamp(d.y, -1.0, 1.0));
    float phi = atan(d.z, d.x) - atan(sun.z, sun.x);
    vec2 uv = vec2(fract(phi / (2.0 * DU_PI) + 0.5), du_skyViewV(l));

    vec3 col = texture(SkyViewSampler, uv).rgb * uAtmoSun.w;
    // Full-sphere coverage (terrain overdraws via depth; below-horizon rays march to the ground
    // point and carry its aerial perspective, which reads correctly in the void).
    fragColor = vec4(col, uParams.x);
}
