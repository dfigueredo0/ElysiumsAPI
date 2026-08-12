package studio.elysium.api.mixin.sodium;

import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import studio.elysium.api.render.backend.glsl.TerrainFeatureGlsl;
import studio.elysium.api.render.post.DUEmissiveBuffer;
import studio.elysium.api.render.post.DUNormalBuffer;
import studio.elysium.api.render.post.DUVelocityBuffer;
import studio.elysium.api.render.water.DUWater;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static studio.elysium.api.render.compat.DUIrisCompat.shaderPackActiveNow;

/**
 * Injects the DU terrain features (normals MRT, emissive bright-buffer, water/ice, foliage sway)
 * into Sodium's terrain shaders. Sodium loads its GLSL from its own jar via the classloader
 * ({@code Class.getResourceAsStream("/assets/sodium/shaders/...")}).
 *
 * <p><b>Anchor strategy (P2-5): structural landmarks, not literal source lines.</b> Everything
 * anchors on {@code void main}'s brace bounds, which survive any upstream reformat short of a
 * rewrite:</p>
 * <ul>
 *   <li><b>before {@code main}</b> — global declarations (varyings, uniforms, helper functions);
 *       every existing declaration precedes {@code main}, so anything visible to {@code main}'s
 *       body is visible here.</li>
 *   <li><b>after {@code main}'s opening brace</b> — the MRT zero-writes (every fragment must
 *       write the extra outputs) and the normal derivation.</li>
 *   <li><b>before {@code main}'s closing brace</b> — the water/ice/emissive bodies. Sodium's
 *       final statement is the fog-composed {@code fragColor} write, so this is the old
 *       "after the fog line" splice point without matching the fog line itself (which was
 *       matched <i>verbatim twice</i> — the recorded worst-case drift surface). Main-scope
 *       locals ({@code color}, {@code fadeFactor}) are still in scope there.</li>
 * </ul>
 *
 * <p>One literal anchor remains: the vertex shader's
 * {@code vec3 position = _vert_position + translation;} statement, where the foliage/water
 * displacement chain must run — after {@code position} exists, before the fog distance,
 * {@code gl_Position}, and the DU world-pos capture consume it. A structural equivalent would
 * mean re-deriving {@code gl_Position} ourselves (coupling to Sodium's transform expression —
 * strictly worse). Fragment-vs-vertex is detected from the asset path suffix, not source
 * sniffing.</p>
 *
 * <p><b>Fail-soft:</b> if the structural anchors don't resolve (no {@code main}, unbalanced
 * braces) or the position statement is missing, the source is left untouched and the feature
 * latches trip ({@link DUNormalBuffer#markShaderFailed} et al.), so the MRT attaches and uniform
 * binds never run against a program lacking the injected outputs. Note the granularity is
 * all-or-nothing per stage now: one structural anchor set serves every splice, so a resolve
 * failure disables all injected features of that stage together (previously water/emissive could
 * fail independently on their fog anchor while normals survived).</p>
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.gl.shader.ShaderLoader", remap = false)
public class SodiumShaderLoaderMixin {

    @Unique
    private static final String NORMAL_SIGN = "1.0";

    /** {@code void main() {} } with any spacing — the structural landmark all splices hang off. */
    @Unique
    private static final Pattern MAIN_PATTERN = Pattern.compile("void\\s+main\\s*\\(\\s*\\)\\s*\\{");

    @Inject(method = "getShaderSource", at = @At("RETURN"), cancellable = true, require = 0)
    private static void elysiumapi$injectNormals(Identifier id, CallbackInfoReturnable<String> cir) {
        String src = cir.getReturnValue();
        if (src == null || id == null || !id.getPath().contains("block_layer_opaque")) {
            return;
        }
        // Never inject while an Iris pack is active/loading (same hazard as GlDeviceShaderInjectMixin:
        // pack terrain programs may compile through this loader under the same ids).
        // Pack toggled off -> Sodium recompiles through here again and the inject lands normally.
        if (shaderPackActiveNow()) {
            return;
        }

        if (id.getPath().endsWith(".vsh")) {
            cir.setReturnValue(elysiumapi$transformVertex(src));
        } else if (id.getPath().endsWith(".fsh")) {
            cir.setReturnValue(elysiumapi$transformFragment(src));
        }
    }

    /**
     * Vertex stage: declarations before {@code main}; the displacement chain + emissive weight +
     * world-pos capture after the (literal) position statement. Chain order after the anchor is
     * foliage displace → water displace → emissive weight → {@code d_WorldPos} capture, so the
     * fog distance, {@code gl_Position} and the normals input all see the displaced vertex.
     */
    @Unique
    private static String elysiumapi$transformVertex(String src) {
        final String posAnchor = "vec3 position = _vert_position + translation;";
        Matcher main = MAIN_PATTERN.matcher(src);
        if (!main.find() || !src.contains(posAnchor)) {
            DUNormalBuffer.markShaderFailed("vsh anchors missing (structural main / position statement)");
            DUVelocityBuffer.markShaderFailed("vsh anchors missing");
            return src;
        }

        // Global declarations, inserted immediately before main (order preserved from the old
        // per-feature splice chain).
        String decls = TerrainFeatureGlsl.FOLIAGE_VTX_GLOBALS
                + TerrainFeatureGlsl.WATER_VTX_GLOBALS
                + TerrainFeatureGlsl.VELOCITY_VTX_GLOBALS
                // Emissive weight for the scene-HDR bloom bright-buffer: blocklight 15 (an emitter's
                // own faces) lands at lightmap texel u ~0.969, blocklight 14 (a lit neighbor) at
                // ~0.906 — the ramp between them isolates emitter faces. Skylight (v) is ignored,
                // so sunlit albedo never registers.
                + "\nout float du_EmissiveW;"
                + "\nout vec3 d_WorldPos;\n";
        String out = src.substring(0, main.start()) + decls + src.substring(main.start());

        out = out.replace(posAnchor, posAnchor
                + TerrainFeatureGlsl.VELOCITY_VTX_BASE
                + TerrainFeatureGlsl.FOLIAGE_VTX_DISPLACE
                + TerrainFeatureGlsl.WATER_VTX_DISPLACE
                + TerrainFeatureGlsl.VELOCITY_VTX_PREV
                + "\n    du_EmissiveW = clamp((_vert_tex_light_coord.x - 0.93) / 0.03, 0.0, 1.0);"
                + "\n    d_WorldPos = position;");

        DUEmissiveBuffer.markVshReady();
        DUVelocityBuffer.markVshReady();
        DUNormalBuffer.markVshReady();
        return out;
    }

    /**
     * Fragment stage: declarations before {@code main}; MRT zero-writes + the derivative normal
     * at main's head; the ice/water/emissive bodies before main's closing brace (i.e. after
     * Sodium's final fog-composed {@code fragColor} write, with {@code color} still in scope).
     * The emissive weight is {@code max}(vertex blocklight ramp, material tag): the light
     * heuristic only catches non-full level-15 emitters (lanterns); torches (14) and full-cube
     * emitters whose faces sample the neighbor's light (glowstone, sea lantern, redstone lamp)
     * are tagged by material via {@code du_matId(...) == 6}.
     */
    @Unique
    private static String elysiumapi$transformFragment(String src) {
        Matcher main = MAIN_PATTERN.matcher(src);
        if (!main.find()) {
            DUNormalBuffer.markShaderFailed("fsh anchor missing (structural main)");
            DUEmissiveBuffer.markShaderFailed("fsh anchor missing (structural main)");
            DUWater.markFailed("fsh anchor missing (structural main)");
            DUVelocityBuffer.markShaderFailed("fsh anchor missing (structural main)");
            return src;
        }
        int bodyStart = main.end();                     // just past main's '{'
        int bodyEnd = elysiumapi$matchingBrace(src, bodyStart);
        if (bodyEnd < 0) {
            DUNormalBuffer.markShaderFailed("fsh main braces unbalanced");
            DUEmissiveBuffer.markShaderFailed("fsh main braces unbalanced");
            DUWater.markFailed("fsh main braces unbalanced");
            DUVelocityBuffer.markShaderFailed("fsh main braces unbalanced");
            return src;
        }

        // Global declarations before main (order preserved from the old per-feature splice chain).
        // Output locations: 1 = normals, 2 = du_WaterGbuf (inside WATER_GLOBALS), 3 = du_Bright.
        String decls = TerrainFeatureGlsl.WATER_GLOBALS
                + "\nlayout(location = 3) out vec4 du_Bright;\nin float du_EmissiveW;"
                + TerrainFeatureGlsl.MATERIAL_GLOBALS
                + TerrainFeatureGlsl.VELOCITY_FSH_GLOBALS
                + "\nlayout(location = 1) out vec4 d_Normal;\nin vec3 d_WorldPos;\n";

        // Main head: every fragment must write the extra MRT outputs (the attachments are cleared
        // per frame, but undefined writes are still undefined); dFdx/dFdy of the interpolated
        // world position give the exact flat face normal.
        String head = "\n    du_WaterGbuf = vec4(0.0);"
                + "\n    du_Bright = vec4(0.0);"
                + "\n    du_Velocity = vec4(2.0, 2.0, 0.0, 0.0);"
                + "\n    d_Normal = vec4(normalize(cross(dFdx(d_WorldPos), dFdy(d_WorldPos))) * ("
                + NORMAL_SIGN + " * 0.5) + 0.5, 1.0);";

        // Main tail (before the closing brace = after Sodium's final fragColor write). Order:
        // ice, water, emissive — the shipped splice order. Water/ice override fragColor for their
        // fragments only; everything else falls through untouched.
        String tail = TerrainFeatureGlsl.ICE_BODY
                + TerrainFeatureGlsl.WATER_BODY
                + """

    float du_ew = max(du_EmissiveW, du_matId(v_TexCoord) == 6.0 ? 1.0 : 0.0);
    du_Bright = vec4(color.rgb * du_ew, gl_FragCoord.z);
"""
                + TerrainFeatureGlsl.VELOCITY_FSH_WRITE;

        String out = src.substring(0, main.start()) + decls
                + src.substring(main.start(), bodyStart) + head
                + src.substring(bodyStart, bodyEnd) + tail
                + src.substring(bodyEnd);

        DUEmissiveBuffer.markFshReady();
        DUWater.markFshReady();
        DUVelocityBuffer.markFshReady();
        DUNormalBuffer.markFshReady();
        return out;
    }

    /** Index of the {@code }} matching the {@code {} just before {@code afterOpen}, or -1 if the
     *  source never balances (GLSL has no string literals; a brace in a comment would fool this —
     *  that reads as an anchor miss and fails soft). */
    @Unique
    private static int elysiumapi$matchingBrace(String src, int afterOpen) {
        int depth = 1;
        for (int i = afterOpen; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }
}
