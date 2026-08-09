#version 330

// Dragon Universe — Task 5 color grading (final pass) + P2-9 cinematic camera FX. Operates on the
// composited, tone-mapped LDR frame (every other look-stack pass has already run), overwriting it
// with the graded result. Neutral params are an exact identity. Order: DoF (resampling) ->
// white balance -> lift/gamma/gain -> contrast -> saturation -> sky-tint -> chromatic aberration ->
// vignette -> film grain. All cinematic add-ons are zero-off and share this one pass (no extra
// copies or targets).

#moj_import <elysiumsapi:du_fog.glsl>   // depth linearization (near/far in uFogB) for the DoF CoC

uniform sampler2D InSampler;    // composited LDR frame (pre-grade copy)
uniform sampler2D DepthSampler; // main scene depth (DoF only; bound always, read only when DoF on)
uniform sampler2D LutSampler;   // image LUT, strip format: 32 blue slices of 32x32 laid out 1024x32

layout(std140) uniform DUGrade {
    vec4 uP0;       // x=contrast, y=saturation, z=temperature, w=tint
    vec4 uLift;     // rgb additive (shadows)
    vec4 uGamma;    // rgb per-channel gamma (midtones)
    vec4 uGain;     // rgb multiplicative (highlights)
    vec4 uSky;      // x=skyStrength, y=skyEnabled, z=gradeEnabled (static grade)
    vec4 uSkyWarm;  // rgb tint toward the sun
    vec4 uSkyCool;  // rgb tint away from the sun
    vec4 uCine1;    // x=vignetteStrength, y=vignettePower, z=grainStrength, w=caStrength
    vec4 uCine2;    // x=dofEnabled, y=dofFocus (<0 = autofocus), z=dofRange, w=dofMaxRadius (px)
    vec4 uCine3;    // x=time (grain animation), y=LUT strength (0 = LUT off)
};

// Prefix of the DUView buffer (only the two inverse matrices are needed to rebuild the view ray).
layout(std140) uniform DUView {
    mat4 uInvProj;   // clip -> view
    mat4 uInvView;   // view -> world (rotation)
};

// Prefix of the DUGodray buffer up to uSunDir (world-space sun direction; the only member we read).
layout(std140) uniform DUGodray {
    vec4 uGodSun;
    vec4 uGodParams;
    vec4 uGodSunColor;
    vec4 uGodRim;
    vec4 uGodRim2;
    vec4 uSunDir;    // xyz = world-space sun direction (view-independent)
};

in vec2 texCoord;
out vec4 fragColor;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
const float GOLDEN_ANGLE = 2.39996323;

float hash13(vec3 p) {
    p = fract(p * 0.1031);
    p += dot(p, p.zyx + 31.32);
    return fract((p.x + p.y) * p.z);
}

