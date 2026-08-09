package studio.elysium.api.mixin;

import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import studio.elysium.api.render.core.DUCloudData;

/**
 * Suppresses vanilla's flat cloud layer while the raymarched volumetric clouds own the sky
 * (clouds on + look stack on + no Iris pack). {@code require = 0}: if the target shifts in an
 * update, vanilla clouds double-render instead of crashing (fail-soft).
 */
@Mixin(CloudRenderer.class)
public class CloudRendererSuppressMixin {

    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0)
    private void elysiumapi$suppressVanillaClouds(int color, CloudStatus status, float height,
                                                      int ticks, Vec3 camPos, long seed, float partialTick,
                                                      CallbackInfo ci) {
        if (DUCloudData.replacesVanilla()) {
            ci.cancel();
        }
    }
}
