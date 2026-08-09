package studio.elysium.api.mixin.sodium;

import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import studio.elysium.api.render.core.DUShadowData;
import studio.elysium.api.render.post.DUEmissiveBuffer;
import studio.elysium.api.render.post.DUNormalBuffer;
import studio.elysium.api.render.water.DUWater;

/**
 * Injects a world-space normal output into Sodium's terrain shaders so the look stack gets a real
 * geometry-normals G-buffer instead of the depth-reconstructed one. Sodium loads its GLSL from its
 * own jar via the classloader ({@code Class.getResourceAsStream("/assets/sodium/shaders/...")}),
 * <b>bypassing the resource-pack system</b>, so a pack override can't reach it — string surgery on
 * the loaded source is the only path.
 *
 * <p>The vertex shader already computes the camera-relative world position but doesn't pass it on;
 * added an {@code out}/{@code in} varying for it and compute {@code normalize(cross(dFdx, dFdy))} in the
 * fragment shader, writing it to {@code layout(location = 1)}. Because the shaders are
 * {@code #version 330 core}, the explicit layout qualifier binds the second output automatically — no
 * program-link patch needed.</p>
 *
 * <p><b>Fail-soft:</b> every anchor substring is checked <i>before</i> any replacement. If the source
 * shape doesn't match (a newer Sodium), leave the source untouched and trip
 * {@link DUNormalBuffer#markShaderFailed} so the MRT attach never runs against a program lacking
 * the normal output — a blind inject would be a GLSL compile failure = dead terrain renderer. </p>
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.gl.shader.ShaderLoader", remap = false)
public class SodiumShaderLoaderMixin {

    /**
     * Sign on the reconstructed normal. {@code cross(dFdx, dFdy)} orientation depends on screen
     * handedness and triangle winding, so this is verified in-game against a known +Y top face:
     * if a flat top reads as -Y, flip to {@code "-1.0"}.
     */
    @Unique
    private static final String NORMAL_SIGN = "1.0";

    /**
     * Global-scope GLSL appended after {@code out vec4 fragColor;}: the water uniforms (bound per-frame by
     * {@code DUWater}) plus clean-room helpers — a value-noise height field for the multi-octave ripple
     * normal and a depth→view-space reconstruction.
     */
    @Unique
    private static final String WATER_GLOBALS = """

            // === Dragon Universe Stage 1 water material (depth-aware; clean-room) ===
            in vec3 du_WaveNormal;
            in vec2 du_WaveBaseXZ;   // undisplaced world xz (see the vsh note)
            uniform sampler2D du_OpaqueDepth;
            uniform mat4 du_InvProj;
            uniform mat3 du_NormalToView;
            uniform vec3 du_SunDirVS;
            uniform vec2 du_CamPos;
            uniform float du_Time;
            uniform vec4 du_WaterStillUV;
            uniform vec4 du_WaterFlowUV;
            uniform float du_WaterEnabled;
            // Stage D colored shadows: during the sun's-eye TRANSLUCENT re-invoke (du_ShadowPass>0.5) the
            // fragment emits a flat occluder TINT into the tint map instead of the full water surface shading.
            uniform float du_ShadowPass;
            uniform float du_ShadowIceDepth;
            uniform float du_WaterColoredShadows;
            uniform float du_ColoredWaterOpacity;
            uniform float du_AlphaK;
            uniform float du_AlphaMin;
            uniform float du_AlphaMax;
            uniform float du_FogDensity;
            uniform vec3 du_DeepColor;
            uniform vec3 du_ShallowColor;
            uniform float du_FoamWidth;
            uniform vec3 du_FoamColor;
            uniform float du_FresnelF0;
            uniform float du_Glint;
            uniform float du_NormalScale;
            uniform float du_NormalStrength;
            uniform float du_NormalSpeed;
            uniform float du_EyeInWater;
            uniform vec3 du_UnderColor;
            uniform float du_UnderFresnelPow;
            uniform float du_UnderAlphaMin;
            uniform float du_UnderAlphaMax;
            uniform sampler2D du_RippleField;
            uniform sampler2D du_NoisePack;
            uniform float du_WaterProbe;
            uniform float du_FresnelPow;
            uniform float du_Roughness;
            uniform float du_Reflectivity;
            uniform float du_BiomeTint;
            uniform float du_RegionalVar;
            uniform sampler2D du_OpaqueColor;   // opaque scene colour (pre-translucent snapshot)
            uniform float du_RefractEnabled;
            uniform float du_RefractStrength;
            uniform float du_FovScale;
            uniform vec3 du_Sigma;
            uniform vec3 du_ScatterColor;
            uniform float du_ScatterBright;
            uniform float du_BehindLift;
            uniform float du_WaveEnabled;
            uniform float du_WaveAmplitude;
            uniform float du_WaveLength;
            uniform float du_WaveSpeed;
            uniform float du_WaveSteepness;
            uniform float du_RippleEnabled;
            uniform float du_RippleExtent;
            uniform float du_RippleTexel;
            uniform float du_RippleNormalStr;
            uniform vec2 du_RippleSubTexel;
            // SSR routing (Step 0): water surface G-buffer at location=2 (rg=oct view normal, b=fresnel,
            // a=surface depth/mask). Bound only for the translucent water pass (DUWaterGbuffer); when SSR
            // is off the attachment isn't bound, so the write is discarded.
            layout(location = 2) out vec4 du_WaterGbuf;
            uniform float du_SsrEnabled;
            vec2 du_octEncode(vec3 n) {
                n /= (abs(n.x) + abs(n.y) + abs(n.z));
                vec2 e = n.xy;
                if (n.z < 0.0) {
                    e = (1.0 - abs(e.yx)) * vec2(e.x >= 0.0 ? 1.0 : -1.0, e.y >= 0.0 ? 1.0 : -1.0);
                }
                return e;
            }
            bool du_inUV(vec2 uv, vec4 b) { return all(greaterThanEqual(uv, b.xy)) && all(lessThanEqual(uv, b.zw)); }
            // Per-FRAGMENT Gerstner normal. The vsh du_WaveNormal varying interpolates linearly
            // across 1-block quads, and with wavelengths of a few blocks that piecewise-linear
            // normal field shades as BLOCK-GRID FACETS — rows of grid-aligned glints marching to
            // the horizon at grazing sun angles. Same wave bank as the vsh du_gerstner (KEEP IN
            // SYNC), normal term only, evaluated at the fragment's world xz. The fragment sits at
            // the DISPLACED position (xz shifted by up to Q*A); the small phase error is accepted.
            vec3 du_waveNrm(vec2 p) {
                // 8-wave bank, dispersion + phase offsets: KEEP IN SYNC with vsh du_gerstner
                // / CPU waveHeightAt.
                vec2 dirs[8] = vec2[8](
                    normalize(vec2(1.0, 0.30)),
                    normalize(vec2(-0.70, 0.70)),
                    normalize(vec2(0.20, -1.00)),
                    normalize(vec2(-0.90, -0.40)),
                    normalize(vec2(0.55, 0.83)),
                    normalize(vec2(-0.25, -0.95)),
                    normalize(vec2(0.95, -0.35)),
                    normalize(vec2(-0.99, 0.15))
                );
                float lenScale[8] = float[8](1.0, 0.62, 0.38, 0.23, 0.81, 0.49, 0.29, 0.17);
                float ampScale[8] = float[8](0.59, 0.32, 0.19, 0.11, 0.42, 0.25, 0.15, 0.09);
                const float DU_G = 0.0245;
                const float wavePhase[8] = float[8](0.0, 1.7, 3.9, 5.3, 0.9, 2.6, 4.6, 5.9);
                float nx = 0.0;
                float ny = 1.0;
                float nz = 0.0;
                for (int i = 0; i < 8; i++) {
                    vec2 D = dirs[i];
                    float L = max(du_WaveLength * lenScale[i], 0.001);
                    float A = du_WaveAmplitude * ampScale[i];
                    float w = 6.28318530718 / L;
                    float ph = w * dot(D, p) + du_WaveSpeed * sqrt(DU_G * w) * du_Time + wavePhase[i];
                    float S = sin(ph);
                    float C = cos(ph);
                    float WA = w * A;
                    float Q = du_WaveSteepness / max(WA * 8.0, 0.001);
                    nx += -D.x * WA * C;
                    nz += -D.y * WA * C;
                    ny += -Q * WA * S;
                }
                return normalize(vec3(nx, ny, nz));
            }
            // Detail normal from the baked noise pack (du_noise_pack.png, REPEAT LINEAR on its
            // unit): .rg are two independent smooth fBm noises, read directly as the normal's
            // xz slope pair at three wind-scrolled scales. Replaces the old procedural
            // hash-value-noise heightfield + central differences — the hash's fract(p*127.1)
            // lost float precision at world coords in the thousands and decorrelated per pixel
            // ("TV static" water at distance), and cost ~48 hash evals/fragment vs 3 taps here.
            vec3 du_waterNormalWorld(vec2 w, float strength, float dist) {
                // Pack base features span 1/8 tile (256px bake), so 0.125 keeps
                // du_NormalScale's feature-size meaning (features ~ 1/du_NormalScale blocks).
                vec2 uv = w * (du_NormalScale * 0.125);
                vec2 drift = du_Time * du_NormalSpeed * vec2(1.0, 0.65) * 0.125;
                // Regional variation: a real sea state is not statistically uniform — it has
                // calm lanes and gusty patches. One very-low-frequency tap (~250-block
                // features, slow weather drift) modulates detail AMPLITUDE (r) and SCALE (g),
                // so distant patches stop reading as copies of each other even where the
                // micro-pattern itself repeats. This targets perceived repetitiveness; the
                // rotated tap below targets literal tiling.
                vec2 reg = texture(du_NoisePack, w * 0.0005 + drift * 0.05).rg;
                uv *= 1.0 + du_RegionalVar * 0.33 * (reg.g * 2.0 - 1.0);
                // Anti-tiling: the 256px tile holds only ~8 base features, so a single lattice
                // visibly repeats every tile. The second tap runs on a ROTATED, incommensurately
                // scaled copy (translation periods never re-align) and two taps swap channels
                // (.gr) so no two taps share a pattern.
                vec2 uvR = mat2(0.795, 0.606, -0.606, 0.795) * uv * 1.37;
                // Distance behavior (reference-calibrated): detail lives in a NEAR BAND — fine
                // taps fade by ~48 blocks (features go subpixel and only alias/sparkle), and the
                // WHOLE field tapers toward near-flat far out, where fog + the smooth sky-gradient
                // reflection own the look. A calm far field is also what hides texture repetition:
                // tiling is most visible compressed at grazing distance, and out there the
                // amplitude is gone. The ~22x broad swell stays as a gentle constant, not a
                // far-field boost.
                float far = clamp(dist / 48.0, 0.0, 1.0);
                vec2 g = texture(du_NoisePack, uv + drift).rg - 0.5;
                g += (texture(du_NoisePack, uvR - drift * 1.3).gr - 0.5) * 0.9 * (1.0 - far);
                g += (texture(du_NoisePack, uv * 3.7 + drift * 2.2).rg - 0.5) * 0.55 * (1.0 - far);
                g += (texture(du_NoisePack, uv * 0.045 - drift * 0.3).gr - 0.5) * 0.35;
                g *= 1.0 + du_RegionalVar * (reg.r * 2.0 - 1.0);
                g *= 1.0 - 0.85 * far;
                return normalize(vec3(-g.x * strength, 1.0, -g.y * strength));
            }
            vec3 du_viewPos(vec2 uv, float depth) {
                vec4 ndc = vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 v = du_InvProj * ndc;
                return v.xyz / v.w;
            }
            """;

    /**
     * Statements appended inside {@code main()} right after Sodium's final {@code fragColor = _linearFog(...)}:
     * for water fragments only (atlas-UV gated), recompute the surface from the opaque-depth delta — alpha &
     * fog from the through-water path, shoreline foam from the world-up Y-delta, fresnel sun glint, and a
     * multi-octave perturbed normal.
     */
    @Unique
    private static final String WATER_BODY = """

                if (du_ShadowPass > 0.5) {
                    // Ice self-depth mode: only ice-class fragments write (depth-only FBO, color
                    // ignored) — water/glass discard so they never hard-shadow.
                    if (du_ShadowIceDepth > 0.5) {
                        if (!(du_MatEnabled > 0.5 && du_matId(v_TexCoord) == 2.0)) discard;
                        fragColor = vec4(0.0);
                    }
                    // Stage D: sun's-eye colored-shadow pass. Emit a flat occluder tint (rgb) + opacity (a)
                    // into the tint map; bypass ALL water surface shading (no SSR/refraction/sky/waves/fog),
                    // so normal frames (du_ShadowPass==0) are untouched. Glass/other translucent: dyed albedo
                    // (Sodium's pre-fog `color`). Water: the material's shallow/deep tint, or excluded.
                    else if (du_inUV(v_TexCoord, du_WaterStillUV) || du_inUV(v_TexCoord, du_WaterFlowUV)) {
                        if (du_WaterColoredShadows < 0.5) discard;   // water off → write no occlusion at all
                        fragColor = vec4(mix(du_ShallowColor, du_DeepColor, 0.5), du_ColoredWaterOpacity);
                    } else {
                        fragColor = vec4(color.rgb, color.a);
                    }
                } else if (du_WaterEnabled > 0.5 && (du_inUV(v_TexCoord, du_WaterStillUV) || du_inUV(v_TexCoord, du_WaterFlowUV))) {
                    // Shared, eye-independent surface prep (value-identical to the original above-water path).
                    vec2 du_suv = gl_FragCoord.xy / vec2(textureSize(du_OpaqueDepth, 0));
                    vec3 du_Pw = du_viewPos(du_suv, gl_FragCoord.z);
                    vec3 du_V = normalize(-du_Pw);
                    vec3 du_up = normalize(du_NormalToView * vec3(0.0, 1.0, 0.0));
                    vec3 du_waveWorld = du_WaveEnabled > 0.5
                            ? du_waveNrm(du_WaveBaseXZ)
                            : normalize(du_WaveNormal);
                    // FLAT albedo: the vanilla water sprite is a 16px animated texture TILED PER
                    // BLOCK — used as the base color it reads as an obvious repeating grid that no
                    // normal-stack work can hide. Vanilla atlas mips are sprite-aware, so one
                    // mip-4 tap at the sprite center averages the whole sprite: per-block pattern
                    // gone, animated frame tint kept, v_Color (lightmap/AO/biome tint) and vanilla
                    // fog applied exactly like Sodium's own `color`.
                    vec2 du_wSprC = (du_inUV(v_TexCoord, du_WaterStillUV)
                            ? (du_WaterStillUV.xy + du_WaterStillUV.zw)
                            : (du_WaterFlowUV.xy + du_WaterFlowUV.zw)) * 0.5;
                    vec3 du_flatAlb = _linearFog(vec4(textureLod(u_BlockTex, du_wSprC, 4.0).rgb
                            * v_Color.rgb, 1.0), v_FragDistance, u_FogColor, u_EnvironmentFog,
                            u_RenderFog, fadeFactor).rgb;
                    // Geometry-time sun shadow (the root-cause fix for the shore gap): sample the
                    // sun map at THIS fragment's interpolated d_WorldPos — the exact light-space
                    // position, no depth-buffer reconstruction. The composite receiver's covered
                    // path is retired (at grazing incidence its reconstruction slid whole blocks
                    // along the view ray); water, like ice, shadows itself at draw time. Factor
                    // computed here, MULTIPLIED AT THE END of the water branch so shadow darkens
                    // reflections and glint too (ICE_BODY parity).
                    vec3 du_wShadowMul = vec3(1.0);
                    if (du_SunShadowOn > 0.5 && du_TranslucentPass > 0.5) {
                        vec4 du_wlc = du_SunVP
                                * vec4(d_WorldPos + du_waveWorld * du_SunTexelW * 2.0, 1.0);
                        vec3 du_wndc = du_wlc.xyz / du_wlc.w;
                        if (du_SunMapWarp > 0.0) {
                            du_wndc.xy /= length(du_wndc.xy) * du_SunMapWarp + (1.0 - du_SunMapWarp);
                        }
                        vec2 du_wsuv = du_wndc.xy * 0.5 + 0.5;
                        float du_wref = du_wndc.z * 0.5 + 0.5 - 0.15 / du_SunDepthRange;
                        if (all(greaterThanEqual(du_wsuv, vec2(0.0)))
                                && all(lessThanEqual(du_wsuv, vec2(1.0))) && du_wref <= 1.0) {
                            // Spatially WIDER kernel than the composite (radius × du_SunDrawSoftScale,
                            // 24 taps): the composite's softness comes from TAA accumulation, but the
                            // TAA resolve damps history on water-mask pixels (wave smear), so the
                            // dithered kernel never converges here. Single-frame softness instead.
                            vec2 du_wtex = 1.0 / vec2(textureSize(du_SunShadowMap, 0));
                            float du_wrot = fract(52.9829189 * fract(dot(gl_FragCoord.xy,
                                    vec2(0.06711056, 0.00583715)))) * 6.2831853;
                            float du_wsh = 0.0;
                            for (int du_wi = 0; du_wi < 24; du_wi++) {
                                float du_wfi = float(du_wi) + 0.5;
                                vec2 du_woff = vec2(cos(du_wfi * 2.39996323 + du_wrot),
                                                    sin(du_wfi * 2.39996323 + du_wrot))
                                        * (sqrt(du_wfi / 24.0) * du_SunPcfRadius * du_SunDrawSoftScale)
                                        * du_wtex;
                                du_wsh += (du_wref <= texture(du_SunShadowMap, du_wsuv + du_woff).r)
                                        ? 0.0 : 1.0;
                            }
                            // Map-edge fade (the receiver's 6% ramp) so the shadow-distance
                            // boundary is a soft ramp, not a pop.
                            float du_wedge = min(min(du_wsuv.x, 1.0 - du_wsuv.x),
                                                 min(du_wsuv.y, 1.0 - du_wsuv.y));
                            du_wShadowMul = mix(vec3(1.0), du_SunTint,
                                    du_wsh * (1.0 / 24.0) * du_SunGate * du_SunStr
                                    * smoothstep(0.0, 0.06, du_wedge));
                            // Stage D colored tint (draw-time): covered pixels return identity in the
                            // composite before its colored sample, so ice/water tint here. Projected
                            // through du_ColoredVP — the VP the (one-frame-old) map was DRAWN with —
                            // so a world point lands on the same texel every frame (no jitter).
                            // 24-tap unrotated spiral (wide = averages texel-snap edge flips; fixed
                            // angles = deterministic per world point); COLOR is one center tap.
                            if (du_ColoredOn > 0.5) {
                                vec4 du_wclc = du_ColoredVP
                                        * vec4(d_WorldPos + du_waveWorld * du_SunTexelW * 2.0, 1.0);
                                vec3 du_wcnd = du_wclc.xyz / du_wclc.w;
                                if (du_SunMapWarp > 0.0) {
                                    du_wcnd.xy /= length(du_wcnd.xy) * du_SunMapWarp + (1.0 - du_SunMapWarp);
                                }
                                vec2 du_wcsuv = du_wcnd.xy * 0.5 + 0.5;
                                float du_wcref = du_wcnd.z * 0.5 + 0.5 - 0.15 / du_SunDepthRange;
                                if (all(greaterThanEqual(du_wcsuv, vec2(0.0)))
                                        && all(lessThanEqual(du_wcsuv, vec2(1.0))) && du_wcref <= 1.0) {
                                    int du_wct = int(max(1.0, du_ColoredTaps));
                                    float du_wcf = 0.0;
                                    for (int du_wc = 0; du_wc < du_wct; du_wc++) {
                                        float du_wci = float(du_wc) + 0.5;
                                        vec2 du_wco = vec2(cos(du_wci * 2.39996323),
                                                           sin(du_wci * 2.39996323))
                                                * (sqrt(du_wci / float(du_wct)) * du_ColoredRadius)
                                                * du_wtex;
                                        du_wcf += (du_wcref <= texture(du_ColoredDepthMap, du_wcsuv + du_wco).r)
                                                ? 0.0 : 1.0;
                                    }
                                    vec4 du_wctint = texture(du_ColoredTintMap, du_wcsuv);
                                    float du_wcamt = (du_wcf / float(du_wct)) * du_wctint.a * du_ColoredStr
                                            * du_SunGate * smoothstep(0.0, 0.06, du_wedge);
                                    du_wShadowMul *= mix(vec3(1.0), du_wctint.rgb, du_wcamt);
                                }
                            }
                        }
                        // Entity/player map: unwarped, own VP. min() with the terrain factor so
                        // overlap doesn't double-darken (player shadow on water lived in the
                        // retired composite covered path; this replaces it).
                        if (du_SunEntityOn > 0.5) {
                            vec4 du_welc = du_SunEntityVP
                                    * vec4(d_WorldPos + du_waveWorld * du_SunEntityTexelW * 2.0, 1.0);
                            vec3 du_wendc = du_welc.xyz / du_welc.w;
                            vec2 du_wesuv = du_wendc.xy * 0.5 + 0.5;
                            float du_weref = du_wendc.z * 0.5 + 0.5 - 0.15 / du_SunDepthRange;
                            if (all(greaterThanEqual(du_wesuv, vec2(0.0)))
                                    && all(lessThanEqual(du_wesuv, vec2(1.0))) && du_weref <= 1.0) {
                                // 8-tap Vogel PCF (mirrors the composite's entity block) at the
                                // widened draw-time radius — a single binary tap read as a blocky
                                // 1:1 silhouette on water while land got the filtered edge.
                                vec2 du_wetex = 1.0 / vec2(textureSize(du_SunEntityMap, 0));
                                float du_werot = fract(52.9829189 * fract(dot(gl_FragCoord.xy,
                                        vec2(0.06711056, 0.00583715)))) * 6.2831853;
                                float du_wesh = 0.0;
                                for (int du_we = 0; du_we < 8; du_we++) {
                                    float du_wei = float(du_we) + 0.5;
                                    vec2 du_weo = vec2(cos(du_wei * 2.39996323 + du_werot),
                                                       sin(du_wei * 2.39996323 + du_werot))
                                            * (sqrt(du_wei / 8.0) * du_SunPcfRadius * du_SunDrawSoftScale)
                                            * du_wetex;
                                    du_wesh += (du_weref <= texture(du_SunEntityMap, du_wesuv + du_weo).r)
                                            ? 0.0 : 1.0;
                                }
                                du_wShadowMul = min(du_wShadowMul, mix(vec3(1.0), du_SunTint,
                                        du_wesh * 0.125 * du_SunGate * du_SunStr));
                            }
                        }
                    }
                    vec3 du_waveVS = normalize(du_NormalToView * du_waveWorld);
                    // Constant perturbation. The old form scaled by Schlick + the shaded fragment
                    // color — backwards on both counts: fresnel RISES toward grazing, so detail was
                    // weakest looking straight down (where it should show) and strongest at grazing
                    // (where a pixel spans the most wavelets = worst specular aliasing), and the
                    // color coupling made wave detail fade in shadow/fog. The angular response
                    // lives in the SSR grazing roughness boost now, not in the normal.
                    float du_pert = du_NormalStrength;
                    // d_WorldPos is camera-relative — anchor the detail-normal noise to world space too.
                    vec3 du_rippleN = du_waterNormalWorld(du_WaveBaseXZ, du_pert, length(d_WorldPos.xz));
                    vec3 du_worldN = normalize(du_waveWorld + vec3(du_rippleN.x, 0.0, du_rippleN.z));
                    // Stage 3: layer the world-anchored ripple-sim height field as an extra normal source.
                    if (du_RippleEnabled > 0.5) {
                        vec2 du_rUV = d_WorldPos.xz / du_RippleExtent + 0.5 + du_RippleSubTexel;
                        if (du_rUV.x > 0.0 && du_rUV.x < 1.0 && du_rUV.y > 0.0 && du_rUV.y < 1.0) {
                            float du_rt = du_RippleTexel;
                            float du_shl = texture(du_RippleField, du_rUV - vec2(du_rt, 0.0)).r;
                            float du_shr = texture(du_RippleField, du_rUV + vec2(du_rt, 0.0)).r;
                            float du_shu = texture(du_RippleField, du_rUV - vec2(0.0, du_rt)).r;
                            float du_shd = texture(du_RippleField, du_rUV + vec2(0.0, du_rt)).r;
                            vec3 du_simSlope = vec3(-(du_shr - du_shl) * du_RippleNormalStr, 0.0, -(du_shd - du_shu) * du_RippleNormalStr);
                            du_worldN = normalize(du_worldN + du_simSlope);
                        }
                    }
                    vec3 du_N = normalize(du_NormalToView * du_worldN);
                    float du_NoV = clamp(dot(du_N, du_V), 0.0, 1.0);

                    if (du_EyeInWater < 0.5) {
                        // Top-side: surface seen from above (Stage 1 path — through-water depth difference).
                        vec3 du_Po = du_viewPos(du_suv, texture(du_OpaqueDepth, du_suv).r);
                        float du_t = max(0.0, length(du_Po - du_Pw));
                        float du_dy = max(0.0, dot(du_Pw - du_Po, du_up));
                        // du_Reflectivity: master gloss dial. F0 only sets the Schlick FLOOR —
                        // the visible mid/grazing sheen is dominated by the (1-F0) term times
                        // the planar/SSR strengths, so scaling the whole fresnel is the knob
                        // that actually dims the mirror look (planar blend, glint, and the
                        // G-buffer fresnel SSR reads all inherit it).
                        float du_fres = (du_FresnelF0 + (1.0 - du_FresnelF0)
                                * pow(1.0 - du_NoV, du_FresnelPow)) * du_Reflectivity;
                        float du_fog = 1.0 - exp(-du_FogDensity * du_t);
                        float du_alpha = clamp(1.0 - exp(-du_AlphaK * du_t), du_AlphaMin, du_AlphaMax);
                        vec3 du_col = mix(du_flatAlb * du_ShallowColor, du_DeepColor, du_fog);
                        // Screen-space refraction + per-channel absorption of the OPAQUE scene
                        // behind the surface (snapshot taken pre-translucent-pass; translucents
                        // behind water won't show — see captureOpaqueColor). The blend-dependent
                        // lerp above stays as the gated fallback.
                        if (du_RefractEnabled > 0.5) {
                            // FOV-compensated, perspective-attenuated normal offset; attenuated
                            // by available water depth so shorelines don't tear.
                            vec2 du_roff = du_worldN.xz * du_RefractStrength * du_FovScale
                                    / (3.0 + length(du_Pw));
                            du_roff *= clamp(du_t, 0.0, 1.0);
                            vec2 du_ruv = du_suv + du_roff;
                            // Validity: the geometry at the destination must be BEHIND the
                            // surface — else a foreground object bleeds into the water.
                            float du_rd = texture(du_OpaqueDepth, du_ruv).r;
                            if (du_viewPos(du_ruv, du_rd).z > du_Pw.z) {
                                du_ruv = du_suv;
                            }
                            vec3 du_behind = texture(du_OpaqueColor, du_ruv).rgb;
                            // Reference-mechanism composition (replaces Beer-Lambert + additive
                            // scatter, which could only produce black depths or neon veils —
                            // nothing lights an absorption term in a vanilla-lit scene):
                            //   1. Translucency is a depth-driven BLEND WEIGHT ramping
                            //      shore-floor -> deep-max; the behind-scene always keeps the
                            //      remainder, so silhouettes read at every depth.
                            //   2. The behind-scene takes a LUMINANCE-PRESERVING biome chroma
                            //      filter (max-normalized): it colours what you see through the
                            //      water, never darkens it.
                            //   3. The deep-water body colour is the lit sprite average itself
                            //      (lightmap + biome already inside), lifted by du_ScatterBright.
                            // Absorption slider now drives the blend RATE via the sigma sum.
                            float du_k = (du_Sigma.r + du_Sigma.g + du_Sigma.b) * 0.55;
                            // Mostly-VERTICAL depth drives the opacity ramp: the raw slant path
                            // makes a 3-block shelf viewed at grazing distance read 20+ blocks,
                            // so every far shallow saturated to Alpha max. Shallow stays visibly
                            // shallow at any view angle; grazing water gets its opacity from
                            // fresnel reflection instead.
                            float du_td = mix(du_t, du_dy, 0.6);
                            float du_wfog = 1.0 - exp(-du_k * du_td);
                            // Counter vanilla's underwater skylight falloff on the seen-through
                            // scene (submerged blocks/entities render darker per block of depth;
                            // unlifted they read "blacked out" through clear water). Noise-floor
                            // gate: the snapshot is RGBA8, and near-black texels (1-3/255) carry
                            // quantization garbage in their hue — amplifying them painted red
                            // block-sized patches. Below the floor there is nothing to recover.
                            float du_bfl = smoothstep(0.015, 0.06,
                                    max(du_behind.r, max(du_behind.g, du_behind.b)));
                            du_behind *= min(1.0 + du_BehindLift * du_dy * du_bfl, 3.0);
                            // The seen-through scene stays UNTINTED (reference mechanism): all
                            // biome colour/darkening lives in the water layer itself — tinting
                            // the behind-scene double-applies the colour, and a max-normalized
                            // chroma can only remove light, which read as murk.
                            // Shallow water colour gets a pop boost that fades with depth
                            // (reference's cave/shallow brightener), so shore water reads as
                            // bright turquoise rather than the dim sprite average.
                            // Depth-graded body colour: bright pop at the shore, settling to a
                            // DARKER rich tone at depth (reference look: deep water is a deep
                            // blue, not a bright veil — a bright deep colour at high opacity
                            // reads as milk over the seabed).
                            // Chroma-only sqrt lightening (reference mechanism: their biome water
                            // colour is sqrt-lifted before use, so navy-biome water still renders
                            // LIGHT). Applied to the hue only — the lightmap luminance (du_wl)
                            // passes through, so night/cave water still darkens.
                            float du_wl = max(du_flatAlb.r, max(du_flatAlb.g, du_flatAlb.b));
                            vec3 du_wch = sqrt(du_flatAlb / max(du_wl, 1.0e-3));
                            vec3 du_wcol = min(du_wch * du_wl * du_ScatterBright
                                    * mix(2.0, 0.6, du_wfog), vec3(1.0));
                            // Per-pixel gamma jitter (reference mechanism): color^(1 +/- noise)
                            // breaks the flat single-hue field into slow drifting tonal patches
                            // without touching luminance range ends (1^x = 1, dark stays dark).
                            float du_cn = texture(du_NoisePack,
                                    du_WaveBaseXZ * 0.021 + du_Time * 0.0011).g;
                            du_wcol = pow(du_wcol, vec3(1.0 + (du_cn - 0.5) * 0.45));
                            float du_aw = mix(du_AlphaMin, du_AlphaMax, du_wfog);
                            // Grazing water goes opaque (and the planar/SSR blend covers it with
                            // reflection): fresnel^4 opacity override — the distant-water sheen.
                            // GEOMETRIC (flat-up) incidence, not the wave-perturbed normal: the
                            // detail normals inflate the term at mid view angles and turned
                            // whole mid-distance regions opaque.
                            float du_NoVg = clamp(dot(du_up, du_V), 0.0, 1.0);
                            du_aw = mix(du_aw, 1.0, pow(1.0 - du_NoVg, 4.0));
                            du_col = mix(du_behind, du_wcol, du_aw);
                            du_alpha = 1.0;
                        }
                        // World-anchored slowly-scrolling noise breaks the constant-width band —
                        // a uniform foam edge reads as a decal outline, not foam.
                        float du_fn = texture(du_NoisePack, du_WaveBaseXZ * 0.15 + du_Time * 0.002).r;
                        float du_fw = du_FoamWidth * (0.5 + 1.0 * du_fn);
                        float du_foam = smoothstep(du_fw, 0.0, du_dy);
                        du_col = mix(du_col, du_FoamColor, du_foam);
                        du_alpha = max(du_alpha, du_foam);
                        // GGX sun specular (D*F/(4*NoV), Smith G ~= 1 at this roughness): the
                        // long GGX tail scatters glitter across the wave field where a Phong
                        // lobe gives one tight spot. Evaluated against a COARSER normal (detail
                        // slope at 40%) — full high-frequency normals are the worst specular-
                        // aliasing case; the detail normal's own distance taper relaxes it
                        // further toward the geometric wave normal far out.
                        vec3 du_gWorld = normalize(du_waveWorld
                                + vec3(du_rippleN.x, 0.0, du_rippleN.z) * 0.4);
                        vec3 du_gN = normalize(du_NormalToView * du_gWorld);
                        vec3 du_H = normalize(du_V + du_SunDirVS);
                        float du_NoH = clamp(dot(du_gN, du_H), 0.0, 1.0);
                        float du_gNoV = clamp(dot(du_gN, du_V), 0.0, 1.0);
                        float du_a2 = du_Roughness * du_Roughness;
                        du_a2 *= du_a2;
                        float du_dd = du_NoH * du_NoH * (du_a2 - 1.0) + 1.0;
                        float du_D = du_a2 / max(3.14159265 * du_dd * du_dd, 1.0e-6);
                        float du_glint = min(du_D * du_fres / max(4.0 * du_gNoV, 0.05), 4.0)
                                * clamp(dot(du_gN, du_SunDirVS), 0.0, 1.0);
                        du_col += vec3(du_glint);
                        // Planar reflection: exact mirror sample, wave-normal UV distort, fresnel blend.
                        // Alpha 0 (no mirrored geometry) leaves the shaded surface = graceful sky-less miss.
                        // Planar only where the mirror math holds: horizontal surface near the plane.
                        // Waterfalls / elevated lakes fall through to the SSR path below.
                        bool du_planarHere = du_PlanarEnabled > 0.5 && du_waveWorld.y > 0.4
                                && abs(d_WorldPos.y - du_PlanarPlaneRel) < 2.0;
                        if (du_planarHere) {
                            vec2 du_puv = du_planarUv(du_suv, d_WorldPos.y, du_Pw.z)
                                    + du_worldN.xz * du_PlanarDistort;
                            vec4 du_prefl = texture(du_PlanarTex, clamp(du_puv, 0.0, 1.0));
                            // Sky fills the misses: full fresnel blend everywhere, geometry where
                            // the mirror render has it, gradient sky elsewhere.
                            vec3 du_reflC = mix(du_planarSky(-du_V, du_NormalToView), du_prefl.rgb, du_prefl.a);
                            // Foam is a rough diffuse scatterer — it kills the mirror term.
                            du_col = mix(du_col, du_reflC,
                                    clamp(du_fres * du_PlanarStrength, 0.0, 1.0) * (1.0 - du_foam));
                        }
                        // Back-facing wave fragment (Gerstner crest above the eye while the fluid-block
                        // check still says "above water"): the through-water alpha/glint math is invalid
                        // there and reads glass-clear at the waterline. Hold the surface opaque instead.
                        if (dot(du_N, du_V) <= 0.0) {
                            du_alpha = du_AlphaMax;
                        }
                        fragColor = vec4(du_col, du_alpha);
                        // SSR routing: stash the surface normal (view-space, octahedral), fresnel, and the
                        // water surface window depth for the composite-stage SSR raymarch. a>0 = the mask.
                        // Front-facing only: a back-facing normal makes reflect() point down into the
                        // seabed and SSR mirrors the terrain onto the wave.
                        // Gbuf mask written even where planar handles the reflection (fresnel 0 =
                        // SSR adds nothing): the TAA resolve keys its history damp off this mask,
                        // and losing it gave translucent surfaces the through-surface motion smear
                        // (snowflakes/entities in front of or behind ice).
                        if (du_SsrEnabled > 0.5 && dot(du_N, du_V) > 0.0) {
                            du_WaterGbuf = vec4(du_octEncode(du_N),
                                    du_planarHere ? 0.0 : du_fres * (1.0 - du_foam), gl_FragCoord.z);
                        }
                    } else {
                        // Underwater: surface seen FROM BELOW. No through-water depth path (invalid here), no
                        // shoreline foam, no top-side sun glint. Horizon-independent — depends only on the
                        // wave normal vs. view dir, so it shades consistently above/below the eye-height line.
                        // Inverted fresnel behaviour: near-normal (looking up) transmits; grazing -> total
                        // internal reflection (opaque, mirror-like toward the dark underwater tint).
                        float du_tir = clamp(pow(1.0 - du_NoV, du_UnderFresnelPow), 0.0, 1.0);
                        vec3 du_col = mix(du_flatAlb * du_ShallowColor, du_UnderColor, du_tir);
                        float du_alpha = mix(du_UnderAlphaMin, du_UnderAlphaMax, du_tir);
                        fragColor = vec4(du_col, du_alpha);
                    }
                    // Shadow LAST: darkens base + reflections + glint alike (ICE_BODY parity).
                    fragColor.rgb *= du_wShadowMul;
                    // DEBUG probe: solid magenta proves this material branch executed for the
                    // fragment. Not magenta while the checkbox is on = the branch is inert
                    // (du_WaterEnabled gate / depth snapshot / sprite UV bounds), and no
                    // shading work inside it can ever show.
                    if (du_WaterProbe > 0.5) {
                        fragColor = vec4(1.0, 0.0, 1.0, 1.0);
                    }
                }
            """;

    /**
     * Global-scope GLSL appended into the terrain <b>vertex</b> shader after {@code out vec2 v_TexCoord;}:
     * the {@code du_WaveNormal} varying, the wave uniforms, and a Gerstner (trochoidal) wave sum with its
     * analytic surface normal.
     */
    @Unique
    private static final String WATER_VTX_GLOBALS = """

            // === Dragon Universe Stage 2 ambient waves (Gerstner; clean-room) ===
            out vec3 du_WaveNormal;
            // Undisplaced (parametric) world xz — the fsh evaluates wave + detail normals here,
            // not at the displaced d_WorldPos: the horizontal Q displacement sums to ~0.3 blocks
            // against a shortest wavelength of ~1.4, up to ~78 deg of phase error that
            // misregisters fine crests against the geometry (Lagrangian surface: detail rides
            // the wave, it doesn't sit in a fixed grid the wave slides through).
            out vec2 du_WaveBaseXZ;
            uniform vec4 du_WaterStillUV;
            uniform vec4 du_WaterFlowUV;
            // Also declared in the fsh; bound program-wide. Gates displacement OUT of the
            // shadow/colored occluder map draws (see the displace inject).
            uniform float du_ShadowPass;
            uniform vec2 du_CamPos;
            uniform float du_Time;
            uniform float du_WaveEnabled;
            uniform float du_WaveAmplitude;
            uniform float du_WaveLength;
            uniform float du_WaveSpeed;
            uniform float du_WaveSteepness;
            uniform sampler2D du_RippleField;
            uniform float du_RippleEnabled;
            uniform float du_RippleExtent;
            uniform float du_RippleDisplaceScale;
            uniform vec2 du_RippleSubTexel;
            bool du_inUV(vec2 uv, vec4 b) { return all(greaterThanEqual(uv, b.xy)) && all(lessThanEqual(uv, b.zw)); }
            vec3 du_gerstner(vec2 p, float t, out vec3 nrm) {
                // 8-wave bank (was 4): a 4-component spectrum's interference pattern recurs
                // and the same crest arrangement marches past repeatedly; 8 waves with spread
                // directions and near-irrational length ratios push the recurrence out beyond
                // notice. Amp scales normalized so the summed amplitude matches the old bank
                // (~2.05x) and the waveAmplitude slider keeps its meaning. KEEP IN SYNC with
                // fsh du_waveNrm and CPU waveHeightAt.
                vec2 dirs[8] = vec2[8](
                    normalize(vec2(1.0, 0.30)),
                    normalize(vec2(-0.70, 0.70)),
                    normalize(vec2(0.20, -1.00)),
                    normalize(vec2(-0.90, -0.40)),
                    normalize(vec2(0.55, 0.83)),
                    normalize(vec2(-0.25, -0.95)),
                    normalize(vec2(0.95, -0.35)),
                    normalize(vec2(-0.99, 0.15))
                );
                float lenScale[8] = float[8](1.0, 0.62, 0.38, 0.23, 0.81, 0.49, 0.29, 0.17);
                float ampScale[8] = float[8](0.59, 0.32, 0.19, 0.11, 0.42, 0.25, 0.15, 0.09);
                // Deep-water dispersion: omega = speed * sqrt(g*k), g in blocks/tick^2
                // (9.8 m/s^2 / 400 = 0.0245; du_Time is ticks). Long waves outrun chop —
                // without this every octave translates at the same speed and the whole
                // train slides as one rigid texture. Per-octave phase offsets stop the
                // octaves re-aligning into a repeating super-crest.
                const float DU_G = 0.0245;
                const float wavePhase[8] = float[8](0.0, 1.7, 3.9, 5.3, 0.9, 2.6, 4.6, 5.9);
                vec3 disp = vec3(0.0);
                float nx = 0.0;
                float ny = 1.0;
                float nz = 0.0;
                for (int i = 0; i < 8; i++) {
                    vec2 D = dirs[i];
                    float L = max(du_WaveLength * lenScale[i], 0.001);
                    float A = du_WaveAmplitude * ampScale[i];
                    float w = 6.28318530718 / L;
                    float phi = du_WaveSpeed * sqrt(DU_G * w);
                    float Q = du_WaveSteepness / max(w * A * 8.0, 0.001);
                    float ph = w * dot(D, p) + phi * t + wavePhase[i];
                    float S = sin(ph);
                    float C = cos(ph);
                    float WA = w * A;
                    disp.x += Q * A * D.x * C;
                    disp.z += Q * A * D.y * C;
                    disp.y += A * S;
                    nx += -D.x * WA * C;
                    nz += -D.y * WA * C;
                    ny += -Q * WA * S;
                }
                nrm = normalize(vec3(nx, ny, nz));
                return disp;
            }
            """;

    /**
     * Statements appended inside the vertex {@code main()} right after {@code vec3 position = ...} (and
     * before the normals inject's {@code d_WorldPos = position;}, so both d_WorldPos and gl_Position use the
     * displaced position). Water verts only (atlas-UV gated); non-water verts get a flat up wave normal.
     */
    private static final String WATER_VTX_DISPLACE = """

                du_WaveNormal = vec3(0.0, 1.0, 0.0);
                du_WaveBaseXZ = position.xz + du_CamPos;   // BEFORE displacement; set for every vert
                bool du_isWaterVert = du_inUV(_vert_tex_diffuse_coord, du_WaterStillUV) || du_inUV(_vert_tex_diffuse_coord, du_WaterFlowUV);
                if (du_isWaterVert) {
                    if (du_WaveEnabled > 0.5) {
                        vec3 du_wnrm;
                        // position is CAMERA-RELATIVE (Sodium); add the camera's world xz so the wave
                        // phase is anchored to the world, not the viewer (else the pattern follows the camera).
                        vec3 du_disp = du_gerstner(position.xz + du_CamPos, du_Time, du_wnrm);
                        position += du_disp;
                        du_WaveNormal = du_wnrm;
                    }
                    // Stage 3/4 ripple sim: displace the surface by the simulated height so wakes/charge
                    // rings physically deform the water (the fsh adds the matching per-fragment normal).
                    if (du_RippleEnabled > 0.5) {
                        vec2 du_rfUV = position.xz / du_RippleExtent + 0.5 + du_RippleSubTexel;
                        if (du_rfUV.x > 0.0 && du_rfUV.x < 1.0 && du_rfUV.y > 0.0 && du_rfUV.y < 1.0) {
                            position.y += clamp(texture(du_RippleField, du_rfUV).r * du_RippleDisplaceScale, -1.0, 1.0);
                        }
                    }
                }""";

    /**
     * P2-8 wavy foliage, vertex globals: the sway-weight mask (atlas UV space, built by
     * {@code DUFoliage}) and the wind uniforms. One texture fetch per vertex classifies foliage —
     * no sprite loops, no block IDs. The wind is a cheap two-octave directionless sine field,
     * world-anchored like the water waves.
     */
    @Unique
    private static final String FOLIAGE_VTX_GLOBALS = """

            // === Dragon Universe P2-8 wavy foliage ===
            uniform sampler2D du_FoliageMask;
            uniform float du_FoliageEnabled;
            uniform float du_FolTime;
            uniform vec2 du_FolCam;
            uniform float du_FolStrength;
            uniform float du_FolSpeed;
            """;

    /**
     * Foliage displacement statements (after the position decl, before the normals inject's
     * {@code d_WorldPos = position;} — see the water displace ordering note). The mask fetch
     * returns the baked sway weight (0 = not foliage), so non-foliage vertices cost one fetch
     * and one branch.
     */
    @Unique
    private static final String FOLIAGE_VTX_DISPLACE = """

                if (du_FoliageEnabled > 0.5) {
                    float du_folW = texture(du_FoliageMask, _vert_tex_diffuse_coord).r;
                    if (du_folW > 0.01) {
                        vec2 du_fp = position.xz + du_FolCam;
                        float du_ft = du_FolTime * du_FolSpeed;
                        float du_fph = dot(du_fp, vec2(0.31, 0.47));
                        vec2 du_fsw = vec2(
                            sin(du_ft * 0.9 + du_fph) + 0.5 * sin(du_ft * 2.3 + du_fp.y * 1.3 + position.y * 0.7),
                            cos(du_ft * 1.1 + du_fph * 1.2) + 0.5 * sin(du_ft * 2.7 + du_fp.x * 1.1)
                        );
                        float du_famp = du_FolStrength * du_folW;
                        position.xz += du_fsw * du_famp;
                        position.y += 0.2 * du_famp * sin(du_ft * 1.7 + du_fph * 2.0);
                    }
                }""";

    /**
     * Path B material system, fragment globals: the material-class atlas (R8, block-atlas UV space,
     * built by {@code DUMaterialAtlas}) + the ice-absorption knobs. One NEAREST fetch classifies a
     * fragment — replaces sprite-UV-bounds loops. IDs match the {@code DUMaterialAtlas.MAT_*} constants.
     */
    @Unique
    private static final String MATERIAL_GLOBALS = """

            // === Dragon Universe material-class atlas (Path B) ===
            uniform sampler2D du_MaterialAtlas;
            uniform float du_MatEnabled;
            uniform float du_IceFogDensity;
            uniform float du_IceAlphaMin;
            uniform float du_IceAlphaMax;
            uniform vec3 du_IceDeepColor;
            uniform float du_IceReflectivity;
            // Planar reflection (P2): mirrored-camera render, sampled at screen UV. The virtual image
            // projects to the same pixel as the surface point covering it, so a direct screen-UV fetch
            // is the correct planar lookup; waves just perturb the UV. Alpha 0 = no geometry there.
            uniform sampler2D du_PlanarTex;
            uniform float du_PlanarEnabled;
            uniform float du_PlanarDistort;
            uniform float du_PlanarStrength;
            uniform float du_PlanarPlaneRel;   // planeY - camY (camera-relative plane height)
            // P3 sky-in-reflection: texels with alpha 0 (no mirrored geometry) resolve to a
            // horizon->zenith gradient by the reflected ray's world elevation (SSR's fallback
            // colors, bound by DUPlanarReflection). viewDir = camera->surface in VIEW space; the
            // mirror across the horizontal plane just negates world Y.
            uniform vec3 du_PlanarSkyZenith;
            uniform vec3 du_PlanarSkyHorizon;
            // du_WaveAmplitude is declared in WATER_GLOBALS, which is prepended ahead of this
            // block in the same fsh (and whose install is gated on the same fog anchor).
            // Draw-time sun shadows for ice faces (composite-side shadowing of translucents is
            // data-starved and zebra'd; here the TRUE face normal + the exact camera-relative
            // position the map was drawn in + self-depth from the ice-depth producer all exist).
            uniform sampler2D du_SunShadowMap;
            uniform mat4 du_SunVP;
            uniform float du_SunShadowOn;
            uniform float du_SunMapWarp;
            uniform vec3 du_SunDirW;
            uniform vec3 du_SunTint;
            uniform float du_SunStr;
            uniform float du_SunGate;
            uniform float du_SunTexelW;
            uniform float du_SunPcfRadius;
            // Spatial widen (×) for the DRAW-TIME kernels only — composite softness is TAA-based
            // and the water-mask history damp keeps it from converging on ice/water.
            uniform float du_SunDrawSoftScale;
            // Stage D colored shadows on the draw-time path: the composite returns identity on
            // covered pixels before its colored sample, so ice/water sample the occluder maps here.
            uniform sampler2D du_ColoredDepthMap;
            uniform sampler2D du_ColoredTintMap;
            // The VP the colored maps were DRAWN with (camera-shift-adjusted): the maps render at
            // translucent TAIL, one frame before this draw reads them — projecting with this frame's
            // du_SunVP missed by the camera delta (the colored tint jitter).
            uniform mat4 du_ColoredVP;
            uniform float du_ColoredOn;
            uniform float du_ColoredStr;
            uniform float du_ColoredTaps;
            uniform float du_ColoredRadius;
            // Full light depth range (world blocks). ALL depth biases here are world-block constants
            // divided by this — normalized constants silently rescaled with coverage and put 1-block
            // casters inside the bias (lit rims, flickering thin-ice self-shadow).
            uniform float du_SunDepthRange;
            // Entity/player shadow map (P2-4): separate UNWARPED map with its own tightened VP,
            // so held items and mobs cast onto vertical ice faces the composite receiver skips.
            uniform sampler2D du_SunEntityMap;
            uniform mat4 du_SunEntityVP;
            uniform float du_SunEntityOn;
            uniform float du_SunEntityTexelW;
            // 1 only during the translucent layer, re-bound EVERY pass begin. Packed/blue ice is
            // OPAQUE but still matId 2; the composite receiver already shadows it correctly, and
            // the per-frame sun uniforms above are only fresh for the translucent pass.
            uniform float du_TranslucentPass;
            // Shadow-map draw flag + camera-relative sea level: underwater foliage (kelp/seagrass)
            // is discarded from the map so the receiver's covered margin can be sub-block.
            uniform float du_ShadowMapDraw;
            uniform float du_ShadowSeaRel;
            vec3 du_planarSky(vec3 viewDirVS, mat3 normalToView) {
                vec3 wd = transpose(normalToView) * viewDirVS;
                return mix(du_PlanarSkyHorizon, du_PlanarSkyZenith, clamp(-wd.y, 0.0, 1.0));
            }
            // Height correction: the FBO was mirrored across ONE plane, but ice tops (y+0.0) and water
            // surfaces (y-0.11) sit at different heights. A surface dh above the plane needs its sample
            // shifted down by P11*dh/|viewZ| in UV (virtual image offset 2*dh world -> ndc/2), else the
            // reflection detaches from the surface at grazing (the "sandwich gap"). P11 = 1/invProj[1][1].
            vec2 du_planarUv(vec2 suv, float surfRelY, float viewZ) {
                float du_dh = surfRelY - du_PlanarPlaneRel;
                return clamp(vec2(suv.x,
                        suv.y - du_dh * (1.0 / du_InvProj[1][1]) / max(-viewZ, 0.001)), 0.0, 1.0);
            }
            float du_matId(vec2 uv) {
                return du_MatEnabled > 0.5 ? floor(texture(du_MaterialAtlas, uv).r * 255.0 + 0.5) : 0.0;
            }
            """;

    /**
     * Ice absorption (retires the ice-glass-clear bug): translucent ice fragments get a through-ice
     * depth fog + alpha floor from the same opaque-depth snapshot water uses, so a frozen lake reads
     * frosty instead of showing the bare seabed. Injected BEFORE the water body on the same fog
     * anchor (so it lands ahead of the water if-chain; water sprites never match MAT_ICE, no overlap).
     * Rides the water infra: du_OpaqueDepth/du_viewPos exist only when the water inject succeeded.
     */
    @Unique
    private static final String ICE_BODY = """

                // Sun's-eye map draws: drop underwater foliage (kelp/seagrass tips sit fractionally
                // below the surface = permanently borderline compares that banded the whole water
                // region and forced a 2-block receiver margin). Trade: seabed kelp shadows are gone;
                // ponytail: whole-column discard below sea level, split per-dimension if custom
                // dims ever put foliage under a different sea plane.
                if (du_ShadowMapDraw > 0.5 && du_MatEnabled > 0.5 && du_matId(v_TexCoord) == 5.0
                        && d_WorldPos.y < du_ShadowSeaRel) {
                    discard;
                }
                if (du_ShadowPass < 0.5 && du_WaterEnabled > 0.5 && du_matId(v_TexCoord) == 2.0) {
                    vec2 du_iuv = gl_FragCoord.xy / vec2(textureSize(du_OpaqueDepth, 0));
                    vec3 du_Pi = du_viewPos(du_iuv, gl_FragCoord.z);
                    vec3 du_PoI = du_viewPos(du_iuv, texture(du_OpaqueDepth, du_iuv).r);
                    float du_ti = max(0.0, length(du_PoI - du_Pi));
                    float du_ifog = 1.0 - exp(-du_IceFogDensity * du_ti);
                    // Waterline fade: the Gerstner-displaced water sheet cuts through VERTICAL ice
                    // faces in the wave band, and the depth test flips per-pixel (translucent vs
                    // translucent zebra). The fight is invisible when both sides shade alike — fade
                    // the ice branch's contrast to zero there. Horizontal faces (frozen-lake tops,
                    // 0.11 above the plane) never fight and keep the full look.
                    vec3 du_iceNw = normalize(cross(dFdx(d_WorldPos), dFdy(d_WorldPos)));
                    float du_iceFade = du_iceNw.y > 0.7 ? 1.0
                            : smoothstep(0.15, du_WaveAmplitude + 0.35,
                                    abs(d_WorldPos.y - du_PlanarPlaneRel));
                    fragColor = vec4(mix(fragColor.rgb, du_IceDeepColor, du_ifog * du_iceFade),
                            mix(fragColor.a,
                                clamp(max(fragColor.a, du_ifog + du_IceAlphaMin), 0.0, du_IceAlphaMax),
                                du_iceFade));
                    // Draw-time sun shadow (exact-space compare, anchored by the ice-depth producer's
                    // self-depth). ALL faces now: the composite receiver's covered path is retired
                    // (its grazing depth reconstruction was the shore-gap root cause), so ice tops
                    // are draw-time too — each pixel still shadowed exactly once. Factor computed
                    // here, MULTIPLIED AT THE END of the ice branch (after reflections) so shadowed
                    // ice darkens its reflections too.
                    vec3 du_iceShadowMul = vec3(1.0);
                    if (du_SunShadowOn > 0.5 && du_TranslucentPass > 0.5) {
                        {
                            vec4 du_slc = du_SunVP * vec4(d_WorldPos + du_iceNw * du_SunTexelW * 2.0, 1.0);
                            vec3 du_sndc = du_slc.xyz / du_slc.w;
                            if (du_SunMapWarp > 0.0) {
                                du_sndc.xy /= length(du_sndc.xy) * du_SunMapWarp + (1.0 - du_SunMapWarp);
                            }
                            vec2 du_ssuv = du_sndc.xy * 0.5 + 0.5;
                            float du_sref = du_sndc.z * 0.5 + 0.5 - 0.15 / du_SunDepthRange;
                            if (all(greaterThanEqual(du_ssuv, vec2(0.0))) && all(lessThanEqual(du_ssuv, vec2(1.0)))
                                    && du_sref <= 1.0) {
                                // Vogel spiral + IGN rotation, spatially WIDER than the composite
                                // (radius × du_SunDrawSoftScale, 24 taps): composite softness is
                                // TAA-accumulated, but the resolve damps history on water-mask
                                // pixels (ice writes the mask too), so the dithered kernel never
                                // converges here — single-frame softness instead.
                                vec2 du_stex = 1.0 / vec2(textureSize(du_SunShadowMap, 0));
                                float du_srot = fract(52.9829189 * fract(dot(gl_FragCoord.xy,
                                        vec2(0.06711056, 0.00583715)))) * 6.2831853;
                                float du_ssh = 0.0;
                                for (int du_si = 0; du_si < 24; du_si++) {
                                    float du_sfi = float(du_si) + 0.5;
                                    vec2 du_soff = vec2(cos(du_sfi * 2.39996323 + du_srot),
                                                        sin(du_sfi * 2.39996323 + du_srot))
                                            * (sqrt(du_sfi / 24.0) * du_SunPcfRadius * du_SunDrawSoftScale)
                                            * du_stex;
                                    du_ssh += (du_sref <= texture(du_SunShadowMap, du_ssuv + du_soff).r)
                                            ? 0.0 : 1.0;
                                }
                                // Map-edge fade (matches the composite's 6% ramp) so casters/receivers
                                // crossing the coverage boundary fade instead of popping.
                                float du_sedge = min(min(du_ssuv.x, 1.0 - du_ssuv.x),
                                                     min(du_ssuv.y, 1.0 - du_ssuv.y));
                                // Horizon fade only, no N·L gate — back-faces self-shadow via their
                                // own map depth (matches the composite receiver's policy).
                                // (2/24 keeps the shipped 2x ice-side density of the old 16-tap 0.125.)
                                du_iceShadowMul = mix(vec3(1.0), du_SunTint,
                                        du_ssh * (2.0 / 24.0) * du_SunGate * du_SunStr
                                        * smoothstep(0.0, 0.06, du_sedge));
                                // Stage D colored tint (draw-time) — see the WATER_BODY twin:
                                // projected through du_ColoredVP (the one-frame-old map's own VP).
                                if (du_ColoredOn > 0.5) {
                                    vec4 du_sclc = du_ColoredVP
                                            * vec4(d_WorldPos + du_iceNw * du_SunTexelW * 2.0, 1.0);
                                    vec3 du_scnd = du_sclc.xyz / du_sclc.w;
                                    if (du_SunMapWarp > 0.0) {
                                        du_scnd.xy /= length(du_scnd.xy) * du_SunMapWarp + (1.0 - du_SunMapWarp);
                                    }
                                    vec2 du_scsuv = du_scnd.xy * 0.5 + 0.5;
                                    float du_scref = du_scnd.z * 0.5 + 0.5 - 0.15 / du_SunDepthRange;
                                    if (all(greaterThanEqual(du_scsuv, vec2(0.0)))
                                            && all(lessThanEqual(du_scsuv, vec2(1.0))) && du_scref <= 1.0) {
                                        int du_sct = int(max(1.0, du_ColoredTaps));
                                        float du_scf = 0.0;
                                        for (int du_sc = 0; du_sc < du_sct; du_sc++) {
                                            float du_sci = float(du_sc) + 0.5;
                                            vec2 du_sco = vec2(cos(du_sci * 2.39996323),
                                                               sin(du_sci * 2.39996323))
                                                    * (sqrt(du_sci / float(du_sct)) * du_ColoredRadius)
                                                    * du_stex;
                                            du_scf += (du_scref <= texture(du_ColoredDepthMap, du_scsuv + du_sco).r)
                                                    ? 0.0 : 1.0;
                                        }
                                        vec4 du_sctint = texture(du_ColoredTintMap, du_scsuv);
                                        float du_scamt = (du_scf / float(du_sct)) * du_sctint.a * du_ColoredStr
                                                * du_SunGate * smoothstep(0.0, 0.06, du_sedge);
                                        du_iceShadowMul *= mix(vec3(1.0), du_sctint.rgb, du_scamt);
                                    }
                                }
                            }
                        }
                        // Entity/player map: unwarped, own VP. min() with the terrain factor so
                        // overlap doesn't double-darken.
                        if (du_SunEntityOn > 0.5) {
                            vec4 du_elc = du_SunEntityVP
                                    * vec4(d_WorldPos + du_iceNw * du_SunEntityTexelW * 2.0, 1.0);
                            vec3 du_endc = du_elc.xyz / du_elc.w;
                            vec2 du_esuv = du_endc.xy * 0.5 + 0.5;
                            float du_eref = du_endc.z * 0.5 + 0.5 - 0.15 / du_SunDepthRange;
                            if (all(greaterThanEqual(du_esuv, vec2(0.0)))
                                    && all(lessThanEqual(du_esuv, vec2(1.0))) && du_eref <= 1.0) {
                                // 8-tap Vogel PCF (mirrors the composite's entity block) at the
                                // widened draw-time radius — a single binary tap read as a blocky
                                // 1:1 silhouette on ice while land got the filtered edge.
                                vec2 du_eetex = 1.0 / vec2(textureSize(du_SunEntityMap, 0));
                                float du_eerot = fract(52.9829189 * fract(dot(gl_FragCoord.xy,
                                        vec2(0.06711056, 0.00583715)))) * 6.2831853;
                                float du_esh = 0.0;
                                for (int du_ee = 0; du_ee < 8; du_ee++) {
                                    float du_eei = float(du_ee) + 0.5;
                                    vec2 du_eeo = vec2(cos(du_eei * 2.39996323 + du_eerot),
                                                       sin(du_eei * 2.39996323 + du_eerot))
                                            * (sqrt(du_eei / 8.0) * du_SunPcfRadius * du_SunDrawSoftScale)
                                            * du_eetex;
                                    du_esh += (du_eref <= texture(du_SunEntityMap, du_esuv + du_eeo).r)
                                            ? 0.0 : 1.0;
                                }
                                du_iceShadowMul = min(du_iceShadowMul, mix(vec3(1.0), du_SunTint,
                                        du_esh * 0.125 * du_SunGate * du_SunStr));
                            }
                        }
                    }
                    // Ice reflections (P1-2b): planar sample when the mirror pass ran (exact, ghost-free),
                    // else SSR G-buffer stash. Face normal recomputed from d_WorldPos (attachment-1
                    // normal isn't readable here); front-face gate mirrors the water write. Ice F0 ~0.02
                    // (IOR 1.31); du_IceReflectivity scales the fresnel either way.
                    if (du_PlanarEnabled > 0.5 || du_SsrEnabled > 0.5) {
                        vec3 du_iceN = normalize(du_NormalToView * du_iceNw);
                        vec3 du_iceV = normalize(-du_Pi);
                        float du_iNoV = dot(du_iceN, du_iceV);
                        if (du_iNoV > 0.0) {
                            float du_ifres = clamp((0.02 + 0.98 * pow(1.0 - du_iNoV, 5.0)) * du_IceReflectivity, 0.0, 1.0)
                                    * du_iceFade;
                            // Planar only on horizontal ice AT the plane (a frozen lake top). The
                            // height correction fixes alignment, not content — anything raised is
                            // mirrored across the wrong plane and reflects things a true mirror at
                            // its own height wouldn't (the night "shadow patch" / phantom edge
                            // reflections). Raised or vertical ice -> SSR fallback.
                            if (du_PlanarEnabled > 0.5 && du_iceNw.y > 0.7
                                    && abs(d_WorldPos.y - du_PlanarPlaneRel) < 0.5) {
                                vec4 du_ipr = texture(du_PlanarTex, du_planarUv(du_iuv, d_WorldPos.y, du_Pi.z));
                                vec3 du_iReflC = mix(du_planarSky(-du_iceV, du_NormalToView), du_ipr.rgb, du_ipr.a);
                                fragColor.rgb = mix(fragColor.rgb, du_iReflC, du_ifres);
                                if (du_SsrEnabled > 0.5) {
                                    // Mask-only write (fresnel 0): keeps the TAA history damp on ice.
                                    du_WaterGbuf = vec4(du_octEncode(du_iceN), 0.0, gl_FragCoord.z);
                                }
                            } else if (du_SsrEnabled > 0.5) {
                                du_WaterGbuf = vec4(du_octEncode(du_iceN), du_ifres, gl_FragCoord.z);
                            }
                        }
                    }
                    // Shadow LAST: darkens base + reflections alike (composite parity with water).
                    fragColor.rgb *= du_iceShadowMul;
                }
            """;

    @Inject(method = "getShaderSource", at = @At("RETURN"), cancellable = true, require = 0)
    private static void elysiumapi$injectNormals(Identifier id, CallbackInfoReturnable<String> cir) {
        String src = cir.getReturnValue();
        if (src == null || id == null || !id.getPath().contains("block_layer_opaque")) {
            return;     // only the terrain block shaders; includes/other shaders pass through untouched
        }
        // Never inject while an Iris pack is active/loading (same hazard as GlDeviceShaderInjectMixin:
        // pack terrain programs may compile through this loader under the same ids). Pack toggled off →
        // Sodium recompiles through here again and the inject lands normally. Uncached poll on purpose.
        if (studio.elysium.api.render.compat.DUIrisCompat.shaderPackActiveNow()) {
            return;
        }

        boolean isVertex = src.contains("gl_Position");
        boolean isFragment = src.contains("out vec4 fragColor");

        if (isVertex) {
            final String declAnchor = "out vec2 v_TexCoord;";
            final String posAnchor = "vec3 position = _vert_position + translation;";
            if (!src.contains(declAnchor) || !src.contains(posAnchor)) {
                DUNormalBuffer.markShaderFailed("vsh anchors missing");
                return;
            }
            String out = src
                    .replace(declAnchor, declAnchor + "\nout vec3 d_WorldPos;")
                    .replace(posAnchor, posAnchor + "\n    d_WorldPos = position;");

            // Emissive weight for the scene-HDR bloom bright-buffer (P2-1): blocklight 15 (an emitter's
            // own faces) lands at lightmap texel u ~0.969, blocklight 14 (a lit neighbor) at ~0.906 — the
            // ramp between them isolates emitter faces. Skylight (v) is ignored, so sunlit albedo never
            // registers. Uses the already-verified anchors, so no extra fail path in the vsh.
            out = out
                    .replace(declAnchor, declAnchor + "\nout float du_EmissiveW;")
                    .replace(posAnchor, posAnchor
                            + "\n    du_EmissiveW = clamp((_vert_tex_light_coord.x - 0.93) / 0.03, 0.0, 1.0);");
            DUEmissiveBuffer.markVshReady();

            // P2-3 shadow distortion warp: during the sun's-eye re-invokes (du_ShadowWarp = bias, bound
            // by DUShadowPass; 0 = inert on normal frames) warp clip xy so near-camera geometry gets more
            // shadow-map texels. Non-linear, so it must live here, not in the light matrix. The receiver
            // (du_shadow_apply) applies the identical warp to its lookup. Technique from Complementary
            // Shaders, adapted via the MIT-licensed mellow lib/shadow_distort.glsl (see NOTICE).
            final String glPosAnchor = "gl_Position = u_ProjectionMatrix * u_ModelViewMatrix * vec4(position, 1.0);";
            if (out.contains(glPosAnchor)) {
                out = out
                        .replace(declAnchor, declAnchor + "\nuniform float du_ShadowWarp;")
                        .replace(glPosAnchor, glPosAnchor + """

    if (du_ShadowWarp > 0.0) {
        vec2 du_sxy = gl_Position.xy / gl_Position.w;
        gl_Position.xy = du_sxy / (length(du_sxy) * du_ShadowWarp + (1.0 - du_ShadowWarp)) * gl_Position.w;
    }""");
                DUShadowData.markWarpReady();
            }
            // No else: a missing anchor just leaves the warp off (runtimeWarpBias stays 0 both sides).

            // Displace water vertices with a Gerstner sum and emit the analytic surface normal
            // (du_WaveNormal) so the fsh lights the displaced geometry. The displacement is
            // injected BETWEEN the position decl and the normals injects `d_WorldPos = position;` (the
            // second replace lands before that line), so d_WorldPos — and gl_Position, computed later from
            // `position` — both pick up the displaced position. Water-vert gated by the same atlas UV.
            out = out
                    .replace(declAnchor, declAnchor + WATER_VTX_GLOBALS)
                    .replace(posAnchor, posAnchor + WATER_VTX_DISPLACE);

            // P2-8 wavy foliage: same anchors, lands closest to the position decl (before the water
            // displace and d_WorldPos), so normals/shadows/gl_Position all see the swayed position.
            out = out
                    .replace(declAnchor, declAnchor + FOLIAGE_VTX_GLOBALS)
                    .replace(posAnchor, posAnchor + FOLIAGE_VTX_DISPLACE);

            cir.setReturnValue(out);
            DUNormalBuffer.markVshReady();
        } else if (isFragment) {
            final String declAnchor = "out vec4 fragColor;";
            final String mainAnchor = "void main() {";
            if (!src.contains(declAnchor) || !src.contains(mainAnchor)) {
                DUNormalBuffer.markShaderFailed("fsh anchors missing");
                return;
            }
            // dFdx/dFdy of the interpolated world position give the exact flat face normal.
            String normalWrite = "\n    d_Normal = vec4(normalize(cross(dFdx(d_WorldPos), dFdy(d_WorldPos))) * ("
                    + NORMAL_SIGN + " * 0.5) + 0.5, 1.0);";
            String out = src
                    .replace(declAnchor, declAnchor + "\nlayout(location = 1) out vec4 d_Normal;\nin vec3 d_WorldPos;")
                    .replace(mainAnchor, mainAnchor + normalWrite);

            // Planar reflection clip: during the mirrored re-invoke (du_ReflPass, bound by
            // DUPlanarReflection at begin TAIL; 0 on normal frames), discard real-world geometry below
            // the mirror plane — after mirroring it would float above the reflected horizon.
            out = out
                    .replace(declAnchor, declAnchor
                            + "\nuniform float du_ReflPass;\nuniform float du_ReflClipRel;")
                    .replace(mainAnchor, mainAnchor
                            + "\n    if (du_ReflPass > 0.5 && d_WorldPos.y < du_ReflClipRel) discard;");

            // Path B material atlas: shared globals for the emissive tag + ice branch below (one
            // program serves all passes, so a single decl covers opaque/cutout/translucent).
            out = out.replace(declAnchor, declAnchor + MATERIAL_GLOBALS);

            // Scene-HDR bloom bright-buffer (P2-1): location=3 (1 = normals above, 2 = du_WaterGbuf below)
            // carries emissive-weighted lit color, HDR-consumed by the bloom prefilter. Zeroed at main head
            // (the attachment is cleared per frame, but every fragment must still write the output);
            // the real write lands after Sodium's final fragColor line, where `color` is the lit albedo.
            // Weight = max(blocklight-15 vertex weight, sprite-UV whitelist match): the light heuristic
            // only catches non-full level-15 emitters (lanterns); torches (14), soul lanterns (10), and
            // full-cube emitters whose faces sample the neighbor's light (glowstone, sea lantern, redstone
            // lamp) are tagged by material via du_EmissiveUV — bounds bound by DUEmissiveBuffer at begin
            // TAIL, count 0 (unbound/atlas not ready) leaves the loop inert.
            final String emissiveFogAnchor =
                    "fragColor = _linearFog(color, v_FragDistance, u_FogColor, u_EnvironmentFog, u_RenderFog, fadeFactor);";
            if (out.contains(emissiveFogAnchor)) {
                out = out
                        .replace(declAnchor, declAnchor
                                + "\nlayout(location = 3) out vec4 du_Bright;\nin float du_EmissiveW;")
                        .replace(mainAnchor, mainAnchor + "\n    du_Bright = vec4(0.0);")
                        .replace(emissiveFogAnchor, emissiveFogAnchor + """

    float du_ew = max(du_EmissiveW, du_matId(v_TexCoord) == 6.0 ? 1.0 : 0.0);
    du_Bright = vec4(color.rgb * du_ew, gl_FragCoord.z);""");
                DUEmissiveBuffer.markFshReady();
            } else {
                DUEmissiveBuffer.markShaderFailed("emissive fog anchor missing");
            }

            // Append depth-aware water shading to the SAME shared terrain fsh. It's gated per-fragment
            // by the water atlas-UV bounds (Sodium has no per-fragment material id) and overrides fragColor
            // only for water; everything else falls through untouched. Reuses the d_WorldPos and is
            // independently fail-soft, a missing fog anchor leaves the normal inject intact and skips water.
            final String waterFogAnchor =
                    "fragColor = _linearFog(color, v_FragDistance, u_FogColor, u_EnvironmentFog, u_RenderFog, fadeFactor);";
            if (out.contains(waterFogAnchor)) {
                out = out
                        .replace(declAnchor, declAnchor + WATER_GLOBALS)
                        // Clear the SSR gbuf for every fragment of the shared program (non-water translucent
                        // pixels then read mask 0); water fragments overwrite it in the body below.
                        .replace(mainAnchor, mainAnchor + "\n    du_WaterGbuf = vec4(0.0);")
                        .replace(waterFogAnchor, waterFogAnchor + WATER_BODY)
                        // Ice absorption: second replace on the SAME anchor lands the ice branch between
                        // the anchor line and WATER_BODY (the anchor text survives the first replace).
                        .replace(waterFogAnchor, waterFogAnchor + ICE_BODY);
                DUWater.markFshReady();
            } else {
                DUWater.markFailed("water fog anchor missing");
            }

            cir.setReturnValue(out);
            DUNormalBuffer.markFshReady();
        }
    }
}
