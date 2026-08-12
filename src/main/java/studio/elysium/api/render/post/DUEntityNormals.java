package studio.elysium.api.render.post;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.lwjgl.opengl.GL30C;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.backend.glsl.TerrainFeatureGlsl;
import studio.elysium.api.render.core.DUMaterialAtlas;
import studio.elysium.api.render.core.DUSsrData;
import studio.elysium.api.render.core.DUWaterData;
import studio.elysium.api.render.foliage.DUFoliage;
import studio.elysium.api.render.water.DUWater;

/**
 * Vanilla-pass geometry normals for the look stack. Passes render through Blaze3D's
 * {@link RenderPipeline}/core shaders and the generic GL render-pass path. MC 26.1 exposes
 * <b>no MRT render-pass API</b> (a render pass takes a single color texture), so this drives the second
 * color attachment from <i>below</i> the abstraction, via mixins on the GL command encoder / render pass.
 *
 * <p>Three vanilla shaders are handled (the mixins are thin shims forwarding here):</p>
 * <ul>
 *   <li><b>{@code core/terrain}</b> (the {@code solid/cutout/translucent_terrain} pipelines) — the
 *       vanilla-backend terrain path (only ever draws when Sodium is absent; with Sodium installed the
 *       terrain never reaches these pipelines). The vsh already computes {@code pos} = camera-relative
 *       world position, so {@code cross(dFdx, dFdy)} in the fragment stage is the exact world-space face
 *       normal, tagged {@code 1.0} exactly like the Sodium terrain inject — consumers cannot tell the
 *       backends apart. Translucent terrain is excluded from the MRT (matches the Sodium path, where
 *       water writes its own G-buffer instead).</li>
 *   <li><b>{@code core/entity}</b> (every {@code entity_*} pipeline) — entities/block-entities. Only the
 *       combined {@code ModelViewMat} is available, so the cheap output is a <b>view-space</b> normal,
 *       tagged with coverage code {@link #ENTITY_COVERAGE_CODE} (~0.667). {@code du_ssao.fsh}/{@code
 *       du_rim.fsh} branch on the tag to convert view↔world. Translucent entity passes are excluded.</li>
 *   <li><b>{@code core/rendertype_clouds}</b> — clouds (Fancy/Fast only; in Fabulous, clouds render to a
 *       separate target this never sees). Cloud faces are flat & axis-aligned, so {@code cross(dFdx,
 *       dFdy)} of the world position is the exact <b>world-space</b> normal, tagged {@code 1.0} like
 *       terrain (no consumer branch). Clouds blend ({@code TRANSLUCENT}); the blend is disabled on draw
 *       buffer 1 only (see {@code GlCommandEncoderNormalScopeMixin}'s {@code applyPipelineState} hook) so
 *       the normal output is written unblended.</li>
 * </ul>
 *
 * <p><b>MRT scoping:</b> {@link #onSetPipeline} attaches {@link DUNormalBuffer} as {@code
 * COLOR_ATTACHMENT1} + MRT draw buffers only while a handled, ready pipeline draws to the <i>main</i>
 * target; {@link #onClosePass} restores the single draw buffer at pass close (before the GL backend
 * rebinds the default framebuffer). State is per-shader so we never enable MRT for a program lacking the
 * location=1 output.</p>
 *
 * <p>Render-thread only; no synchronization. Everything is fail-soft: an anchor miss or GL throw disables
 * vanilla normals without touching Sodium terrain normals or the rest of the look stack.</p>
 */
public final class DUEntityNormals {
    private DUEntityNormals() {}

    /** Vanilla shader shared by the three {@code *_terrain} pipelines (vanilla backend only). */
    private static final String TERRAIN_SHADER_PATH = "core/terrain";
    /** Vanilla shader shared by every {@code entity_*} pipeline. */
    private static final String ENTITY_SHADER_PATH = "core/entity";
    /** Vanilla shader shared by the {@code clouds} / {@code flat_clouds} pipelines. */
    private static final String CLOUD_SHADER_PATH = "core/rendertype_clouds";

