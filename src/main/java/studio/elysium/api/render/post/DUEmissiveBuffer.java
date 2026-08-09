package studio.elysium.api.render.post;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import studio.elysium.api.ElysiumAPI;

import java.nio.ByteBuffer;

/**
 * Scene-HDR bloom (P2-1, MRT bright-buffer): a fourth color attachment ({@code RGBA16F},
 * {@code COLOR_ATTACHMENT3}) that the injected Sodium terrain fragment shader writes the
 * emissive-weighted albedo into during the <b>non-translucent</b> terrain passes. This gives the
 * bloom prefilter a true per-material HDR source for light-emitting terrain (glowstone, lava,
 * sea lanterns, fire, the pocket star), which the LDR option-(a) scene threshold can't separate
 * from bright sunlit albedo (snow/wool).
 *
 * <p><b>Why {@code location = 3}:</b> the shared terrain program already owns {@code location = 1}
 * (geometry normals, {@link DUNormalBuffer}) and {@code location = 2} (water SSR G-buffer,
 * {@link DUWaterGbuffer}). The emissive weight comes from the vertex light UV — blocklight 15
 * (an emitter's own faces) maps to lightmap texel ~0.969 while blocklight 14 (a lit neighbor)
 * maps to ~0.906, so a threshold between them isolates emitter faces.</p>
 *
 * <p><b>RGBA16F</b> via the same storage-reformat trick as {@link DUHdrTarget}. Attached only when
 * the normals MRT is attached (same passes, same FBO, no blend state to fight); the draw-buffer
 * map is {@code {ATT0, ATT1, NONE, ATT3}} — index 2 is {@code GL_NONE} so the shared program's
 * always-written water-gbuf output is discarded during the opaque/cutout passes.</p>
 *
 * <p>Lifecycle mirrors {@link DUNormalBuffer}: lazily allocated at the color-target size, cleared
 * once per frame before the first write (guard reset by {@link #beginFrame()}), attached at the
 * non-translucent {@code begin} TAIL (after the normals attach) and detached at {@code end} HEAD.
 * Render-thread only; fail-soft — any failure drops emissive bloom, never terrain.</p>
 */
public final class DUEmissiveBuffer {
    private DUEmissiveBuffer() {}

    // Raw GL enums (mirror DUNormalBuffer's local-constant style).
    private static final int GL_TEXTURE_2D = 3553;
    private static final int GL_RGBA16F = 0x881A;                 // half-float storage
    private static final int GL_RGBA = 6408;
    private static final int GL_FLOAT = 5126;                     // valid type for a null RGBA16F upload
    private static final int GL_LINEAR = 9729;                    // prefilter samples at half-res
    private static final int GL_CLAMP_TO_EDGE = 33071;
    private static final int GL_TEXTURE_MIN_FILTER = 10241;
    private static final int GL_TEXTURE_MAG_FILTER = 10240;
    private static final int GL_TEXTURE_WRAP_S = 10242;
    private static final int GL_TEXTURE_WRAP_T = 10243;

    private static final int GL_FRAMEBUFFER = 0x8D40;
    private static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    private static final int GL_COLOR_ATTACHMENT1 = 0x8CE1;
    private static final int GL_COLOR_ATTACHMENT3 = 0x8CE3;
    private static final int GL_NONE = 0;
    private static final int GL_COLOR = 0x1800;

    private static final int USAGE_ALL = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC
            | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;

    // Draw-buffer map while attached: color + normals + (discarded water gbuf) + emissive.
    // Only ever applied on top of DUNormalBuffer.attach (same non-translucent scope), so index 1
    // is always the live normals attachment here.
    private static final int[] DRAW_BUFFERS_EMISSIVE =
            { GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1, GL_NONE, GL_COLOR_ATTACHMENT3 };
    private static final int[] DRAW_BUFFERS_COLOR = { GL_COLOR_ATTACHMENT0 };
    private static final float[] ZERO = { 0.0F, 0.0F, 0.0F, 0.0F };

    private static GpuTexture texture;
    private static GpuTextureView view;
    private static int glId = 0;
    private static int w = -1;
    private static int h = -1;

    /** Set true once {@link #attach} clears the buffer this frame; reset by {@link #beginFrame}. */
    private static boolean clearedThisFrame = false;
    /** Set true by {@link #attach}; latched into {@link #freshThisFrame} at AfterLevel. */
    private static boolean attachedThisFrame = false;
    /** Whether the terrain passes wrote the buffer this frame (gates the prefilter consumer). */
    private static boolean freshThisFrame = false;
    private static boolean warnedOnce = false;

    // Fail-soft readiness, mirroring DUNormalBuffer: the GLSL inject flips these per-shader; a missing
    // anchor trips the failed flag so we never enable a draw buffer the program doesn't write.
    private static volatile boolean vshReady = false;
    private static volatile boolean fshReady = false;
    private static volatile boolean shaderFailed = false;

