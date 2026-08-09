// assets/elysiumsapi/shaders/include/du_fog.glsl
// Atmospheric fog uniform block + analytic dual-axis (height + distance) fog math.
// MUST mirror DUFogData's std140 layout exactly.
// Included via:  #moj_import <elysiumsapi:du_fog.glsl>
// Consumers: du_fog.fsh (the fog pass), du_godray_mask.fsh (fog-coupled ray mask).

layout(std140) uniform DUFog {
    vec4 uFogA;     // x = density (per block, rain-boosted), y = heightFalloff, z = baseHeight, w = camY
    vec4 uFogB;     // x = near, y = far (depthFar), z = renderDist (blocks), w = enabled
    vec4 uFogCool;  // rgb = ambient fog colour (day/night dimmed), a = borderStart fraction
    vec4 uFogWarm;  // rgb = sunward fog colour, a = borderEnd fraction
    vec4 uFogSun;   // xyz = world sun dir, w = warmPower (forward-scatter sharpness)
    vec4 uFogMisc;  // x = skyFogAmount, y = godrayCoupling, z = cloudBase, w = cloudTop (0,0 = no clouds)
};

// View-space distance from a [0,1] depth value (MC 26.1: glClipControl ZERO_TO_ONE, cleared to 1 = far).
float duFogLinearizeDepth(float d) {
    float near = uFogB.x, far = uFogB.y;
    return near * far / (far - d * (far - near));
}

// Optical depth of exponential height fog along a ray, in closed form (no marching):
//   density(y) = density0 * exp(-falloff * max(y - baseHeight, 0))
// The max() keeps density constant below baseHeight instead of exploding in deep caves.
// Integrating along y(t) = camY + dirY * t over t in [0, dist] gives the classic
// (1 - exp(-falloff*dirY*dist)) / (falloff*dirY) form, degenerating to density0*dist for level rays.
float duFogOpticalDepth(float camY, float dirY, float dist) {
    float density = uFogA.x, falloff = uFogA.y, baseH = uFogA.z;
    // ponytail: below-base clamp is applied at the ray START only (d0), not piecewise along the
    // ray — a ray crossing baseHeight uses the unclamped integral; upgrade to a two-segment
    // integral if valley fog ever visibly overshoots.
    float d0 = density * exp(-falloff * max(camY - baseH, 0.0));
    float fd = falloff * dirY;
    float od = (abs(fd) > 1.0e-4) ? d0 * (1.0 - exp(-fd * dist)) / fd : d0 * dist;
    return clamp(od, 0.0, 80.0);
}

// 0..1 fog opacity for a world-space ray over `dist` blocks.
float duFogFactor(float camY, float dirY, float dist) {
    return 1.0 - exp(-duFogOpticalDepth(camY, dirY, dist));
}

// Border fog at the render-distance edge, from the camera-relative horizontal distance.
float duBorderFog(float horizDist) {
    float rd = uFogB.z;
    return smoothstep(uFogCool.a * rd, uFogWarm.a * rd, horizDist);
}

// Fog colour for a ray: ambient cool, blending toward the warm sun colour with a
// forward-scatter phase lobe (pow of the view-sun cosine).
vec3 duFogColor(vec3 dirWorld) {
    float w = pow(clamp(dot(dirWorld, uFogSun.xyz), 0.0, 1.0), uFogSun.w);
    return mix(uFogCool.rgb, uFogWarm.rgb, w);
}
