package studio.elysium.api.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import studio.elysium.api.render.core.DUTaaData;
import studio.elysium.api.render.post.DUPostChain;

/**
 * TAA Stage B: sub-pixel projection jitter. {@code Camera.extractRenderState} is the single source
 * of {@code cameraState.projectionMatrix} — GameRenderer's level upload, Sodium's terrain matrices,
 * and the look stack's own capture (DUViewData / DUTaaData at AfterLevel) all read this field — so
 * pre-multiplying an NDC translation here ({@code clip.xy += jitter * clip.w}) jitters the whole
 * scene render and every consumer consistently. The temporal resolve then averages the jittered
 * samples into anti-aliased edges.
 *
 * <p>Not jittered (by design): the cull frustum ({@code createProjectionMatrixForCulling}, a
 * separate matrix), the GUI/hand (separate projections), and panorama captures. Jitter is gated on
 * the temporal resolve actually running — jitter without the resolve is just a visible ±half-pixel
 * wobble.</p>
 */
@Mixin(Camera.class)
public class CameraJitterMixin {

    @Inject(method = "extractRenderState", at = @At("TAIL"), require = 0)
    private void elysiumapi$jitterProjection(CameraRenderState cameraState, float cameraEntityPartialTicks,
                                                 CallbackInfo ci) {
        if (cameraState.isPanoramicMode
                || !DUTaaData.enabled || !DUTaaData.jitterEnabled || !DUPostChain.isEnabled()) {
            DUTaaData.clearJitter();
            return;
        }
        var window = Minecraft.getInstance().getWindow();
        int w = window.getWidth();
        int h = window.getHeight();
        if (w <= 0 || h <= 0) {
            DUTaaData.clearJitter();
            return;
        }
        DUTaaData.advanceJitter(w, h);
        // M = T(jitter) * M: exactly clip.xy += jitter * clip.w after projection.
        cameraState.projectionMatrix.translateLocal(DUTaaData.jitterX, DUTaaData.jitterY, 0.0F);
    }
}
