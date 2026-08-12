#version 330

// ElysiumAPI — temporal resolve (P2-2, motion vectors P3-1): reprojection + variance-clipped
// history blend. Reprojects each pixel into last frame's screen UV — via the terrain velocity
// buffer where it has coverage (captures wave/sway animation, not just camera motion), else via
// depth + the previous view-projection — resamples the history there (Catmull-Rom), clips it
// against the current 3x3 neighborhood's variance box in YCoCg, and blends with
// luminance-weighted feedback.
// Converges SSR boil / PCF & IGN noise across frames; sub-pixel jitter is applied at the
// projection source (CameraJitterMixin).
//
// Implemented from published technique (no third-party code):
//  - variance clipping in YCoCg: Salvi, "An Excursion in Temporal Supersampling", GDC 2016
//  - Catmull-Rom history resampling (5 bilinear taps): Jimenez, "Filmic SMAA", SIGGRAPH 2016
//  - luminance-weighted feedback: Karis, "High Quality Temporal Supersampling", SIGGRAPH 2014

uniform sampler2D InSampler;       // current frame (pre-resolve copy of the main target)
uniform sampler2D HistorySampler;  // last frame's resolved output
uniform sampler2D DepthSampler;    // main depth
uniform sampler2D WaterMaskSampler; // water SSR G-buffer (a > 0 = water surface); dummy when unused
uniform sampler2D VelocitySampler; // terrain motion vectors (P3-1): rg = curUV - prevUV, cleared
                                   // to the (2,2) no-coverage sentinel; dummy when unused

layout(std140) uniform DUView {    // prefix of the 3-mat4 DUView UBO (valid std140)
    mat4 uInvProj;
    mat4 uInvView;
};

layout(std140) uniform DUTaa {
    mat4 uPrevViewProj;            // previous frame's projection * viewRotation (camera-relative)
    vec4 uCamDelta;                // xyz = current camera world pos - previous; w = velocity
                                   // buffer usable this frame (1/0)
    vec4 uParams;                  // (blendFactor, clipGamma, historyValid, waterDamp)
};

in vec2 texCoord;
out vec4 fragColor;

// YCoCg <-> RGB. Chroma-luma separation keeps the variance box tight in chroma without clipping
// legitimate luma variation, and Y doubles as the luminance for the feedback weight.
vec3 toYCoCg(vec3 c) {
    return vec3(
         0.25 * c.r + 0.5 * c.g + 0.25 * c.b,
         0.5  * c.r              - 0.5  * c.b,
        -0.25 * c.r + 0.5 * c.g - 0.25 * c.b);
}

vec3 toRGB(vec3 c) {
    return vec3(c.x + c.y - c.z, c.x + c.z, c.x - c.y - c.z);
}

// Clip toward the box center along the history->center segment (component-max norm): scales the
// offset so the point lands on the box face instead of snapping per-channel to a corner (a corner
// snap shifts hue; the directional clip only shortens the excursion).
vec3 clipToBox(vec3 c, vec3 center, vec3 extent) {
    vec3 v = c - center;
    vec3 a = abs(v) / max(extent, vec3(1e-4));
    float m = max(a.x, max(a.y, a.z));
    return m > 1.0 ? center + v / m : c;
}

// Catmull-Rom history resample, 9 logical taps folded into 5 bilinear fetches (the four corner
// taps carry ~4% of the kernel weight and are dropped; result renormalized). Removes the
// incremental blur a plain bilinear history fetch bakes in every frame — which is also why the
// old off-center-rejection damp is gone: it existed to hide that smear.
vec3 sampleHistory(vec2 uv, vec2 res) {
    vec2 pos = uv * res;
    vec2 center = floor(pos - 0.5) + 0.5;
    vec2 f = pos - center;

    // Catmull-Rom basis weights per axis (a = -0.5).
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);

    // The middle two taps per axis collapse into one bilinear fetch at the weighted midpoint.
    vec2 w12 = w1 + w2;
    vec2 uv12 = (center + w2 / w12) / res;
    vec2 uv0 = (center - 1.0) / res;
    vec2 uv3 = (center + 2.0) / res;

    vec3 sum =
          texture(HistorySampler, vec2(uv12.x, uv0.y)).rgb  * (w12.x * w0.y)
        + texture(HistorySampler, vec2(uv0.x, uv12.y)).rgb  * (w0.x  * w12.y)
        + texture(HistorySampler, uv12).rgb                 * (w12.x * w12.y)
        + texture(HistorySampler, vec2(uv3.x, uv12.y)).rgb  * (w3.x  * w12.y)
        + texture(HistorySampler, vec2(uv12.x, uv3.y)).rgb  * (w12.x * w3.y);
    float weight = w12.x * w0.y + w0.x * w12.y + w12.x * w12.y + w3.x * w12.y + w12.x * w3.y;
    return max(sum / weight, 0.0);   // negative lobes can undershoot; history must stay >= 0
}

