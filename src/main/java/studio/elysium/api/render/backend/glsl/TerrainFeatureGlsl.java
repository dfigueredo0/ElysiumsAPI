package studio.elysium.api.render.backend.glsl;

/**
 * The terrain feature GLSL, shared by both terrain backends. Moved VERBATIM from
 * {@code SodiumShaderLoaderMixin} (Phase 2 item 3) — these strings are byte-identical to what the
 * Sodium splices always injected, so the Sodium path is provably unchanged.
 *
 * <p><b>Backend-specific identifiers deliberately kept:</b> the bodies reference a few Sodium
 * terrain-shader names — {@code v_TexCoord} (block-atlas UV), {@code v_Color} (vertex color/AO),
 * {@code v_FragDistance} (fog distance), and the {@code _vert_*} attribute names in the vsh
 * displacement blocks. The Sodium backend injects them as-is. The vanilla backend, when it
 * consumes a body, prepends alias defines at inject time (e.g. {@code #define v_TexCoord
 * texCoord0}) instead of editing these strings — one source of truth, glue at the edge.</p>
 */
public final class TerrainFeatureGlsl {

    private TerrainFeatureGlsl() {}

    /**
     * Global-scope GLSL appended after {@code out vec4 fragColor;}: the water uniforms (bound per-frame by
     * {@code DUWater}) plus clean-room helpers — a value-noise height field for the multi-octave ripple
     * normal and a depth -> view-space reconstruction.
     */

    /**
     * P3-1 velocity, vertex globals: previous-frame position support for the motion-vector
     * G-buffer. {@code du_PrevViewProj} is the PREVIOUS frame's {@code proj * viewRotation}
     * (camera-relative to the previous camera, jitter included — the fsh subtracts the jitter
     * delta); {@code du_VelCamDelta} = currentCamPos − prevCamPos rebases current-camera-relative
     * positions into that space. Declared AFTER the foliage/water globals — the prev-position
     * block re-calls {@code du_folSway} and {@code du_gerstner} at the previous frame's times.
     */
    public static final String VELOCITY_VTX_GLOBALS = """

            // === DU P3-1 velocity: previous-frame position for animated terrain ===
            out vec4 du_PrevClip;
            uniform mat4 du_PrevViewProj;
            uniform vec3 du_VelCamDelta;
            uniform float du_VelEnabled;
            uniform float du_TimePrev;      // du_Time bound last frame
            uniform float du_FolTimePrev;   // du_FolTime bound last frame
            """;

    /** Captures the undisplaced vertex position. MUST precede the displacement chain. */
    public static final String VELOCITY_VTX_BASE = """

                vec3 du_VelBase = position;""";

    /**
     * Previous-frame position + prev-clip varying. Placed AFTER the displacement chain;
     * re-applies each displacement at the previous frame's time to the saved base, re-deriving
     * the gates (one extra mask fetch per vertex while velocity is on) so the shared displace
     * blocks stay untouched and backend-portable. Static verts get pure camera motion — exact.
     * Known ceiling: the ripple-sim displacement has no previous-frame state and is excluded
     * from the prev path, so rippled water verts carry a small false velocity (bounded by the
     * ripple amplitude).
     */
    public static final String VELOCITY_VTX_PREV = """

                if (du_VelEnabled > 0.5) {
                    vec3 du_velPrev = du_VelBase;
                    if (du_FoliageEnabled > 0.5) {
                        float du_vfw = texture(du_FoliageMask, _vert_tex_diffuse_coord).r;
                        if (du_vfw > 0.01) {
                            du_velPrev += du_folSway(du_VelBase.xz + du_FolCam, du_VelBase.y, du_FolTimePrev)
                                    * (du_FolStrength * du_vfw);
                        }
                    }
                    if (du_WaveEnabled > 0.5
                            && (du_inUV(_vert_tex_diffuse_coord, du_WaterStillUV)
                                || du_inUV(_vert_tex_diffuse_coord, du_WaterFlowUV))) {
                        vec3 du_vn;
                        du_velPrev += du_gerstner(du_VelBase.xz + du_CamPos, du_TimePrev, du_vn);
                    }
                    du_PrevClip = du_PrevViewProj * vec4(du_velPrev + du_VelCamDelta, 1.0);
                } else {
                    du_PrevClip = vec4(0.0);
                }""";

