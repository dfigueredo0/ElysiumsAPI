package studio.elysium.api.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.environment.WaterFogEnvironment;
import net.minecraft.world.attribute.EnvironmentAttributes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import studio.elysium.api.render.core.DUWaterData;
import studio.elysium.api.render.post.DUPostChain;

/**
 * Vanilla's submerged-camera fog is a short, dark shroud (WATER_FOG_END ~ 15-30 blocks, fog
 * colour = the dark biome water colour). With our water stack owning the underwater look, that
 * shroud reads as "the water is black": it swallows the scene long before our surface material
 * or absorption get a say. When the stack is active this stretches the fog end by
 * {@link DUWaterData#underwaterClarity} (colour stays vanilla — a sky-lifted colour was tried
 * and blew the whole submerged scene out to solid cyan). {@code require = 0}: if the target
 * shifts in an update, vanilla fog comes back instead of crashing (fail-soft).
 */
@Mixin(WaterFogEnvironment.class)
public class WaterFogClarityMixin {

    @Inject(method = "setupFog", at = @At("TAIL"), require = 0)
    private void elysiumapi$stretchWaterFog(FogData fog, Camera camera, ClientLevel level,
                                                float renderDistance, DeltaTracker deltaTracker,
                                                CallbackInfo ci) {
        if (!DUWaterData.enabled || !DUPostChain.isEnabled()) {
            return;
        }
        // Recompute the end from the attribute rather than scaling fog.environmentalEnd:
        // vanilla has already folded in the player's water-vision "eyes adjust" ramp
        // (0.25 -> 1 over seconds), which the stretch would amplify into a visible
        // fog-fades-in-then-clears wobble on every dive.
        float pt = deltaTracker.getGameTimeDeltaPartialTick(false);
        float end = camera.attributeProbe().getValue(
                EnvironmentAttributes.WATER_FOG_END_DISTANCE, pt) * DUWaterData.underwaterClarity;
        fog.environmentalEnd = end;
        fog.skyEnd = end;
        fog.cloudEnd = end;
    }
}
