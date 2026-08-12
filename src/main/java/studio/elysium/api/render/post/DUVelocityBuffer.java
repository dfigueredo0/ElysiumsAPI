package studio.elysium.api.render.post;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.core.DUTaaData;
import studio.elysium.api.render.foliage.DUFoliage;
import studio.elysium.api.render.water.DUWater;

/**
 * P3-1 motion-vector G-buffer: screen-space velocity (current UV − previous UV) for every
 * terrain fragment, written by the injected terrain shaders as MRT {@code COLOR_ATTACHMENT4}.
 * Animated verts (Gerstner water, foliage sway) re-evaluate their displacement at the previous
 * frame's time, so their velocity is their ACTUAL motion — the fix for the roadmap 3.1 latent
 * bug where TAA reprojected animated surfaces along camera motion only. Static terrain gets
 * exact camera velocity for free (prev position = same world position through the previous
 * matrices).
 *
 * <p><b>RG16F</b> via the storage-reformat trick ({@link DUEmissiveBuffer} pattern). RG has no
 * alpha to flag coverage, so the buffer is cleared to the {@code (2, 2)} sentinel each frame —
 * an impossible UV delta; consumers treat {@code v.x > 1.5} as "no velocity here" (sky,
 * entities, anything outside the terrain MRT).</p>
 *
 * <p><b>Previous-frame state</b> rides {@link DUTaaData}'s existing capture: at terrain-draw
 * time its "current" slots hold the LAST COMPLETED frame's view-proj and camera — exactly what
 * the reprojection needs. The animated-path times are stashed here once per frame from
 * {@link #captureFrame()} (called next to {@code DUTaaData.setFrame}).</p>
 *
 * <p>Gated on {@link DUTaaData#enabled}: the buffer costs nothing while TAA is off. Fail-soft:
 * anchor/alloc failures trip the latch and terrain renders without the attachment.</p>
 */
public final class DUVelocityBuffer {

    private static final int GL_TEXTURE_2D = 3553;
    private static final int GL_NEAREST = 9728;
    private static final int GL_CLAMP_TO_EDGE = 33071;
    private static final int GL_TEXTURE_MIN_FILTER = 10241;
    private static final int GL_TEXTURE_MAG_FILTER = 10240;
    private static final int GL_TEXTURE_WRAP_S = 10242;
    private static final int GL_TEXTURE_WRAP_T = 10243;
    private static final int GL_FRAMEBUFFER = 0x8D40;
    private static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    private static final int GL_COLOR_ATTACHMENT4 = 0x8CE4;
    private static final int GL_RG16F = 0x822F;
    private static final int GL_RG = 0x8227;
    private static final int GL_FLOAT = 5126;
    private static final int GL_BLEND = 0x0BE2;
    private static final int GL_COLOR = 0x1800;
    /** No-coverage sentinel: impossible UV delta (see class javadoc). */
    private static final float[] CLEAR_SENTINEL = { 2.0F, 2.0F, 0.0F, 0.0F };

    private static final int USAGE_ALL = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC
            | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;

    private static GpuTexture texture;
    private static GpuTextureView view;
    private static int glId = 0;
    private static int w = -1;
    private static int h = -1;
    private static boolean clearedThisFrame = false;
    private static boolean warnedOnce = false;

    // Splice latches (mirrors DUNormalBuffer's contract).
    private static boolean vshReady = false;
    private static boolean fshReady = false;
    private static boolean shaderFailed = false;

    // Previous frame's animated-path times, stashed once per frame at captureFrame().
    private static float prevWaveTime = 0.0F;
    private static float prevFolTime = 0.0F;

    private DUVelocityBuffer() {}

    public static void markVshReady() {
        vshReady = true;
    }

    public static void markFshReady() {
        fshReady = true;
    }

    public static void markShaderFailed(String why) {
        if (!shaderFailed) {
            shaderFailed = true;
            ElysiumAPI.LOGGER.warn("[Elysium's API] Velocity G-buffer shader inject failed ({}); "
                    + "motion vectors disabled (terrain unaffected).", why);
        }
    }

    public static boolean shaderReady() {
        return vshReady && fshReady && !shaderFailed;
    }

    /** True when the attachment should ride the terrain MRT this frame. */
    public static boolean shouldCapture() {
        return DUTaaData.enabled && shaderReady() && DUTaaData.hasCapture();
    }

    /** The velocity texture view (RG16F), null until first attach. For the TAA resolve + inspector. */
    public static GpuTextureView view() {
        return view;
    }

    /** Reset the per-frame clear guard + stash this frame's animated-path times as "previous".
     *  Called once per frame at the same site as {@code DUTaaData.setFrame} (AfterLevel). */
    public static void captureFrame() {
        clearedThisFrame = false;
        prevWaveTime = DUWater.currentWaveTime();
        prevFolTime = DUFoliage.currentTime();
    }