void main() {
    vec3 current = texture(InSampler, texCoord).rgb;
    fragColor = vec4(current, 1.0);
    if (uParams.z < 0.5) {
        return;                    // no valid history yet (first frame / resize / just enabled)
    }

    float depth = texture(DepthSampler, texCoord).r;

    // P3-1 motion vectors: terrain fragments carry their ACTUAL motion (camera + wave/sway
    // animation) as curUV - prevUV, already jitter-corrected by the producer. The (2,2) clear
    // sentinel (impossible UV delta) marks no-coverage — sky, entities, discards — which falls
    // back to the camera-only depth reprojection below.
    vec2 vel = uCamDelta.w > 0.5 ? texture(VelocitySampler, texCoord).rg : vec2(2.0);
    bool hasVel = vel.x < 1.5;
    vec2 prevUV;
    if (hasVel) {
        prevUV = texCoord - vel;
    } else {
        // Reproject: depth -> view space -> camera-relative world -> previous frame's clip space.
        // 26.1 projects with ZERO_TO_ONE clip z (Vulkan-style), so NDC z IS the sampled depth — no
        // *2-1 remap (the GL-convention remap collapses reconstructed positions toward the camera
        // at range; same root cause as the distant-shadow fix in du_shadow_apply).
        vec4 ndc = vec4(texCoord * 2.0 - 1.0, depth, 1.0);
        vec4 vp = uInvProj * ndc;
        vec3 viewPos = vp.xyz / vp.w;
        vec3 camRel = mat3(uInvView) * viewPos;
        // Sky (depth == 1): infinitely far, rotation-only — adding the camera delta would smear it.
        if (depth < 1.0) {
            camRel += uCamDelta.xyz;
        }
        vec4 clip = uPrevViewProj * vec4(camRel, 1.0);
        if (clip.w <= 0.0) {
            return;                // was behind the previous camera
        }
        prevUV = (clip.xy / clip.w) * 0.5 + 0.5;
    }
    if (any(lessThan(prevUV, vec2(0.0))) || any(greaterThan(prevUV, vec2(1.0)))) {
        return;                    // off-screen last frame: no history to blend
    }

    vec2 res = vec2(textureSize(HistorySampler, 0));
    vec3 history = toYCoCg(sampleHistory(prevUV, res));

    // First and second moments of the 3x3 neighborhood in YCoCg -> mu ± gamma*sigma variance box
    // (Salvi). Tracks the local distribution instead of min/max: one outlier texel no longer
    // inflates the box (less ghosting), while genuinely noisy regions keep a wide sigma and
    // converge instead of flickering. uParams.y = gamma.
    vec3 m1 = vec3(0.0);
    vec3 m2 = vec3(0.0);
    for (int x = -1; x <= 1; x++) {
        for (int y = -1; y <= 1; y++) {
            vec3 c = toYCoCg(texelFetch(InSampler, ivec2(gl_FragCoord.xy) + ivec2(x, y), 0).rgb);
            m1 += c;
            m2 += c * c;
        }
    }
    vec3 mu = m1 / 9.0;
    vec3 sigma = sqrt(max(m2 / 9.0 - mu * mu, 0.0));
    vec3 extent = uParams.y * sigma;
    // Volumetric clouds live at sky depth and are marched stochastically: their per-frame
    // variance would need many sigma to converge. Widen the box for sky pixels. Safe: sky
    // reprojection is rotation-only and exact, so a loose box can't ghost geometry; it just
    // lets the cloud dither accumulate.
    if (depth >= 1.0) {
        extent = extent * 1.75 + 0.02;
    }
    vec3 clamped = clipToBox(history, mu, extent);

    // Luminance-weighted feedback (Karis): where current and clipped-history luma disagree, the
    // pixel is mid-transition — shorten the history so it converges instead of oscillating;
    // stable pixels keep full feedback.
    float lumC = toYCoCg(current).x;
    float diff = abs(lumC - clamped.x) / max(max(lumC, clamped.x), 0.2);
    float w = 1.0 - diff;
    float blend = uParams.x * mix(0.8, 1.0, w * w);

    // Sky/cloud pixels converge on a longer history: exact rotation reprojection means the extra
    // feedback costs nothing in ghosting, and the stochastic cloud march needs ~2x the samples.
    if (depth >= 1.0) {
        blend = min(blend + 0.25, 0.95);
    }

    // Water damp — FALLBACK ONLY. With a motion vector the history follows the wave, so full
    // accumulation is correct (shading change from the animated normal is bounded by the variance
    // clip). Without one, full history low-passes the wave animation into a cloudy smear at a
    // still camera, so damp the blend where the water G-buffer mask says water. uParams.w is
    // forced to 1.0 (no-op) when the mask buffer is stale or absent.
    if (!hasVel && texture(WaterMaskSampler, texCoord).a > 0.0) {
        blend *= uParams.w;
    }

    fragColor = vec4(mix(current, toRGB(clamped), blend), 1.0);
}