    /**
     * Coverage-alpha code an entity fragment writes to mark a <b>view-space</b> normal. Consumers split
     * on the tag: {@code a > 0.83} → world-space (terrain/clouds, ~1.0); {@code 0.5 < a ≤ 0.83} →
     * view-space (entity, ~0.667). Kept as a string so it drops straight into the GLSL.
     */
    public static final String ENTITY_COVERAGE_CODE = "0.6666667";
    /**
     * Clouds write world-space normals but use a distinct coverage code (~0.333, code 1) so consumers can
     * tell them apart from terrain: SSAO's {@code a < 0.5} gate then auto-excludes clouds (no AO darkening
     * on distant clouds), while {@code du_rim.fsh} routes clouds to the silver-lining branch instead of
     * the front-lit rim. Still world-space (like terrain), so no normal-space conversion.
     */
    public static final String CLOUD_COVERAGE_CODE = "0.3333333";

    // Per-shader readiness — flipped on a successful inject, tripped on an anchor miss (markFailed). Until
    // both stages of a shader are confirmed we never enable its MRT (the program would lack location=1).
    private static volatile boolean terrainVshReady = false;
    private static volatile boolean terrainFshReady = false;
    private static volatile boolean entityVshReady = false;
    private static volatile boolean entityFshReady = false;
    private static volatile boolean cloudVshReady = false;
    private static volatile boolean cloudFshReady = false;
    private static volatile boolean shaderFailed = false;

    // MRT scope state (render thread only).
    private static boolean mrtActive = false;        // attachment 1 + MRT draw buffers currently bound
    private static boolean emissiveActive = false;   // emissive bright-buffer (attachment 3) bound
    private static boolean gbufActive = false;       // water G-buffer (attachment 2) currently bound
    private static boolean mainTargetBound = false;   // the active render pass targets the main color

    // One-shot FBO completeness probe: after the first attach, verify the main FBO is actually MRT-
    // complete. If not, drawing it would raise GL_INVALID_FRAMEBUFFER_OPERATION on every draw (a per-frame
    // HIGH-severity error flood), so we log the exact status and disable vanilla normals.
    private static final int GL_FRAMEBUFFER = 0x8D40;
    private static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;
    private static boolean completenessChecked = false;

    /** Whether the MRT (attachment 1) is currently bound — read by the per-attachment blend-disable hook. */
    public static boolean isMrtActive() {
        return mrtActive;
    }

    /** The vanilla terrain shader transform landed (both stages) — the vanilla backend's readiness. */
    public static boolean terrainReady() {
        return terrainVshReady && terrainFshReady && !shaderFailed;
    }

    private static void markFailed(String detail) {
        if (!shaderFailed) {
            shaderFailed = true;
            ElysiumAPI.LOGGER.warn("[Elysium's API] Vanilla normal inject/scoping failed ({}); "
                    + "vanilla-pass normals disabled (entities/clouds get no AO/rim). Terrain normals & "
                    + "the rest of the look stack are unaffected.", detail);
        }
    }

    // ---- shader injection (called from GlDeviceShaderInjectMixin) -------------------------------------

    /** Post-process a handled vanilla shader to emit its normal output; pass everything else through. */
    public static String injectShader(Identifier id, ShaderType type, String source) {
        if (source == null || id == null) {
            return source;
        }
        try {
            String path = id.getPath();
            if (TERRAIN_SHADER_PATH.equals(path)) {
                return type == ShaderType.VERTEX ? injectTerrainVertex(source)
                        : type == ShaderType.FRAGMENT ? injectTerrainFragment(source) : source;
            }
            if (ENTITY_SHADER_PATH.equals(path)) {
                return type == ShaderType.VERTEX ? injectEntityVertex(source)
                        : type == ShaderType.FRAGMENT ? injectEntityFragment(source) : source;
            }
            if (CLOUD_SHADER_PATH.equals(path)) {
                return type == ShaderType.VERTEX ? injectCloudVertex(source)
                        : type == ShaderType.FRAGMENT ? injectCloudFragment(source) : source;
            }
        } catch (Throwable t) {
            markFailed("inject threw: " + t.getClass().getSimpleName());
        }
        return source;
    }