    /** True when the injected terrain shaders are confirmed to emit the location=3 emissive output. */
    public static boolean shaderReady() {
        return vshReady && fshReady && !shaderFailed;
    }

    public static void markVshReady() { vshReady = true; }
    public static void markFshReady() { fshReady = true; }

    /** Called by the GLSL mixin when an emissive anchor is missing: disable, log once. */
    public static void markShaderFailed(String detail) {
        if (!shaderFailed) {
            shaderFailed = true;
            ElysiumAPI.LOGGER.warn("[Dragon Universe] Emissive bright-buffer inject failed ({}); "
                    + "terrain emissive bloom disabled (look stack otherwise unaffected).", detail);
        }
    }

    /** The emissive bright-buffer view, for the bloom prefilter and the Target Inspector. Null until run. */
    public static GpuTextureView view() {
        return view;
    }

    /**
     * Per-frame bookkeeping, called once at AfterLevel before the bloom prefilter. Latches whether the
     * terrain passes wrote the buffer this frame so the prefilter never blooms stale content, then
     * re-arms the guards. Does not zero the buffer — the consumer self-gates on freshness, and the
     * last-written content stays visible in the Target Inspector.
     */
    public static void beginFrame() {
        freshThisFrame = attachedThisFrame;
        attachedThisFrame = false;
        clearedThisFrame = false;
    }

    /** Whether the terrain passes wrote the buffer this frame. */
    public static boolean wasWrittenThisFrame() {
        return freshThisFrame && view != null;
    }

    /**
     * Attach the emissive texture at {@code COLOR_ATTACHMENT3} and widen the draw-buffer map. Must be
     * called with the terrain FBO bound, immediately after {@link DUNormalBuffer#attach} (the map
     * includes the normals attachment at index 1). Clears once per frame so pixels no terrain wrote
     * read zero (no ghost bloom).
     */
    public static void attach(int colorW, int colorH) {
        ensure(colorW, colorH);
        if (texture == null) {
            return;
        }
        GL30C.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT3, GL_TEXTURE_2D, glId, 0);
        GL20C.glDrawBuffers(DRAW_BUFFERS_EMISSIVE);
        if (!clearedThisFrame) {
            GL30C.glClearBufferfv(GL_COLOR, 3, ZERO);   // draw-buffer index 3 -> COLOR_ATTACHMENT3
            clearedThisFrame = true;
        }
        attachedThisFrame = true;
    }

    /**
     * Restore the single-color draw buffer and detach, returning the cached Blaze3D FBO to its
     * color0+depth shape. Called at Sodium's {@code end} HEAD; the draw-buffer restore is idempotent
     * with {@link DUNormalBuffer#detach} (injection order between the two is unspecified).
     */
    public static void detach() {
        GL20C.glDrawBuffers(DRAW_BUFFERS_COLOR);
        GL30C.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT3, GL_TEXTURE_2D, 0, 0);
    }

    /** (Re)allocate at the given size as an RGBA16F texture; no-op if already that size. */
    private static void ensure(int width, int height) {
        if (texture != null && w == width && h == height) {
            return;
        }
        close();
        try {
            var device = RenderSystem.getDevice();
            // Create through the normal path (RGBA8 storage), then reformat the storage to RGBA16F.
            texture = device.createTexture(() -> "DU emissive bright", USAGE_ALL, TextureFormat.RGBA8, width, height, 1, 1);
            glId = ((GlTexture) texture).glId();
            GlStateManager._bindTexture(glId);
            GlStateManager._texImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, width, height, 0, GL_RGBA, GL_FLOAT, (ByteBuffer) null);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            GlStateManager._bindTexture(0);
            view = device.createTextureView(texture);
            w = width;
            h = height;
        } catch (Throwable t) {
            if (!warnedOnce) {
                warnedOnce = true;
                ElysiumAPI.LOGGER.warn("[Dragon Universe] Emissive bright-buffer alloc failed; terrain "
                        + "emissive bloom disabled (scene unaffected).", t);
            }
            close();
        }
    }

    public static void close() {
        // Deferred close (see DUGpuTrash): a resize can reallocate while ImGuiMC still holds the old view.
        DUGpuTrash.retire(texture, view);
        texture = null;
        view = null;
        glId = 0;
        w = -1;
        h = -1;
    }

    // Emissive material tagging moved to DUMaterialAtlas (Path B): sprites are classified emissive
    // data-driven (per-state light emission + per-quad model lightEmission), replacing the old
    // 40-sprite hardcoded UV whitelist. The blocklight-15 vertex heuristic (du_EmissiveW) remains
    // as the fallback when the material atlas is unavailable.
}
