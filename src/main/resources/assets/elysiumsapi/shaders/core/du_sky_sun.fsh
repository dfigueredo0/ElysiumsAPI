#version 330

// Dragon Universe — P2-10 custom sun: a crisp round disc + soft halo, additively blended at the
// sky stage (replaces vanilla's square 16x16 sun sprite, which a mixin suppresses while this is
// active). Near-white core feeds the scene-HDR bloom (P2-1) cleanly. Angular-size based, so the
// disc is perspective-correct at any FOV.

layout(std140) uniform DUSkyView {
    mat4 uInvViewProj;  // inverse(projection * rotation-only modelview)
    vec4 uSunDir;       // xyz sun direction
    vec4 uMisc;         // x=time
    vec4 uSunDisc;      // rgb colour, w = angular radius (radians)
    vec4 uSunDisc2;     // x = edge softness (fraction of radius), y = halo strength
};

in vec2 texCoord;
out vec4 fragColor;

void main() {
    vec4 world = uInvViewProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
    vec3 d = normalize(world.xyz / world.w);
    vec3 s = normalize(uSunDir.xyz);
    float cosAng = dot(d, s);

    float radius = uSunDisc.w;
    float ang = acos(clamp(cosAng, -1.0, 1.0));
    float soft = max(radius * uSunDisc2.x, 1.0e-4);
    float disc = 1.0 - smoothstep(radius - soft, radius + soft, ang);

    // Soft forward halo around the disc; slight limb warm-up on the disc itself for a less flat look.
    float halo = uSunDisc2.y * pow(max(cosAng, 0.0), 64.0);
    vec3 col = uSunDisc.rgb * (disc + halo);

    fragColor = vec4(col, 1.0);
}