    private static String injectTerrainVertex(String src) {
        final String declAnchor = "out vec2 texCoord0;";
        final String posDeclAnchor = "vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;";
        final String posAnchor = "gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);";
        if (!src.contains(declAnchor) || !src.contains(posDeclAnchor) || !src.contains(posAnchor)) {
            markFailed("terrain vsh anchors missing");
            DUVelocityBuffer.markShaderFailed("vanilla terrain vsh anchors missing");
            return src;
        }
        // `pos` is already camera-relative world space (Position + chunk origin - camera block +
        // offset) — the same frame as Sodium terrain's d_WorldPos, so the fragment-stage derivative
        // normal comes out identically. Water + foliage displace `pos` BETWEEN its declaration and
        // gl_Position, so the clip position AND du_terrainPos (hence the derivative normal) both
        // see the displaced vertex. Replace order matches the Sodium splice chain (water applied
        // first, foliage second), so the executed order — foliage, then water — is identical.
        String out = src
                .replace(declAnchor, declAnchor + "\nout vec3 du_terrainPos;")
                .replace(posAnchor, posAnchor + "\n    du_terrainPos = pos;");
        // P3-1 velocity. Insertion order vs the displace inserts below makes the EXECUTED order:
        // base capture, foliage, water, prev-position (each replace lands directly after the
        // anchor, pushing earlier inserts later). Globals are raw (no vanilla tokens); the two
        // body blocks adapt through vanillaVshBody like the displace blocks they bracket.
        out = out
                .replace(declAnchor, declAnchor + TerrainFeatureGlsl.VELOCITY_VTX_GLOBALS)
                .replace(posDeclAnchor, posDeclAnchor + vanillaVshBody(TerrainFeatureGlsl.VELOCITY_VTX_PREV));
        // Emissive weight from the lightmap coord. Vanilla's UV2 is an ivec2 the shader normalizes
        // as uv/256 + 1/32 (sample_lightmap.glsl), which lands blocklight 15 at u=0.969 and 14 at
        // 0.906 — the SAME normalized scale as Sodium's _vert_tex_light_coord, so the Sodium
        // splice's 0.93/0.03 ramp constants transfer unchanged.
        out = out
                .replace(declAnchor, declAnchor + "\nout float du_EmissiveW;")
                .replace(posAnchor, posAnchor
                        + "\n    du_EmissiveW = clamp(((float(UV2.x) / 256.0 + 0.03125) - 0.93) / 0.03, 0.0, 1.0);");
        DUEmissiveBuffer.markVshReady();
        out = out
                .replace(declAnchor, declAnchor + TerrainFeatureGlsl.WATER_VTX_GLOBALS)
                .replace(posDeclAnchor, posDeclAnchor + vanillaVshBody(TerrainFeatureGlsl.WATER_VTX_DISPLACE));
        out = out
                .replace(declAnchor, declAnchor + TerrainFeatureGlsl.FOLIAGE_VTX_GLOBALS)
                .replace(posDeclAnchor, posDeclAnchor + vanillaVshBody(TerrainFeatureGlsl.FOLIAGE_VTX_DISPLACE));
        out = out
                .replace(posDeclAnchor, posDeclAnchor + vanillaVshBody(TerrainFeatureGlsl.VELOCITY_VTX_BASE));
        DUVelocityBuffer.markVshReady();
        terrainVshReady = true;
        return out;
    }

    /**
     * Shared vsh displacement bodies, adapted to vanilla terrain names at inject time (Java-side
     * token replace, NOT GLSL defines — a {@code #define position pos} macro would also rewrite
     * tokens inside the {@code #moj_import} expansions). Sodium's {@code _vert_tex_diffuse_coord}
     * (block-atlas UV) is vanilla's {@code UV0}; Sodium's local {@code position} is vanilla's
     * {@code pos}.
     */
    private static String vanillaVshBody(String body) {
        return body
                .replace("_vert_tex_diffuse_coord", "UV0")
                .replace("position", "pos");
    }

    /**
     * Shared fsh bodies, adapted to vanilla terrain names at inject time. Varyings/samplers map
     * one-to-one ({@code v_TexCoord}→{@code texCoord0}, {@code v_Color}→{@code vertexColor},
     * {@code u_BlockTex}→{@code Sampler0}, {@code d_WorldPos}→{@code du_terrainPos}). The one
     * structural difference is fog: Sodium's {@code _linearFog(color, dist, fogColor, envFog,
     * renderFog, fade)} becomes vanilla's {@code apply_fog(color, sphDist, cylDist, envStart,
     * envEnd, rdStart, rdEnd, fogColor)} — the four trailing replacements below are POSITIONAL
     * remaps of that single call's argument list (the only {@code _linearFog} site in the shared
     * bodies), not name-for-name translations.
     */
    private static String vanillaFshBody(String body) {
        return body
                .replace("_linearFog", "apply_fog")
                .replace("v_FragDistance", "sphericalVertexDistance, cylindricalVertexDistance")
                .replace("u_FogColor", "FogEnvironmentalStart")
                .replace("u_EnvironmentFog", "FogEnvironmentalEnd")
                .replace("u_RenderFog", "FogRenderDistanceStart")
                .replace("fadeFactor", "FogRenderDistanceEnd, FogColor")
                .replace("u_BlockTex", "Sampler0")
                .replace("v_TexCoord", "texCoord0")
                .replace("v_Color", "vertexColor")
                .replace("d_WorldPos", "du_terrainPos");
    }

