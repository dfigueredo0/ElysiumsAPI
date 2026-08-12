package studio.elysium.api.mixin.sodium;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.core.DUMaterialAtlas;
import studio.elysium.api.render.core.DUSsrData;
import studio.elysium.api.render.post.DUEmissiveBuffer;
import studio.elysium.api.render.core.DUWaterData;
import studio.elysium.api.render.post.DUNormalBuffer;
import studio.elysium.api.render.backend.SodiumTerrainBackend;
import studio.elysium.api.render.post.DUVelocityBuffer;
import studio.elysium.api.render.post.DUWaterGbuffer;
import studio.elysium.api.render.water.DUWater;
import studio.elysium.api.render.foliage.DUFoliage;

import java.lang.reflect.Method;

/**
 * Binds the geometry-normals texture as {@code COLOR_ATTACHMENT1} for Sodium's opaque/cutout terrain
 * passes, so the injected terrain shader (see {@link SodiumShaderLoaderMixin}) writes world-space
 * normals via MRT into the look stack's normal buffer.
 *
 * <p> {@code begin} binds the target's real GL FBO via raw GL ({@code GlTexture.getFbo} -> {@code _glBindFramebuffer})
 * and then applies pipeline state, so at {@code begin}'s TAIL the FBO is current and raw-GL MRT manipulation is valid.
 * {@code end} runs while that same FBO is still bound (nothing rebinds during the draw), so it's where we restore
 * the single color draw buffer and detach.</p>
 *
 * <p> Opaque/cutout/translucent share one program, and must not let translucent's blend state bleed into the
 * normal/coverage output — so the MRT binding is scoped to non-translucent passes only. </p>
 *
 * <p>The {@code TerrainRenderPass} param is taken via {@link Coerce} and {@code isTranslucent()} read
 * reflectively. The bound FBO is the main target regardless, so size the normals texture from
 * {@link Minecraft#getMainRenderTarget()}.</p>
 *
 * <p><b>Fail-soft:</b> {@code require = 0} so a renamed method on a newer Sodium silently no-ops instead
 * of crashing; reflection/GL failures disable capture (treated as "translucent" = skip) rather than
 * killing terrain.</p>
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer", remap = false)
public class SodiumShaderChunkRendererMixin {

    @Unique
    private static boolean elysiumapi$attached = false;
    @Unique
    private static boolean elysiumapi$waterGbufAttached = false;
    @Unique
    private static boolean elysiumapi$emissiveAttached = false;
    @Unique
    private static int elysiumapi$velocityIndex = -1;   // draw-buffer index while attached, -1 = detached
    @Unique
    private static final int[] elysiumapi$BASE_C0 = { 0x8CE0 };                    // color only
    @Unique
    private static final int[] elysiumapi$BASE_C0_N1 = { 0x8CE0, 0x8CE1 };          // + normals
    @Unique
    private static final int[] elysiumapi$BASE_C0_N1_E3 = { 0x8CE0, 0x8CE1, 0x8CE3 }; // + emissive
    @Unique
    private static final int[] elysiumapi$BASE_C0_W2 = { 0x8CE0, 0x8CE2 };          // + water gbuf
    @Unique
    private static Method elysiumapi$isTranslucent;
    @Unique
    private static boolean elysiumapi$reflectFailed = false;

    /**
     * Redirect terrain depth into the DU shadow map during the sun's-eye re-invoke. Runs at the same
     * {@code begin} TAIL the normals MRT uses (FBO bound, state applied), but binds our own depth-only
     * FBO instead — see {@link SodiumTerrainBackend}. Only fires while the re-invoke is active.
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$shadowBegin(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                            CallbackInfo ci) {
        if (SodiumTerrainBackend.isActive()) {
            SodiumTerrainBackend.onSodiumBegin();
        }
    }

    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$attachNormals(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                              CallbackInfo ci) {
        // During the sun's-eye re-invoke another FBO is bound; never attach the normals MRT to it.
        if (SodiumTerrainBackend.isActive()
                || elysiumapi$isTranslucent(pass) || !DUNormalBuffer.shouldCapture()) {
            return;
        }
        try {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width <= 0 || main.height <= 0) {
                return;
            }
            DUNormalBuffer.attach(main.width, main.height);
            elysiumapi$attached = true;
        } catch (Throwable t) {
            elysiumapi$attached = false;
            DUNormalBuffer.markShaderFailed("MRT attach threw: " + t.getClass().getSimpleName());
            ElysiumAPI.LOGGER.warn("[Elysium's API] Geometry-normals MRT attach failed; disabling.", t);
        }
    }

    /**
     * Attach the emissive bright-buffer at {@code COLOR_ATTACHMENT3} for the same non-translucent
     * passes, right after the normals attach (its draw-buffer map includes the normals attachment at
     * index 1, so it must only widen an already-MRT FBO). Feeds the scene-HDR bloom prefilter (P2-1).
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$attachEmissive(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                               CallbackInfo ci) {
        if (!elysiumapi$attached || !DUEmissiveBuffer.shaderReady()) {
            return;
        }
        try {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width <= 0 || main.height <= 0) {
                return;
            }
            DUEmissiveBuffer.attach(main.width, main.height);
            elysiumapi$emissiveAttached = true;
        } catch (Throwable t) {
            elysiumapi$emissiveAttached = false;
            DUEmissiveBuffer.markShaderFailed("attach threw: " + t.getClass().getSimpleName());
            ElysiumAPI.LOGGER.warn("[Elysium's API] Emissive bright-buffer attach failed; terrain "
                    + "emissive bloom disabled (terrain unaffected).", t);
        }
    }

    /**
     * P3-1 velocity: widen the MRT with the motion-vector attachment ({@code COLOR_ATTACHMENT4})
     * for the non-translucent passes. Runs after the normals/emissive attaches (declaration
     * order), so the base draw-buffer set is whatever they established. Skipped during the
     * sun's-eye re-invoke (different FBO/size).
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$attachVelocityOpaque(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                            CallbackInfo ci) {
        if (!elysiumapi$attached || !DUVelocityBuffer.shouldCapture()) {
            return;
        }
        try {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width <= 0 || main.height <= 0) {
                return;
            }
            int[] base = elysiumapi$emissiveAttached ? elysiumapi$BASE_C0_N1_E3 : elysiumapi$BASE_C0_N1;
            DUVelocityBuffer.attach(main.width, main.height, base);
            elysiumapi$velocityIndex = base.length;
        } catch (Throwable t) {
            elysiumapi$velocityIndex = -1;
            DUVelocityBuffer.markShaderFailed("attach threw: " + t.getClass().getSimpleName());
        }
    }

    /**
     * Snapshot the opaque depth just before the <b>translucent</b> terrain pass draws, so the injected
     * water fragment (see {@link SodiumShaderLoaderMixin}) can read the geometry behind the surface.
     * HEAD = before Sodium binds its own FBO/program, so the copy doesn't disturb its state.
     */
    @Inject(method = "begin", at = @At("HEAD"), require = 0)
    private void elysiumapi$captureWaterDepth(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                                  CallbackInfo ci) {
        // Skip during the sun's-eye colored re-invoke: the tint FBO is bound, not the main target.
        if (SodiumTerrainBackend.isActive() || !elysiumapi$isTranslucent(pass) || !DUWaterData.enabled
                || !DUWater.shaderReady()) {
            return;
        }
        try {
            DUWater.captureOpaqueDepth();
            DUWater.captureOpaqueColor();
        } catch (Throwable t) {
            DUWater.markFailed("depth capture threw: " + t.getClass().getSimpleName());
        }
    }

    /**
     * Bind the water uniforms (camera data, opaque-depth sampler, material params) onto
     * Sodium's now-current terrain program at the translucent {@code begin}'s TAIL. Runs whenever the
     * inject is present so {@code du_WaterEnabled} reliably turns the branch off when water
     * is disabled, rather than leaving it reading a stale binding.
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$bindWater(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                          CallbackInfo ci) {
        if (!elysiumapi$isTranslucent(pass) || !DUWater.shaderReady()) {
            return;
        }
        try {
            DUWater.bindWaterUniforms();
        } catch (Throwable t) {
            DUWater.markFailed("water bind threw: " + t.getClass().getSimpleName());
        }
    }

    /**
     * P2-8 wavy foliage: bind the sway mask + wind uniforms onto the terrain program at EVERY pass's
     * {@code begin} TAIL — plants draw in the non-translucent passes, and the sun's-eye
     * shadow re-invoke shares the program so the shadow map sways in step. Missing uniforms (inject
     * absent/failed) are silent no-ops inside {@code bindUniforms}.
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$bindFoliage(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                            CallbackInfo ci) {
        try {
            DUFoliage.bindUniforms();
        } catch (Throwable t) {
            DUFoliage.enabled = false;
        }
    }

    /**
     * Material atlas: bind the material-class texture + knobs at EVERY pass's {@code begin}
     * TAIL — the emissive tag reads it in opaque/cutout, the ice branch in translucent, and the
     * shared program means one bind covers all. Missing uniforms are silent no-ops.
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$bindMaterialAtlas(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                            CallbackInfo ci) {
        try {
            DUMaterialAtlas.bindUniforms();
        } catch (Throwable t) {
            DUMaterialAtlas.enabled = false;   // fail-soft: material system off, terrain untouched
        }
    }

    /**
     * Bind the colored-shadow flags onto the terrain program at the translucent {@code begin} TAIL.
     * Runs on every translucent pass so {@code du_ShadowPass} is reliably 0 for the normal water draw
     * and 1 only inside the nested tint re-invoke — see {@link SodiumTerrainBackend#bindColoredShadowUniforms}.
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$bindColoredShadow(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                                  CallbackInfo ci) {
        boolean translucent = elysiumapi$isTranslucent(pass);
        try {
            // Bound EVERY pass: the shared program keeps last pass's uniforms, so without a fresh
            // per-pass flag the opaque pass inherits du_SunShadowOn=1 with a one-frame-stale
            // camera-relative du_SunVP — draw-time shadows on opaque ice that slide with movement.
            SodiumTerrainBackend.bindTranslucentPassFlag(translucent);
            if (translucent) {
                SodiumTerrainBackend.bindColoredShadowUniforms();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Attach the water surface G-buffer at {@code COLOR_ATTACHMENT2} for the <b>translucent</b>
     * terrain pass, so the injected water fragment can stash its surface normal/fresnel/depth for the
     * composite-stage SSR raymarch. Gated on SSR being enabled so the MRT costs nothing when it's off.
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$attachWaterGbuf(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                                CallbackInfo ci) {
        // never attach the screen-size water G-buffer during the colored shadow re-invoke — the
        // bound FBO is the shadow-resolution tint target, so a mismatched-size COLOR_ATTACHMENT2 would make
        // it incomplete and silently drop every translucent tint write (empty colored-shadow map).
        if (SodiumTerrainBackend.isActive() || !elysiumapi$isTranslucent(pass) || !DUSsrData.enabled
                || !DUWater.shaderReady()) {
            return;
        }
        try {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width <= 0 || main.height <= 0) {
                return;
            }
            DUWaterGbuffer.attach(main.width, main.height);
            elysiumapi$waterGbufAttached = true;
        } catch (Throwable t) {
            elysiumapi$waterGbufAttached = false;
            ElysiumAPI.LOGGER.warn("[Elysium's API] Water SSR G-buffer attach failed; SSR disabled "
                    + "this frame (terrain + water unaffected).", t);
        }
    }

    /**
     * P3-1 velocity on the <b>translucent</b> pass (water verts need it most). Runs after the
     * water-gbuf attach; base set = [color] or [color, gbuf]. Blending on the velocity index is
     * disabled inside {@code attach} (the pass alpha-blends only its color output).
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$attachVelocityTranslucent(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                            CallbackInfo ci) {
        if (SodiumTerrainBackend.isActive() || !elysiumapi$isTranslucent(pass)
                || !DUVelocityBuffer.shouldCapture()) {
            return;
        }
        try {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main.width <= 0 || main.height <= 0) {
                return;
            }
            int[] base = elysiumapi$waterGbufAttached ? elysiumapi$BASE_C0_W2 : elysiumapi$BASE_C0;
            DUVelocityBuffer.attach(main.width, main.height, base);
            elysiumapi$velocityIndex = base.length;
        } catch (Throwable t) {
            elysiumapi$velocityIndex = -1;
            DUVelocityBuffer.markShaderFailed("attach threw: " + t.getClass().getSimpleName());
        }
    }

    /**
     * P3-1 velocity: bind the reprojection uniforms (prev view-proj, camera delta, jitter delta,
     * prev animated-path times) onto the terrain program at EVERY pass's {@code begin} TAIL —
     * the shared program means one bind covers opaque/cutout/translucent, and du_VelEnabled is
     * refreshed to 0 whenever capture is off. Missing uniforms are silent no-ops.
     */
    @Inject(method = "begin", at = @At("TAIL"), require = 0)
    private void elysiumapi$bindVelocity(@Coerce Object pass, @Coerce Object fog, @Coerce Object sampler,
                                            GpuBufferSlice fogBuffer, @Coerce Object texelBuffer,
                                            CallbackInfo ci) {
        try {
            DUVelocityBuffer.bindUniforms();
        } catch (Throwable ignored) {
        }
    }

    /** Restore the main FBO after the sun's-eye depth draw (end HEAD = our FBO still bound). */
    @Inject(method = "end", at = @At("HEAD"), require = 0)
    private void elysiumapi$shadowEnd(@Coerce Object pass, CallbackInfo ci) {
        if (SodiumTerrainBackend.isActive()) {
            SodiumTerrainBackend.onSodiumEnd();
        }
    }

    @Inject(method = "end", at = @At("HEAD"), require = 0)
    private void elysiumapi$detachVelocity(@Coerce Object pass, CallbackInfo ci) {
        if (elysiumapi$velocityIndex < 0) {
            return;
        }
        int idx = elysiumapi$velocityIndex;
        elysiumapi$velocityIndex = -1;
        try {
            DUVelocityBuffer.detach(idx);
        } catch (Throwable t) {
            ElysiumAPI.LOGGER.warn("[Elysium's API] Velocity G-buffer detach failed.", t);
        }
    }

    @Inject(method = "end", at = @At("HEAD"), require = 0)
    private void elysiumapi$detachNormals(@Coerce Object pass, CallbackInfo ci) {
        if (!elysiumapi$attached) {
            return;
        }
        elysiumapi$attached = false;
        try {
            DUNormalBuffer.detach();
        } catch (Throwable t) {
            ElysiumAPI.LOGGER.warn("[Elysium's API] Geometry-normals MRT detach failed.", t);
        }
    }

    @Inject(method = "end", at = @At("HEAD"), require = 0)
    private void elysiumapi$detachEmissive(@Coerce Object pass, CallbackInfo ci) {
        if (!elysiumapi$emissiveAttached) {
            return;
        }
        elysiumapi$emissiveAttached = false;
        try {
            DUEmissiveBuffer.detach();
        } catch (Throwable t) {
            ElysiumAPI.LOGGER.warn("[Elysium's API] Emissive bright-buffer detach failed.", t);
        }
    }

    @Inject(method = "end", at = @At("HEAD"), require = 0)
    private void elysiumapi$detachWaterGbuf(@Coerce Object pass, CallbackInfo ci) {
        if (!elysiumapi$waterGbufAttached) {
            return;
        }
        elysiumapi$waterGbufAttached = false;
        try {
            DUWaterGbuffer.detach();
        } catch (Throwable t) {
            ElysiumAPI.LOGGER.warn("[Elysium's API] Water SSR G-buffer detach failed.", t);
        }
    }

    /** Reflectively read {@code TerrainRenderPass.isTranslucent()}; on any failure, default to true
     * (skip capture) so we never attach MRT to a pass we can't classify. */
    @Unique
    private static boolean elysiumapi$isTranslucent(Object pass) {
        if (elysiumapi$reflectFailed || pass == null) {
            return true;
        }
        try {
            if (elysiumapi$isTranslucent == null) {
                elysiumapi$isTranslucent = pass.getClass().getMethod("isTranslucent");
            }
            return (boolean) elysiumapi$isTranslucent.invoke(pass);
        } catch (Throwable t) {
            elysiumapi$reflectFailed = true;
            DUNormalBuffer.markShaderFailed("isTranslucent() reflect failed: " + t.getClass().getSimpleName());
            return true;
        }
    }
}