    /**
     * P3-1 velocity, fragment globals. Output location 4 (0 color, 1 normals, 2 water gbuf,
     * 3 emissive). The attachment is RG16F and cleared to the (2,2) NO-COVERAGE sentinel each
     * frame — a real screen-space motion delta can never reach 2.0 UV, so consumers treat
     * {@code v.x > 1.5} as "no velocity written here" (RG has no alpha to flag with).
     */
    public static final String VELOCITY_FSH_GLOBALS = """

            // === DU P3-1 velocity G-buffer ===
            layout(location = 4) out vec4 du_Velocity;
            in vec4 du_PrevClip;
            uniform float du_VelEnabled;
            uniform vec2 du_VelInvSize;      // 1 / main-target size
            uniform vec2 du_VelJitterDelta;  // (curJitter - prevJitter) in UV units
            """;

    /**
     * The velocity write (end of main): current UV from {@code gl_FragCoord} minus the
     * perspective-divided previous-frame UV, jitter delta removed (both matrices carry their own
     * frame's jitter). {@code w <= 0} = the point was behind the previous camera — leave the
     * no-coverage sentinel.
     */
    public static final String VELOCITY_FSH_WRITE = """

    if (du_VelEnabled > 0.5 && du_PrevClip.w > 1e-6) {
        vec2 du_velPrevUV = (du_PrevClip.xy / du_PrevClip.w) * 0.5 + 0.5;
        du_Velocity = vec4(gl_FragCoord.xy * du_VelInvSize - du_velPrevUV - du_VelJitterDelta, 0.0, 1.0);
    }
""";

