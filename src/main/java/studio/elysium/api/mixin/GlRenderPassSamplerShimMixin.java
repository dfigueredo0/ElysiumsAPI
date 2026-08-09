package studio.elysium.api.mixin;

import com.mojang.blaze3d.opengl.GlRenderPipeline;
import com.mojang.blaze3d.opengl.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.compat.DUIrisCompat;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Workaround shim for Iris on MC 26.1 (Iris issues #3137 / #2719, "Missing sampler SamplerN"):
 * 26.1's {@code GlCommandEncoder.trySetup} validates every sampler uniform the COMPILED PROGRAM
 * declares against the render pass's sampler map — but Iris binds its samplers via raw GL and
 * never fills that map, so any draw whose Iris-owned program declares a sampler the vanilla
 * render type doesn't bind (e.g. {@code entities_cutout_diffuse} with {@code Sampler1}/overlay
 * attached to {@code minecraft:pipeline/item_cutout}) throws and crashes the game.
 *
 * <p>Fix shape is the one suggested in #3137: before the draw executes, fill any missing sampler
 * map entries so validation passes. We bind the real overlay texture (the usual identity of
 * {@code Sampler1}, and a harmless 16x16 placeholder for anything else) — if Iris re-binds the
 * unit with raw GL afterward, its binding simply wins. ONLY active while an Iris shaderpack is in
 * use; zero behavior change otherwise. Delete when Iris fixes the upstream issue.</p>
 *
 * <p>{@code require = 0} fail-soft: if blaze3d reshapes, the shim silently vanishes and the
 * upstream crash resurfaces (accurately).</p>
 */
@Mixin(targets = "com.mojang.blaze3d.opengl.GlRenderPass")
public abstract class GlRenderPassSamplerShimMixin {

    @Shadow
    protected GlRenderPipeline pipeline;

    @Shadow
    @Final
    protected HashMap<String, ?> samplers;

    @Shadow
    public abstract void bindTexture(String name, GpuTextureView view, GpuSampler sampler);

    @Unique
    private static final Set<String> elysiumapi$shimLogged = ConcurrentHashMap.newKeySet();

    @Inject(method = "drawIndexed", at = @At("HEAD"), require = 0)
    private void elysiumapi$fillIrisSamplers(int baseVertex, int firstIndex, int drawCount,
                                                 int instanceCount, CallbackInfo ci) {
        if (!DUIrisCompat.shaderPackActive()) {
            return;
        }
        try {
            GlRenderPipeline p = this.pipeline;
            if (p == null || p.program() == null) {
                return;
            }
            for (Map.Entry<String, Uniform> e : p.program().getUniforms().entrySet()) {
                if (!(e.getValue() instanceof Uniform.Sampler) || samplers.containsKey(e.getKey())) {
                    continue;
                }
                GpuTextureView overlay =
                        Minecraft.getInstance().gameRenderer.overlayTexture().getTextureView();
                if (overlay == null) {
                    return;
                }
                bindTexture(e.getKey(), overlay,
                        RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                String key = e.getKey() + "@" + (p.info() != null ? p.info().getLocation() : "?");
                if (elysiumapi$shimLogged.add(key)) {
                    ElysiumAPI.LOGGER.info("[Dragon Universe] Iris sampler shim: filled missing {} "
                            + "for pipeline {} (Iris #3137 workaround).", e.getKey(),
                            p.info() != null ? p.info().getLocation() : "?");
                }
            }
        } catch (Throwable ignored) {
            // shim is best-effort; never disturb the draw
        }
    }
}