    private static String injectTerrainFragment(String src) {
        final String declAnchor = "out vec4 fragColor;";
        final String mainAnchor = "void main() {";
        if (!src.contains(declAnchor) || !src.contains(mainAnchor)) {
            markFailed("terrain fsh anchors missing");
            DUVelocityBuffer.markShaderFailed("vanilla terrain fsh anchors missing");
            return src;
        }
        // World-space face normal from the interpolated world position, coverage 1.0 = terrain —
        // byte-identical semantics to the Sodium terrain inject, so SSAO/rim/shadow consumers are
        // backend-blind. Written at the top of main: ALPHA_CUTOUT's later discard culls all
        // outputs, normal included, so cut-out holes keep coverage 0.
        String write = "\n    du_Normal = vec4(normalize(cross(dFdx(du_terrainPos), dFdy(du_terrainPos))) * 0.5 + 0.5, 1.0);";
        String out = src
                .replace(declAnchor, declAnchor + "\nlayout(location = 1) out vec4 du_Normal;\nin vec3 du_terrainPos;")
                .replace(mainAnchor, mainAnchor + write);

        // P3-1 velocity: globals raw, sentinel at main head ((2,2) = no coverage — the RG16F
        // attachment has no alpha; ALPHA_CUTOUT discards keep the cleared sentinel), and the
        // write inserted at the fog anchor FIRST so the later emissive/water/ice inserts land
        // BEFORE it — velocity is the last statement of main, Sodium parity.
        final String velFogAnchor = "fragColor = apply_fog(color, sphericalVertexDistance, "
                + "cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, "
                + "FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);";
        if (out.contains(velFogAnchor)) {
            out = out
                    .replace(declAnchor, declAnchor + TerrainFeatureGlsl.VELOCITY_FSH_GLOBALS)
                    .replace(mainAnchor, mainAnchor + "\n    du_Velocity = vec4(2.0, 2.0, 0.0, 0.0);")
                    .replace(velFogAnchor, velFogAnchor + TerrainFeatureGlsl.VELOCITY_FSH_WRITE);
            DUVelocityBuffer.markFshReady();
        } else {
            DUVelocityBuffer.markShaderFailed("vanilla velocity fog anchor missing");
        }

        // Material globals: the water/ice bodies below call du_matId(); uniforms unbound until the
        // material atlas lands on this backend → du_MatEnabled reads 0.0 and every branch is inert.
        out = out.replace(declAnchor, declAnchor + TerrainFeatureGlsl.MATERIAL_GLOBALS);

        final String fogAnchor = "fragColor = apply_fog(color, sphericalVertexDistance, "
                + "cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, "
                + "FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);";

        // Scene-HDR bloom bright-buffer (location = 3), same weight expression as the Sodium
        // splice with texCoord0 for v_TexCoord. `color` is vanilla's lit-albedo local, still in
        // scope at the fog line. Independently fail-soft, mirroring the Sodium latch split.
        if (out.contains(fogAnchor)) {
            out = out
                    .replace(declAnchor, declAnchor
                            + "\nlayout(location = 3) out vec4 du_Bright;\nin float du_EmissiveW;")
                    .replace(mainAnchor, mainAnchor + "\n    du_Bright = vec4(0.0);")
                    .replace(fogAnchor, fogAnchor + """

    float du_ew = max(du_EmissiveW, du_matId(texCoord0) == 6.0 ? 1.0 : 0.0);
    du_Bright = vec4(color.rgb * du_ew, gl_FragCoord.z);""");
            DUEmissiveBuffer.markFshReady();
        } else {
            DUEmissiveBuffer.markShaderFailed("vanilla emissive fog anchor missing");
        }

        // Depth-aware water + ice shading, same assembly as the Sodium splice: globals at decl,
        // G-buffer zeroed at main head, bodies appended after the final fog line. Independently
        // fail-soft — a missing fog anchor leaves the normal inject intact and skips water only.
        if (out.contains(fogAnchor)) {
            out = out
                    .replace(declAnchor, declAnchor + TerrainFeatureGlsl.WATER_GLOBALS)
                    .replace(mainAnchor, mainAnchor + "\n    du_WaterGbuf = vec4(0.0);")
                    .replace(fogAnchor, fogAnchor + vanillaFshBody(TerrainFeatureGlsl.WATER_BODY))
                    .replace(fogAnchor, fogAnchor + vanillaFshBody(TerrainFeatureGlsl.ICE_BODY));
            DUWater.markFshReady();
        } else {
            DUWater.markFailed("vanilla water fog anchor missing");
        }
        terrainFshReady = true;
        return out;
    }

