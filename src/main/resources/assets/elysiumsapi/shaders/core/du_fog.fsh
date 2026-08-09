#version 330

// Dragon Universe — P2 atmospheric fog: dual-axis (height + distance) analytic exponential fog,
// coloured from the per-dimension atmosphere (Rayleigh warm/cool via DUFogData), with border fog
// at the render-distance edge. Replaces the legacy Phase-3b depth fog.
//
// Translucent-blended onto the main target (src alpha), so there is no scene copy: the shader
// outputs (fogColor, opacity) and the blend does the mix. Sky pixels get the same height-fog
// integral over depthFar — horizontal rays saturate (horizon melts into fog), upward rays stay
// thin — so terrain fades into the sky with no seam.

#moj_import <elysiumsapi:du_fog.glsl>

uniform sampler2D DepthSampler;
uniform sampler2D CloudSampler;   // half-res cloud march (a = opacity); only read when uFogMisc.w > uFogMisc.z

layout(std140) uniform DUView {   // inverse camera matrices (DUViewData)
    mat4 uInvProj;
    mat4 uInvView;
};

in vec2 texCoord;
out vec4 fragColor;

void main() {
    if (uFogB.w < 0.5) {          // disabled -> zero alpha -> blend is a no-op
        fragColor = vec4(0.0);
        return;
    }

    // View ray through this pixel: unproject the far-plane point (ZERO_TO_ONE ndc z = 1).
    vec4 v = uInvProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
    vec3 rayView = v.xyz / v.w;
    vec3 dirView = normalize(rayView);
    vec3 dirWorld = normalize(mat3(uInvView) * dirView);

    float d = texture(DepthSampler, texCoord).r;
    bool sky = d >= 1.0;
    float dist;
    if (sky) {
        dist = uFogB.y;           // depthFar: effectively "to the horizon"
    } else {
        // Distance along the ray whose view-space Z equals the linearized depth.
        dist = duFogLinearizeDepth(d) / max(abs(dirView.z), 1.0e-4);
    }

    float f = duFogFactor(uFogA.w, dirWorld.y, dist);
    if (sky) {
        // Empty sky: fog over depthFar, cubed to concentrate the haze near the horizon (the raw
        // height integral f ~ 1/dirY hazes a wide mid-sky band). Cube keeps the melt (f~1 stays ~1).
        f = f * f * f * uFogMisc.x;
        // Volumetric clouds live at sky depth: fog them by the ray's true slab-entry distance
        // instead of the depthFar sky integral (which would radially haze the whole deck),
        // blended by cloud opacity so thin edges keep the sky melt.
        if (uFogMisc.w > uFogMisc.z) {
            float cloudA = texture(CloudSampler, texCoord).a;
            if (cloudA > 0.01) {
                float dy = abs(dirWorld.y) < 1.0e-5 ? (dirWorld.y < 0.0 ? -1.0e-5 : 1.0e-5) : dirWorld.y;
                float tA = (uFogMisc.z - uFogA.w) / dy;
                float tB = (uFogMisc.w - uFogA.w) / dy;
                float tc = clamp(max(min(tA, tB), 0.0), 0.0, uFogB.y);
                f = mix(f, duFogFactor(uFogA.w, dirWorld.y, tc), cloudA);
            }
        }
    } else {
        // Border fog: fade geometry out at the render-distance edge (cylindrical distance, so
        // looking straight down doesn't trigger it). Transmittances multiply.
        float horiz = dist * length(dirWorld.xz);
        f = 1.0 - (1.0 - f) * (1.0 - duBorderFog(horiz));
    }

    fragColor = vec4(duFogColor(dirWorld), clamp(f, 0.0, 1.0));
}
