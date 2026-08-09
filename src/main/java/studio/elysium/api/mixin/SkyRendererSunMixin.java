package studio.elysium.api.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SkyRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import studio.elysium.api.render.sky.DUSkyRenderer;

/**
 * P2-10 custom sun: suppress vanilla's square 16x16 sun sprite while the DU sun-disc pass is
 * active. Gate is {@link DUSkyRenderer#customSunReplacesVanilla()} — the exact condition the disc
 * draws under — so there is never a frame with both suns or neither (Iris active, disallowed
 * dimension, or a sky-pass failure all fall back to the vanilla sprite). {@code require = 0}:
 * if the injection point vanishes in an MC update, the vanilla sun simply stays.
 */
@Mixin(SkyRenderer.class)
public class SkyRendererSunMixin {

    @Inject(method = "renderSun", at = @At("HEAD"), cancellable = true, require = 0)
    private void elysiumapi$suppressVanillaSun(float rainBrightness, PoseStack poseStack, CallbackInfo ci) {
        if (DUSkyRenderer.customSunReplacesVanilla()) {
            ci.cancel();
        }
    }

    @Inject(method = "renderMoon", at = @At("HEAD"), cancellable = true, require = 0)
    private void elysiumapi$suppressVanillaMoon(net.minecraft.world.level.MoonPhase moonPhase, float rainBrightness,
                                                    PoseStack poseStack, CallbackInfo ci) {
        if (DUSkyRenderer.customMoonReplacesVanilla()) {
            ci.cancel();
        }
    }
}
