package studio.elysium.api.mixin;

import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import studio.elysium.api.render.core.DUCloudData;

/**
 * Mirrors vanilla's lightning sky flash into the volumetric clouds (interior flash). The setter
 * is public but the countdown getter is private, so {@code DUCloudData} tracks its own end-time
 * from this hook. {@code require = 0}: a missed hook just means no cloud flash.
 */
@Mixin(ClientLevel.class)
public class ClientLevelFlashMixin {

    @Inject(method = "setSkyFlashTime", at = @At("HEAD"), require = 0)
    private void elysiumapi$mirrorSkyFlash(int ticks, CallbackInfo ci) {
        DUCloudData.onSkyFlash(ticks);
    }
}
