#version 330

// Dragon Universe — god rays, step 1: occlusion mask. The sky (far plane) is the light source;
// any geometry occludes it. The radial blur (step 2) then smears this sky light toward the sun,
// producing crepuscular rays streaming around terrain/objects. Output is half-res grayscale.
//
// P2 fog coupling: occluded pixels are no longer hard 0 — they contribute their atmospheric-fog
// inscatter (fog opacity between camera and surface, times the coupling knob), so the radial
// march effectively raymarches THROUGH the fog: shafts appear in front of fogged geometry and
// scale with fog density. coupling == 0 (or fog off) reproduces the old binary mask exactly.

#moj_import <elysiumsapi:du_fog.glsl>

uniform sampler2D DepthSampler;

layout(std140) uniform DUView {   // inverse camera matrices (DUViewData)
    mat4 uInvProj;
    mat4 uInvView;
};

in vec2 texCoord;
out vec4 fragColor;

void main() {
    float d = texture(DepthSampler, texCoord).r;
    float light = (d >= 1.0) ? 1.0 : 0.0;   // 1 = unoccluded sky, 0 = geometry

    float coupling = uFogMisc.y * step(0.5, uFogB.w);   // godrayCoupling, zeroed when fog disabled
    if (coupling > 0.0 && light < 1.0) {
        vec4 v = uInvProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
        vec3 rayView = v.xyz / v.w;
        vec3 dirView = normalize(rayView);
        vec3 dirWorld = normalize(mat3(uInvView) * dirView);
        float dist = duFogLinearizeDepth(d) / max(abs(dirView.z), 1.0e-4);
        light = min(duFogFactor(uFogA.w, dirWorld.y, dist) * coupling, 1.0);
    }

    fragColor = vec4(vec3(light), 1.0);
}