void main() {
    vec2 texel = 1.0 / vec2(textureSize(InSampler, 0));
    vec3 c;

    // ---- DoF: small golden-angle disc blur, radius from the circle of confusion -----------------
    if (uCine2.x > 0.5) {
        float ld = duFogLinearizeDepth(texture(DepthSampler, texCoord).r);
        float focus = uCine2.y >= 0.0
                ? uCine2.y
                : duFogLinearizeDepth(texture(DepthSampler, vec2(0.5)).r);   // autofocus: crosshair
        float coc = clamp(abs(ld - focus) / uCine2.z, 0.0, 1.0);
        float radius = coc * uCine2.w;
        if (radius > 0.5) {
            vec3 acc = texture(InSampler, texCoord).rgb;
            for (int i = 0; i < 8; i++) {
                float fi = float(i) + 0.5;
                float r = radius * sqrt(fi / 8.0);
                float a = fi * GOLDEN_ANGLE;
                acc += texture(InSampler, texCoord + vec2(cos(a), sin(a)) * r * texel).rgb;
            }
            c = acc / 9.0;
        } else {
            c = texture(InSampler, texCoord).rgb;
        }
    } else {
        c = texture(InSampler, texCoord).rgb;
    }

    // Static creative grade (independent toggle from the sky-tint below).
    if (uSky.z > 0.5) {
        // White balance. temp > 0 warms (R up, B down); tint > 0 toward magenta (G down), < 0 green.
        float temp = uP0.z;
        float tint = uP0.w;
        c *= vec3(1.0 + 0.2 * temp, 1.0 - 0.2 * tint, 1.0 - 0.2 * temp);

        // Lift / gamma / gain (ASC-CDL-style): gain scales, lift offsets shadows, gamma reshapes mids.
        c = uGain.rgb * c + uLift.rgb;
        c = pow(max(c, 0.0), 1.0 / max(uGamma.rgb, vec3(1.0e-3)));

        // Contrast around mid-grey, then saturation around luma.
        c = (c - 0.5) * uP0.x + 0.5;
        float l = dot(c, LUMA);
        c = mix(vec3(l), c, uP0.y);
    }

    // Directional sky-tint (sun-driven, view-independent of the sun's *screen* position). Rebuild this
    // pixel's world view ray and tint toward the warm colour when looking toward the world sun, the cool
    // colour when looking away, neutral side-on. A cheap full-frame atmospheric wash; strongest on the
    // sky but applied everywhere. Depth-independent: only the ray DIRECTION through the pixel matters.
    if (uSky.y > 0.5) {
        vec4 vp = uInvProj * vec4(texCoord * 2.0 - 1.0, 1.0, 1.0);
        vec3 worldDir = normalize(mat3(uInvView) * normalize(vp.xyz / vp.w));  // camera -> pixel (world)
        float a = dot(worldDir, normalize(uSunDir.xyz));                       // -1 away .. +1 toward sun
        vec3 tintCol = a >= 0.0 ? mix(vec3(1.0), uSkyWarm.rgb, a)
                                : mix(vec3(1.0), uSkyCool.rgb, -a);
        c = mix(c, c * tintCol, uSky.x);
    }

    // ---- Image LUT: creative look transform on the graded LDR color, before the lens/film FX ----
    // Strip layout: 32 blue slices of 32x32 (1024x32). Red/green index INSIDE a slice with the
    // half-texel offset + (N-1)/N scale so bilinear filtering interpolates within the LUT and never
    // bleeds across slice boundaries (the classic LUT banding bug); blue interpolates by sampling
    // the two neighbouring slices and mixing manually.
    if (uCine3.y > 0.0) {
        vec3 lc = clamp(c, 0.0, 1.0);
        float b = lc.b * 31.0;
        float s0 = floor(b);
        float s1 = min(s0 + 1.0, 31.0);
        vec2 inSlice = vec2((lc.r * 31.0 + 0.5) / 1024.0, (lc.g * 31.0 + 0.5) / 32.0);
        vec3 l0 = texture(LutSampler, inSlice + vec2(s0 / 32.0, 0.0)).rgb;
        vec3 l1 = texture(LutSampler, inSlice + vec2(s1 / 32.0, 0.0)).rgb;
        c = mix(c, mix(l0, l1, b - s0), uCine3.y);
    }

    // ---- Chromatic aberration: radial R/B split, growing quadratically toward the edges ---------
    if (uCine1.w > 0.0) {
        vec2 fromCentre = texCoord - 0.5;
        vec2 off = fromCentre * dot(fromCentre, fromCentre) * uCine1.w * 0.1;
        // Fringes sample the pre-grade input — the mismatch vs the graded centre channel is
        // invisible at fringe widths and saves grading three samples.
        c.r = mix(c.r, texture(InSampler, texCoord + off).r, min(uCine1.w * 4.0, 1.0));
        c.b = mix(c.b, texture(InSampler, texCoord - off).b, min(uCine1.w * 4.0, 1.0));
    }

    // ---- Vignette: smooth corner falloff, aspect-corrected ---------------------------------------
    if (uCine1.x > 0.0) {
        vec2 res = vec2(textureSize(InSampler, 0));
        vec2 p = (texCoord - 0.5) * vec2(res.x / res.y, 1.0);
        float d = clamp(length(p) / 0.9, 0.0, 1.0);   // ~1 at the corners for 16:9
        c *= 1.0 - uCine1.x * pow(d, uCine1.y);
    }

    // ---- Film grain: animated luma-weighted hash noise -------------------------------------------
    if (uCine1.z > 0.0) {
        float g = hash13(vec3(gl_FragCoord.xy, uCine3.x)) - 0.5;
        float l = dot(c, LUMA);
        c += g * uCine1.z * (0.3 + 0.7 * (1.0 - l));   // grain reads stronger in shadows, like film
    }

    fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
