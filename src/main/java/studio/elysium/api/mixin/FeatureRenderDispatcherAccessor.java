package studio.elysium.api.mixin;

import net.minecraft.client.renderer.feature.CustomFeatureRenderer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.ModelPartFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * P2-4 entity shadows: access to the individual feature renderers so {@code DUEntityShadow} can
 * flush a hand-picked subset of the collected nodes sun's-eye. {@code renderSolidFeatures()} is NOT
 * usable for the shadow pass: it also renders PARTICLES, whose renderer drives its own render pass
 * that ignores the output overrides — the second flush splattered light-space particle sprites
 * onto the main frame ("green stars"). And the solid pass alone misses PLAYERS, whose skin renders
 * with translucent render types (which still write depth — fine for a shadow map).
 */
@Mixin(FeatureRenderDispatcher.class)
public interface FeatureRenderDispatcherAccessor {

    @Accessor("modelFeatureRenderer")
    ModelFeatureRenderer elysiumapi$modelFeatureRenderer();

    @Accessor("modelPartFeatureRenderer")
    ModelPartFeatureRenderer elysiumapi$modelPartFeatureRenderer();

    @Accessor("itemFeatureRenderer")
    ItemFeatureRenderer elysiumapi$itemFeatureRenderer();

    @Accessor("customFeatureRenderer")
    CustomFeatureRenderer elysiumapi$customFeatureRenderer();
}