    private static String injectEntityVertex(String src) {
        final String declAnchor = "out vec2 texCoord0;";
        final String posAnchor = "gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);";
        if (!src.contains(declAnchor) || !src.contains(posAnchor) || !src.contains("in vec3 Normal;")) {
            markFailed("entity vsh anchors missing");
            return src;
        }
        // ModelViewMat is camera*model, so mat3(ModelViewMat) * Normal is the view-space normal
        // (normalized in the fragment stage). No view→world matrix is available here — hence view-space.
        String out = src
                .replace(declAnchor, declAnchor + "\nout vec3 du_vNormal;")
                .replace(posAnchor, posAnchor + "\n    du_vNormal = mat3(ModelViewMat) * Normal;");
        entityVshReady = true;
        return out;
    }

    private static String injectEntityFragment(String src) {
        final String declAnchor = "out vec4 fragColor;";
        final String mainAnchor = "void main() {";
        if (!src.contains(declAnchor) || !src.contains(mainAnchor)) {
            markFailed("entity fsh anchors missing");
            return src;
        }
        // Writing at the top of main is safe: a later `discard` (alpha-cutout / dissolve) culls ALL of
        // the fragment's outputs, this normal included, so cut-out holes keep coverage 0.
        String write = "\n    du_Normal = vec4(normalize(du_vNormal) * 0.5 + 0.5, " + ENTITY_COVERAGE_CODE + ");";
        String out = src
                .replace(declAnchor, declAnchor + "\nlayout(location = 1) out vec4 du_Normal;\nin vec3 du_vNormal;")
                .replace(mainAnchor, mainAnchor + write);
        entityFshReady = true;
        return out;
    }

    private static String injectCloudVertex(String src) {
        final String declAnchor = "out vec4 vertexColor;";
        final String posAnchor = "gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);";
        if (!src.contains(declAnchor) || !src.contains(posAnchor)) {
            markFailed("cloud vsh anchors missing");
            return src;
        }
        // `pos` is the camera-relative world position of the cloud face vertex (same world-aligned frame
        // as Sodium terrain's d_WorldPos), so dFdx/dFdy of it in the fragment stage gives a world-space
        // normal — translation-invariant, so camera-relative vs absolute doesn't matter for direction.
        String out = src
                .replace(declAnchor, declAnchor + "\nout vec3 du_cloudPos;")
                .replace(posAnchor, posAnchor + "\n    du_cloudPos = pos;");
        cloudVshReady = true;
        return out;
    }

    private static String injectCloudFragment(String src) {
        final String declAnchor = "out vec4 fragColor;";
        final String mainAnchor = "void main() {";
        if (!src.contains(declAnchor) || !src.contains(mainAnchor)) {
            markFailed("cloud fsh anchors missing");
            return src;
        }
        // Flat axis-aligned cloud faces: cross(dFdx, dFdy) of the world position is the exact face normal.
        // Same sign convention as the Sodium terrain inject (verified +Y top). World-space normal, but a
        // distinct coverage code (~0.333) so SSAO excludes clouds and rim routes them to silver-lining.
        // The blend on draw buffer 1 is disabled around cloud draws so this write isn't alpha-blended.
        String write = "\n    du_Normal = vec4(normalize(cross(dFdx(du_cloudPos), dFdy(du_cloudPos))) * 0.5 + 0.5, "
                + CLOUD_COVERAGE_CODE + ");";
        String out = src
                .replace(declAnchor, declAnchor + "\nlayout(location = 1) out vec4 du_Normal;\nin vec3 du_cloudPos;")
                .replace(mainAnchor, mainAnchor + write);
        cloudFshReady = true;
        return out;
    }

