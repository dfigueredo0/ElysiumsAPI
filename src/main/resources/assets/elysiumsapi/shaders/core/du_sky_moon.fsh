#version 330

// Dragon Universe — P2-10 custom moon: crisp round disc with a PROCEDURAL phase crescent (a
// same-size shadow circle offset along the orbit tangent — full clearance at full moon, centred at
// new moon), additive at the sky stage. Vanilla's phase-sprite quad is suppressed by
// SkyRendererSunMixin while this is active. Moon direction/phase come from the same environment
// attributes vanilla reads, so position and phase always agree with the world.

layout(std140) uniform DUSkyView {
    mat4 uInvViewProj;
    vec4 uSunDir;
    vec4 uMisc;         // x=time
    vec4 uSunDisc;
    vec4 uSunDisc2;
    vec4 uMoonDir;      // xyz moon direction
    vec4 uMoonDisc;     // rgb colour, w = angular radius (radians)
    vec4 uMoonDisc2;    // x = edge softness (fraction), y = halo, z = phase shadow offset (radians)
};

in vec2 texCoord;
out vec4 fragColor;

void main() {
    vec4 world = uInvViewProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
    vec3 d = normalize(world.xyz / world.w);
    vec3 m = normalize(uMoonDir.xyz);
    float cosAng = dot(d, m);

    float radius = uMoonDisc.w;
    float soft = max(radius * uMoonDisc2.x, 1.0e-4);
    float ang = acos(clamp(cosAng, -1.0, 1.0));
    float disc = 1.0 - smoothstep(radius - soft, radius + soft, ang);

    // Phase: shadow circle offset along the orbit tangent (orbit axis is world Z — the sun/moon
    // both travel in the XY plane). Offset 0 = new moon (fully covered); ±2.2r = full clearance.
    vec3 tangent = normalize(cross(vec3(0.0, 0.0, 1.0), m));
    vec3 sdir = normalize(m + tangent * uMoonDisc2.z);
    float angS = acos(clamp(dot(d, sdir), -1.0, 1.0));
    float shadow = 1.0 - smoothstep(radius - soft, radius + soft, angS);
    float lit = disc * (1.0 - shadow);

    float halo = uMoonDisc2.y * pow(max(cosAng, 0.0), 128.0);
    fragColor = vec4(uMoonDisc.rgb * (lit + halo), 1.0);
}