    /**
     * The Gerstner wave bank — the SINGLE GLSL evaluation site (P3-1 factoring). Compiled into
     * both terrain stages: the vsh calls {@code du_gerstner} for displacement + analytic normal,
     * the fsh's {@code du_waveNrm} wrapper takes the normal, and the velocity pass re-calls at
     * the previous frame's time. KEEP IN SYNC with the CPU height mirror
     * {@code DUWater.waveHeightAt} ONLY — no other GLSL copy exists.
     */
    public static final String WAVE_BANK = """

            vec3 du_gerstner(vec2 p, float t, out vec3 nrm) {
                // 8-wave bank (was 4): a 4-component spectrum's interference pattern recurs
                // and the same crest arrangement marches past repeatedly; 8 waves with spread
                // directions and near-irrational length ratios push the recurrence out beyond
                // notice. Amp scales normalized so the summed amplitude matches the old bank
                // (~2.05x) and the waveAmplitude slider keeps its meaning. KEEP IN SYNC with
                // the CPU height mirror DUWater.waveHeightAt — the ONLY other evaluation site.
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

    public static final String WATER_GLOBALS = """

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
            """ + WAVE_BANK + """
            // Per-FRAGMENT Gerstner normal: the vsh du_WaveNormal varying interpolates linearly
            // across 1-block quads, and with wavelengths of a few blocks that piecewise-linear
            // normal field shades as BLOCK-GRID FACETS — rows of grid-aligned glints marching to
            // the horizon at grazing sun angles. Thin wrapper over the shared bank (normal term;
            // the displacement adds are dead code the compiler drops), evaluated at the
            // fragment's world xz. The fragment sits at the DISPLACED position (xz shifted by up
            // to Q*A); the small phase error is accepted.
            vec3 du_waveNrm(vec2 p) {
                vec3 du_wbn;
                du_gerstner(p, du_Time, du_wbn);
                return du_wbn;
            }
            // Detail normal from the baked noise pack (du_noise_pack.png, REPEAT LINEAR on its
            // unit): .rg are two independent smooth fBm noises, read directly as the normal's
            // xz slope pair at three wind-scrolled scales. Replaces the old procedural
            // hash-value-noise heightfield + central differences — the hash's fract(p*127.1)
            // lost float precision at world coords in the thousands and decorrelated per pixel
            // (tiling), and cost ~48 hash evals/fragment vs 3 taps here.
            vec3 du_waterNormalWorld(vec2 w, float strength, float dist) {
                // Pack base features span 1/8 tile (256px bake), 0.125 keeps
                // du_NormalScale's feature-size meaning (features ~ 1/du_NormalScale blocks).
                vec2 uv = w * (du_NormalScale * 0.125);
                vec2 drift = du_Time * du_NormalSpeed * vec2(1.0, 0.65) * 0.125;
                // Regional variation: One very-low-frequency tap (~250-block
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
                // reflection own the look. A calm far field hides texture repetition:
                // tiling is most visible compressed at grazing distance, and out there the
                // amplitude is gone.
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
    public static final String WATER_BODY = """

                if (du_ShadowPass > 0.5) {
                    // Ice self-depth mode: only ice-class fragments write (depth-only FBO, color
                    // ignored) — water/glass discard so they never hard-shadow.
                    if (du_ShadowIceDepth > 0.5) {
                        if (!(du_MatEnabled > 0.5 && du_matId(v_TexCoord) == 2.0)) discard;
                        fragColor = vec4(0.0);
                    }
                    else if (du_inUV(v_TexCoord, du_WaterStillUV) || du_inUV(v_TexCoord, du_WaterFlowUV)) {
                        if (du_WaterColoredShadows < 0.5) discard;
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
                    // Geometry-time sun shadow: sample the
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
                        // the SSR strength, so scaling the whole fresnel is the knob
                        // that actually dims the mirror look (glint and the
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
                            // Grazing water goes opaque (and the SSR blend covers it with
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
                        // The TAA resolve keys its history damp off this mask; losing it gave
                        // translucent surfaces the through-surface motion smear
                        // (snowflakes/entities in front of or behind ice).
                        if (du_SsrEnabled > 0.5 && dot(du_N, du_V) > 0.0) {
                            du_WaterGbuf = vec4(du_octEncode(du_N),
                                    du_fres * (1.0 - du_foam), gl_FragCoord.z);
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
    public static final String WATER_VTX_GLOBALS = """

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
            """ + WAVE_BANK;

    /**
     * Statements appended inside the vertex {@code main()} right after {@code vec3 position = ...} (and
     * before the normals inject's {@code d_WorldPos = position;}, so both d_WorldPos and gl_Position use the
     * displaced position). Water verts only (atlas-UV gated); non-water verts get a flat up wave normal.
     */
    public static final String WATER_VTX_DISPLACE = """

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
     * Wavy foliage, vertex globals: the sway-weight mask (atlas UV space, built by
     * {@code DUFoliage}) and the wind uniforms. One texture fetch per vertex classifies foliage —
     * no sprite loops, no block IDs. The wind is a cheap two-octave directionless sine field,
     * world-anchored like the water waves.
     */
    public static final String FOLIAGE_VTX_GLOBALS = """

            // === Dragon Universe P2-8 wavy foliage ===
            uniform sampler2D du_FoliageMask;
            uniform float du_FoliageEnabled;
            uniform float du_FolTime;
            uniform vec2 du_FolCam;
            uniform float du_FolStrength;
            uniform float du_FolSpeed;
            // Sway offset (unscaled; caller multiplies by strength * mask weight). The SINGLE
            // sway evaluation site (P3-1 factoring) — the velocity pass re-calls at the previous
            // frame's phase. posY = pre-displacement vertex height (phase variation up a plant).
            vec3 du_folSway(vec2 fp, float posY, float t) {
                float ft = t * du_FolSpeed;
                float fph = dot(fp, vec2(0.31, 0.47));
                return vec3(
                    sin(ft * 0.9 + fph) + 0.5 * sin(ft * 2.3 + fp.y * 1.3 + posY * 0.7),
                    0.2 * sin(ft * 1.7 + fph * 2.0),
                    cos(ft * 1.1 + fph * 1.2) + 0.5 * sin(ft * 2.7 + fp.x * 1.1));
            }
            """;

    /**
     * Foliage displacement statements (after the position decl, before the normals inject's
     * {@code d_WorldPos = position;} — see the water displace ordering note). The mask fetch
     * returns the baked sway weight (0 = not foliage), so non-foliage vertices cost one fetch
     * and one branch.
     */
    public static final String FOLIAGE_VTX_DISPLACE = """

                if (du_FoliageEnabled > 0.5) {
                    float du_folW = texture(du_FoliageMask, _vert_tex_diffuse_coord).r;
                    if (du_folW > 0.01) {
                        position += du_folSway(position.xz + du_FolCam, position.y, du_FolTime)
                                * (du_FolStrength * du_folW);
                    }
                }""";

    /**
     * Material system, fragment globals: the material-class atlas (R8, block-atlas UV space,
     * built by {@code DUMaterialAtlas}) + the ice-absorption knobs. One NEAREST fetch classifies a
     * fragment — replaces sprite-UV-bounds loops. IDs match the {@code DUMaterialAtlas.MAT_*} constants.
     */
    public static final String MATERIAL_GLOBALS = """

            // === Dragon Universe material-class atlas (Path B) ===
            uniform sampler2D du_MaterialAtlas;
            uniform float du_MatEnabled;
            uniform float du_IceFogDensity;
            uniform float du_IceAlphaMin;
            uniform float du_IceAlphaMax;
            uniform vec3 du_IceDeepColor;
            uniform float du_IceReflectivity;
            // Camera-relative water-surface height (sea level - 0.11), bound with the water
            // uniforms every translucent pass: the ice branch's wave-band fade measures
            // distance from this plane.
            uniform float du_SeaRel;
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
            // colored shadows on the draw-time path: the composite returns identity on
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
            // Entity/player shadow map: separate UNWARPED map with its own tightened VP,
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
            float du_matId(vec2 uv) {
                return du_MatEnabled > 0.5 ? floor(texture(du_MaterialAtlas, uv).r * 255.0 + 0.5) : 0.0;
            }
            """;

    /**
     * Ice absorption: translucent ice fragments get a through-ice depth fog + alpha floor from the same opaque-depth
     * snapshot water uses, so a frozen lake reads frosty instead of showing the bare seabed. Injected BEFORE the
     * water body on the same fog anchor (so it lands ahead of the water if-chain; water sprites never match MAT_ICE, no overlap).
     * Rides the water infra: du_OpaqueDepth/du_viewPos exist only when the water inject succeeded.
     */
    public static final String ICE_BODY = """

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
                                    abs(d_WorldPos.y - du_SeaRel));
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
                    // Ice reflections: SSR G-buffer stash. Face normal recomputed from d_WorldPos
                    // (attachment-1 normal isn't readable here); front-face gate mirrors the water
                    // write. Ice F0 ~0.02 (IOR 1.31); du_IceReflectivity scales the fresnel.
                    if (du_SsrEnabled > 0.5) {
                        vec3 du_iceN = normalize(du_NormalToView * du_iceNw);
                        vec3 du_iceV = normalize(-du_Pi);
                        float du_iNoV = dot(du_iceN, du_iceV);
                        if (du_iNoV > 0.0) {
                            float du_ifres = clamp((0.02 + 0.98 * pow(1.0 - du_iNoV, 5.0)) * du_IceReflectivity, 0.0, 1.0)
                                    * du_iceFade;
                            du_WaterGbuf = vec4(du_octEncode(du_iceN), du_ifres, gl_FragCoord.z);
                        }
                    }
                    // Shadow LAST: darkens base + reflections alike (composite parity with water).
                    fragColor.rgb *= du_iceShadowMul;
                }
            """;
}
