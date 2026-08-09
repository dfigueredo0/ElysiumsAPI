package studio.elysium.api.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.ScreenEffectRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import studio.elysium.api.render.core.DUWaterData;
import studio.elysium.api.render.post.DUPostChain;

/**
 * Suppresses vanilla's underwater screen overlay — the raw 16px water sprite stretched across
 * the camera and drawn with view bobbing (the "base water texture" + bobbing seen underwater).
 * Our water stack owns the underwater look (through-water material + underwater fog pass).
 * {@code require = 0}: if the target shifts in an update, the overlay comes back instead of
 * crashing (fail-soft).
 */
@Mixin(ScreenEffectRenderer.class)
public class UnderwaterOverlaySuppressMixin {

    @Inject(method = "renderWater", at = @At("HEAD"), cancellable = true, require = 0)
    private static void elysiumapi$suppressUnderwaterOverlay(Minecraft mc, PoseStack poseStack,
                                                                 MultiBufferSource bufferSource,
                                                                 CallbackInfo ci) {
        if (DUWaterData.enabled && DUPostChain.isEnabled()) {
            ci.cancel();
        }
    }
}
