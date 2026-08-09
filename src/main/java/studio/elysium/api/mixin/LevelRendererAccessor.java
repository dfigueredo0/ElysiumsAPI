package studio.elysium.api.mixin;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * P2-4 entity shadows: access to the feature dispatcher (holds this frame's collected entity /
 * block-entity submit nodes — non-destructively re-flushable until {@code clearSubmitNodes}) and
 * the render buffers (the vertex buffer source the flush tessellates into).
 */
@Mixin(LevelRenderer.class)
public interface LevelRendererAccessor {

    @Accessor("featureRenderDispatcher")
    FeatureRenderDispatcher elysiumapi$featureRenderDispatcher();

    @Accessor("renderBuffers")
    RenderBuffers elysiumapi$renderBuffers();
}