    // ---- MRT scoping (called from the GL backend mixins) ---------------------------------------------

    /**
     * A new render pass is about to bind its FBO: record whether it targets the main color (the only
     * target we ever enable MRT for). We do NOT detach here — at this point the previous pass has already
     * run {@code finishRenderPass}, which binds the <i>default</i> framebuffer (0), so a draw-buffer/
     * attachment call would hit FBO 0 and raise GL_INVALID_OPERATION. Cleanup is in {@link #onClosePass()}.
     */
    public static void onCreateRenderPass(GpuTextureView colorTexture) {
        mainTargetBound = isMainColor(colorTexture);
    }

    /**
     * A render pass is closing. If it left MRT enabled, detach now — we're at {@code close()} HEAD, before
     * {@code finishRenderPass} rebinds the default framebuffer, so the pass's own (main) FBO is still
     * bound and the restore lands on the right target.
     */
    public static void onClosePass() {
        if (velocityActive) {
            try {
                DUVelocityBuffer.detach(velocityIndex);
            } catch (Throwable t) {
                DUVelocityBuffer.markShaderFailed("detach threw: " + t.getClass().getSimpleName());
            }
            velocityActive = false;
        }
        if (emissiveActive) {
            try {
                DUEmissiveBuffer.detach();
            } catch (Throwable t) {
                DUEmissiveBuffer.markShaderFailed("detach threw: " + t.getClass().getSimpleName());
            }
            emissiveActive = false;
        }
        if (mrtActive) {
            safeDetach();
            mrtActive = false;
        }
        if (gbufActive) {
            try {
                DUWaterGbuffer.detach();
            } catch (Throwable t) {
                markFailed("gbuf detach threw: " + t.getClass().getSimpleName());
            }
            gbufActive = false;
        }
    }

    /**
     * The active pipeline changed. Enable MRT iff it's a handled, ready vanilla normal pipeline drawing to
     * the main target and the look stack is on; otherwise restore the single color draw buffer.
     * State-tracked so we only touch GL on a transition.
     */
    public static void onSetPipeline(RenderPipeline pipeline) {
        // sceneOpen: entity pipelines also draw the 1st-person hand AFTER AfterLevel — outside the
        // scene window they must not attach (the hand consumed the armed clear and wiped the frame's
        // terrain normals). Terrain (Sodium mixin path) is inherently inside the window.
        boolean want = mainTargetBound && DUPostChain.isEnabled() && DUNormalBuffer.sceneOpen
                && isNormalPipeline(pipeline);
        if (want && !mrtActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width <= 0 || main.height <= 0) {
                return;
            }
            try {
                DUNormalBuffer.attach(main.width, main.height);
                mrtActive = true;
                if (!completenessChecked) {
                    completenessChecked = true;
                    int status = GL30C.glCheckFramebufferStatus(GL_FRAMEBUFFER);
                    if (status != GL_FRAMEBUFFER_COMPLETE) {
                        DUNormalBuffer.detach();
                        mrtActive = false;
                        markFailed("MRT FBO incomplete: 0x" + Integer.toHexString(status));
                    }
                }
            } catch (Throwable t) {
                markFailed("attach threw: " + t.getClass().getSimpleName());
            }
        } else if (!want && mrtActive) {
            safeDetach();
            mrtActive = false;
        }