    /**
     * Attach at {@code COLOR_ATTACHMENT4}, widening the caller's current draw-buffer set (the
     * attach order in the begin hooks makes this the last widen). Blending is disabled on index
     * {@code base.length} (raw write — the translucent pass blends its color output). Clears to
     * the no-coverage sentinel once per frame. Must be called with the terrain FBO bound.
     *
     * @param base the draw-buffer attachment enums already active, in draw-buffer-index order
     */
    public static void attach(int colorW, int colorH, int[] base) {
        ensure(colorW, colorH);
        if (texture == null) {
            return;
        }
        GL30C.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT4, GL_TEXTURE_2D, glId, 0);
        int[] bufs = java.util.Arrays.copyOf(base, base.length + 1);
        bufs[base.length] = GL_COLOR_ATTACHMENT4;
        GL20C.glDrawBuffers(bufs);
        if (!clearedThisFrame) {
            GL30C.glClearBufferfv(GL_COLOR, base.length, CLEAR_SENTINEL);
            clearedThisFrame = true;
        }
        GL30C.glDisablei(GL_BLEND, base.length);
    }

    /**
     * Drop the attachment and re-enable blending on its index. Deliberately does NOT touch
     * {@code glDrawBuffers}: the sibling detaches that follow (normals/emissive/water gbuf)
     * reset the draw-buffer set, and no draw happens between the end-HEAD handlers.
     */
    public static void detach(int drawBufferIndex) {
        GL30C.glEnablei(GL_BLEND, drawBufferIndex);
        GL30C.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT4, GL_TEXTURE_2D, 0, 0);
    }

    /**
     * Bind the velocity uniforms onto the current terrain program ({@code GL_CURRENT_PROGRAM}
     * idiom): the previous frame's view-proj + camera delta from {@link DUTaaData}'s capture,
     * the jitter delta (NDC → UV is ×0.5), the inverse target size, and the previous
     * animated-path times. Missing uniforms are silent no-ops (inject absent/failed).
     */
    public static void bindUniforms() {
        int prog = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        if (prog == 0) {
            return;
        }
        boolean on = shouldCapture();
        u1f(prog, "du_VelEnabled", on ? 1.0F : 0.0F);
        if (!on) {
            return;
        }
        int loc = GL20C.glGetUniformLocation(prog, "du_PrevViewProj");
        if (loc >= 0) {
            DUTaaData.lastCapturedViewProj().get(matBuf);
            GL20C.glUniformMatrix4fv(loc, false, matBuf);
        }
        var cam = Minecraft.getInstance().gameRenderer.getMainCamera().position();
        u3f(prog, "du_VelCamDelta",
                (float) (cam.x - DUTaaData.lastCamX()),
                (float) (cam.y - DUTaaData.lastCamY()),
                (float) (cam.z - DUTaaData.lastCamZ()));
        var main = Minecraft.getInstance().getMainRenderTarget();
        if (main.width > 0 && main.height > 0) {
            u2f(prog, "du_VelInvSize", 1.0F / main.width, 1.0F / main.height);
        }
        u2f(prog, "du_VelJitterDelta",
                (DUTaaData.jitterX - DUTaaData.prevJitterX()) * 0.5F,
                (DUTaaData.jitterY - DUTaaData.prevJitterY()) * 0.5F);
        u1f(prog, "du_TimePrev", prevWaveTime);
        u1f(prog, "du_FolTimePrev", prevFolTime);
    }

    private static final float[] matBuf = new float[16];

    private static void u1f(int prog, String name, float v) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform1f(loc, v);
        }
    }

    private static void u2f(int prog, String name, float x, float y) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform2f(loc, x, y);
        }
    }

    private static void u3f(int prog, String name, float x, float y, float z) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform3f(loc, x, y, z);
        }
    }

    /** (Re)allocate at the given size as an RG16F texture; no-op if already that size. */
    private static void ensure(int width, int height) {
        if (texture != null && w == width && h == height) {
            return;
        }
        close();
        try {
            var device = RenderSystem.getDevice();
            // Create through the normal path (RGBA8 storage), then reformat the storage to RG16F
            // (the DUEmissiveBuffer trick — blaze3d has no float formats).
            texture = device.createTexture(() -> "DU velocity", USAGE_ALL, TextureFormat.RGBA8, width, height, 1, 1);
            glId = ((GlTexture) texture).glId();
            GlStateManager._bindTexture(glId);
            GlStateManager._texImage2D(GL_TEXTURE_2D, 0, GL_RG16F, width, height, 0, GL_RG, GL_FLOAT, (ByteBuffer) null);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            GlStateManager._bindTexture(0);
            view = device.createTextureView(texture);
            w = width;
            h = height;
        } catch (Throwable t) {
            if (!warnedOnce) {
                warnedOnce = true;
                ElysiumAPI.LOGGER.warn("[Elysium's API] Velocity G-buffer alloc failed; motion "
                        + "vectors disabled (scene unaffected).", t);
            }
            close();
        }
    }

    public static void close() {
        DUGpuTrash.retire(texture, view);
        texture = null;
        view = null;
        glId = 0;
        w = -1;
        h = -1;
    }
}
