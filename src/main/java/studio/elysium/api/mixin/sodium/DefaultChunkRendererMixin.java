package studio.elysium.api.mixin.sodium;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.textures.GpuSampler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import studio.elysium.api.render.post.DUPlanarReflection;
import studio.elysium.api.render.post.DUShadowPass;

/**
 * Drives the DU shadow stack's sun's-eye geometry pass (Stage A). Sodium's
 * {@code DefaultChunkRenderer.render(matrices, …)} takes its view-projection as a parameter, so a
 * second pass from the light's POV is just that method re-invoked with a light-space matrix — see
 * {@link DUShadowPass}. We fire it from the TAIL of the frame's first non-translucent (opaque)
 * terrain {@code render()}, reusing that call's own visible-section lists / camera / fog / sampler.
 *
 * <p>All Sodium params are taken via {@link Coerce} (the project never links Sodium types — the same
 * soft-compat approach as the normals/water mixins). {@code require = 0} so a renamed method on a
 * newer Sodium silently no-ops; {@link DUShadowPass} is fail-soft on any reflection/GL error.</p>
 *
 * <p>Signature targets Sodium 0.9.x: {@code render(matrices, commandList, renderLists, pass, camera,
 * fog, useBlockFaceCulling, sampler, fogBuffer, texelBuffer)} — 0.9 appended the {@code GpuBufferSlice}
 * fog buffer + {@code GlTexelBuffer}. On 0.8.x (8-arg render) this injects no-ops → no shadows.</p>
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer", remap = false)
public class DefaultChunkRendererMixin {

    /**
     * Ice self-depth into the MAIN map — at HEAD, i.e. BEFORE the normal translucent draw. The
     * draw-time ICE_BODY shadow samples the map DURING that draw; written at TAIL the ice texels
     * were one frame stale, and the camera-relative light space made the error equal to the camera
     * delta — ice-face shadows breathed with movement and cast shadows split off while approaching.
     *
     * <p>The Stage-D COLORED re-invoke must NOT run here: tried 2026-07-22, and rebuilding the
     * camera's sorted-translucent batches before the camera's own draw broke that draw (ice rendered
     * vanilla-transparent — entities/seabed visible through it, no ice fog/shadows/G-buffer). It
     * stays at TAIL; the draw-time colored lookup compensates for the one-frame lag by projecting
     * through the VP the map was actually drawn with ({@code du_ColoredVP}, camera-shift-adjusted —
     * the same pattern that keeps the entity map stable).</p>
     */
    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void elysiumapi$iceDepthPass(@Coerce Object matrices, @Coerce Object commandList,
                                             @Coerce Object renderLists, @Coerce Object renderPass,
                                             @Coerce Object camera, @Coerce Object fog, boolean sort,
                                             GpuSampler sampler, GpuBufferSlice fogBuffer,
                                             @Coerce Object texelBuffer, CallbackInfo ci) {
        if (DUShadowPass.isActive() || DUPlanarReflection.isActive()) {
            return;
        }
        if (DUShadowPass.isTranslucent(renderPass) && DUShadowPass.isEnabled()
                && DUShadowPass.iceCastsDepth) {
            DUShadowPass.renderTranslucentFromSun(this, matrices, commandList, renderLists, renderPass,
                    camera, fog, sort, sampler, fogBuffer, texelBuffer, true);
        }
    }

    @Inject(method = "render", at = @At("TAIL"), require = 0)
    private void elysiumapi$shadowPass(@Coerce Object matrices, @Coerce Object commandList,
                                           @Coerce Object renderLists, @Coerce Object renderPass,
                                           @Coerce Object camera, @Coerce Object fog, boolean sort,
                                           GpuSampler sampler, GpuBufferSlice fogBuffer,
                                           @Coerce Object texelBuffer, CallbackInfo ci) {
        // Reentrancy: our own re-invokes (shadow AND planar) also reach this TAIL — never recurse.
        if (DUShadowPass.isActive() || DUPlanarReflection.isActive()) {
            return;
        }
        // Fire on each non-translucent terrain pass — opaque (solid) AND cutout (foliage), so leaves
        // cast dappled shade. The pass clears its depth once per frame and accumulates the rest.
        if (DUShadowPass.isTranslucent(renderPass)) {
            if (DUShadowPass.isEnabled() && DUShadowPass.isColoredEnabled()) {
                // Stage D (colored shadows): translucent occluder depth + tint into the SECOND target.
                // TAIL, not HEAD — see the iceDepthPass javadoc: the batch rebuild before the camera's
                // own translucent draw broke that draw. One-frame lag is compensated at the consumer
                // (du_ColoredVP = the VP this map is drawn with, camera-shift-adjusted next frame).
                DUShadowPass.renderTranslucentFromSun(this, matrices, commandList, renderLists, renderPass,
                        camera, fog, sort, sampler, fogBuffer, texelBuffer, false);
            }
            return;
        }
        if (DUShadowPass.isEnabled()) {
            DUShadowPass.renderFromSun(this, matrices, commandList, renderLists, renderPass, camera, fog,
                    sampler, fogBuffer, texelBuffer);
        }
        // Planar reflection: mirrored-camera re-invoke into the reflection FBO (opaque + cutout).
        if (DUPlanarReflection.isEnabled()) {
            DUPlanarReflection.renderReflection(this, matrices, commandList, renderLists, renderPass,
                    camera, fog, sampler, fogBuffer, texelBuffer);
        }
    }

    /**
     * Defeat Sodium's per-section <b>camera</b>-facing cull during the sun's-eye re-invoke. Sodium draws
     * only the quads facing the camera (an occlusion optimization); reused for the light POV that drops
     * every face not pointing at the camera — but a shadow caster occludes with its <i>sun</i>-facing
     * faces. So while the shadow pass is active, return "all faces" ({@code -1}); {@code fillCommandBuffer}
     * uses {@code getVisibleFaces(...) & sliceMask}, and {@code -1 & sliceMask == sliceMask}, i.e. every
     * face the section actually has. The normal camera render is untouched (gated on {@link DUShadowPass#isActive}).
     *
     * <p>This is the per-<i>face</i> counterpart to the own-visible-set gather (which fixed per-<i>section</i>
     * selection). Without it, a caster only shadows when its sun-facing side happens to face the camera, so
     * thin/short casters and the lower faces of tall columns silently drop their ground shadow. {@code require = 0}
     * → a renamed method on a newer Sodium silently falls back to the cull (bug returns, no crash).</p>
     */
    @Inject(method = "getVisibleFaces", at = @At("HEAD"), cancellable = true, require = 0)
    private static void elysiumapi$allFacesForShadow(int camX, int camY, int camZ, int secX, int secY,
                                                         int secZ, CallbackInfoReturnable<Integer> cir) {
        // Also -1 during the planar re-invoke: the mirrored view needs faces the camera cull drops
        // (e.g. undersides seen from below the plane).
        if (DUShadowPass.isActive() || DUPlanarReflection.isActive()) {
            cir.setReturnValue(-1);
        }
    }
}