        // Vanilla-backend emissive bright-buffer (attachment 3): only ever alongside the terrain
        // normals MRT (mirrors the Sodium attachEmissive gate — normals must be in the draw-buffer
        // map first), and only for terrain pipelines: entity/cloud programs have no location=3
        // output, so leaving A3 attached across their draws would write undefined values.
        boolean isTerrain = pipeline != null
                && TERRAIN_SHADER_PATH.equals(pipeline.getVertexShader().getPath());
        boolean wantEmissive = mrtActive && isTerrain && DUEmissiveBuffer.shaderReady();
        if (wantEmissive && !emissiveActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width > 0 && main.height > 0) {
                try {
                    DUEmissiveBuffer.attach(main.width, main.height);
                    emissiveActive = true;
                } catch (Throwable t) {
                    DUEmissiveBuffer.markShaderFailed("attach threw: " + t.getClass().getSimpleName());
                }
            }
        } else if (!wantEmissive && emissiveActive) {
            try {
                DUEmissiveBuffer.detach();
            } catch (Throwable t) {
                DUEmissiveBuffer.markShaderFailed("detach threw: " + t.getClass().getSimpleName());
            }
            emissiveActive = false;
        }

        // Vanilla-backend water G-buffer (attachment 2): attached only while the TRANSLUCENT
        // terrain pipeline draws to the main target — the mirror of the Sodium attachWaterGbuf
        // guard (SSR on, water shader landed). Same FBO-bound timing argument as the normals MRT.
        boolean wantGbuf = mainTargetBound && DUPostChain.isEnabled() && DUNormalBuffer.sceneOpen
                && pipeline != null
                && TERRAIN_SHADER_PATH.equals(pipeline.getVertexShader().getPath())
                && pipeline.getLocation().getPath().contains("translucent")
                && terrainReady() && DUSsrData.enabled && DUWater.shaderReady();
        if (wantGbuf && !gbufActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width <= 0 || main.height <= 0) {
                return;
            }
            try {
                DUWaterGbuffer.attach(main.width, main.height);
                gbufActive = true;
            } catch (Throwable t) {
                markFailed("gbuf attach threw: " + t.getClass().getSimpleName());
            }
        } else if (!wantGbuf && gbufActive) {
            try {
                DUWaterGbuffer.detach();
            } catch (Throwable t) {
                markFailed("gbuf detach threw: " + t.getClass().getSimpleName());
            }
            gbufActive = false;
        }

        // P3-1 velocity (attachment 4): terrain pipelines only (entity/cloud programs have no
        // location=4 output — the emissive scoping argument). Opaque/cutout ride the normals MRT
        // (base includes A1, +A3 when emissive landed); translucent rides the color(+water gbuf)
        // set. Runs LAST in this method deliberately: the attaches above re-issue glDrawBuffers
        // WITHOUT attachment 4, so velocity must (re)assert its widened set after them on every
        // transition — attach() is idempotent (re-bind + re-set draw buffers, clear-once guard).
        boolean translucentTerrain = isTerrain && pipeline.getLocation().getPath().contains("translucent");
        boolean wantVelocity = mainTargetBound && DUPostChain.isEnabled() && DUNormalBuffer.sceneOpen
                && isTerrain && DUVelocityBuffer.shouldCapture()
                && (translucentTerrain || mrtActive);
        if (wantVelocity) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width > 0 && main.height > 0) {
                try {
                    int[] base = translucentTerrain
                            ? (gbufActive ? VEL_BASE_C0_W2 : VEL_BASE_C0)
                            : (emissiveActive ? VEL_BASE_C0_N1_E3 : VEL_BASE_C0_N1);
                    DUVelocityBuffer.attach(main.width, main.height, base);
                    velocityIndex = base.length;
                    velocityActive = true;
                } catch (Throwable t) {
                    velocityActive = false;
                    DUVelocityBuffer.markShaderFailed("attach threw: " + t.getClass().getSimpleName());
                }
            }
        } else if (velocityActive) {
            try {
                DUVelocityBuffer.detach(velocityIndex);
            } catch (Throwable t) {
                DUVelocityBuffer.markShaderFailed("detach threw: " + t.getClass().getSimpleName());
            }
            velocityActive = false;
        }
    }

    private static boolean velocityActive = false;
    private static int velocityIndex = -1;
    private static final int[] VEL_BASE_C0 = { 0x8CE0 };
    private static final int[] VEL_BASE_C0_N1 = { 0x8CE0, 0x8CE1 };
    private static final int[] VEL_BASE_C0_N1_E3 = { 0x8CE0, 0x8CE1, 0x8CE3 };
    private static final int[] VEL_BASE_C0_W2 = { 0x8CE0, 0x8CE2 };

    // The encoder applies pipeline state BEFORE glUseProgram (verified in GlCommandEncoder.trySetup:
    // applyPipelineState runs, then the program binds). So the pipeline is only RECORDED here, and
    // the actual uniform delivery waits for the end of trySetup, when GL_CURRENT_PROGRAM is right.
    private static boolean terrainPipelineBound = false;
    private static boolean translucentTerrainBound = false;
    // Armed on the transition INTO the translucent terrain pipeline; the capture itself runs at
    // draw setup (main FBO bound, opaque + entities fully drawn) — the analogue of Sodium's
    // captureWaterDepth at translucent begin HEAD.
    private static boolean pendingWaterCapture = false;

    /** The encoder is applying pipeline state (program NOT yet bound) — record whether it's terrain. */
    public static void onApplyPipelineState(RenderPipeline pipeline) {
        boolean terrain = pipeline != null
                && TERRAIN_SHADER_PATH.equals(pipeline.getVertexShader().getPath());
        boolean translucent = terrain && pipeline.getLocation().getPath().contains("translucent");
        if (translucent && !translucentTerrainBound) {
            pendingWaterCapture = true;
        }
        terrainPipelineBound = terrain;
        translucentTerrainBound = translucent;
    }

    /**
     * Draw setup finished: the program is bound and vanilla's own samplers are applied. For terrain
     * pipelines with a landed inject, deliver the per-pass feature uniforms — the vanilla analogue
     * of the Sodium {@code begin} TAIL binds. On the translucent pass this also runs the once-per-
     * frame opaque depth/color snapshot (before the first translucent draw) and the water uniform
     * bind. {@code bindUniforms} reads {@code GL_CURRENT_PROGRAM} itself and no-ops on missing
     * uniforms, so this is safe on every terrain pass.
     */
    public static void onDrawSetup() {
        if (!terrainPipelineBound || !terrainReady()) {
            return;
        }
        DUFoliage.bindUniforms();
        try {
            DUVelocityBuffer.bindUniforms();
        } catch (Throwable t) {
            DUVelocityBuffer.markShaderFailed("bind threw: " + t.getClass().getSimpleName());
        }
        try {
            DUMaterialAtlas.bindUniforms();
        } catch (Throwable t) {
            DUMaterialAtlas.enabled = false;   // fail-soft: material system off, terrain untouched
        }
        if (!translucentTerrainBound) {
            return;
        }
        if (pendingWaterCapture) {
            pendingWaterCapture = false;
            if (DUWaterData.enabled && DUWater.shaderReady()) {
                try {
                    DUWater.captureOpaqueDepth();
                    DUWater.captureOpaqueColor();
                } catch (Throwable t) {
                    DUWater.markFailed("depth capture threw: " + t.getClass().getSimpleName());
                }
            }
        }
        try {
            DUWater.bindWaterUniforms();
        } catch (Throwable t) {
            DUWater.markFailed("water bind threw: " + t.getClass().getSimpleName());
        }
    }

    /** True for a ready {@code core/entity} (non-translucent) or {@code core/rendertype_clouds} pipeline. */
    private static boolean isNormalPipeline(RenderPipeline pipeline) {
        if (pipeline == null || shaderFailed) {
            return false;
        }
        Identifier vsh = pipeline.getVertexShader();
        String path = vsh.getPath();
        if (TERRAIN_SHADER_PATH.equals(path)) {
            if (!terrainVshReady || !terrainFshReady) {
                return false;
            }
            // Opaque + cutout only, matching the Sodium path (translucent water writes its own
            // G-buffer; blending a normal write would be wrong anyway).
            return !pipeline.getLocation().getPath().contains("translucent");
        }
        if (ENTITY_SHADER_PATH.equals(path)) {
            if (!entityVshReady || !entityFshReady) {
                return false;
            }
            // TRANSLUCENT entity pipelines are now INCLUDED (the per-attachment blend-disable hook
            // writes attachment 1 unblended, same as clouds): the player renders translucent, and
            // excluding it left STALE TERRAIN normals (terrain coverage!) at player pixels — SSAO
            // then computed foliage-patterned garbage AO ON the player (the "see-through torso").
            // Still excluded: overlay-ish passes that would stamp wrong normals over real ones.
            Identifier loc = pipeline.getLocation();
            String lp = loc.getPath();
            return !lp.contains("shadow") && !lp.contains("glint") && !lp.contains("eyes");
        }
        if (CLOUD_SHADER_PATH.equals(path)) {
            return cloudVshReady && cloudFshReady;      // clouds blend, but draw buffer 1 blend is disabled
        }
        return false;
    }

    private static void safeDetach() {
        try {
            DUNormalBuffer.detach();
        } catch (Throwable t) {
            markFailed("detach threw: " + t.getClass().getSimpleName());
        }
    }

    private static boolean isMainColor(GpuTextureView view) {
        try {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            return main != null && view != null && view == main.getColorTextureView();
        } catch (Throwable t) {
            return false;
        }
    }
}
