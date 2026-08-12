package studio.elysium.api.render.sky;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.shaders.UniformType;
import net.minecraft.resources.Identifier;
import net.minecraft.client.renderer.RenderPipelines;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent;
import studio.elysium.api.ElysiumAPI;

/**
 * Fullscreen sky-layer pipelines. Each reuses the {@code POST_PROCESSING_SNIPPET} +
 * vanilla {@code core/screenquad} fullscreen-triangle vertex shader (same as the post chain) with
 * its own procedural fragment shader, declares the two sky UBOs, disables depth (so terrain still
 * draws over the sky), and picks a blend mode appropriate to the layer.
 */
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUSkyPipelines {
    private DUSkyPipelines() {}

    private static final DepthStencilState NO_DEPTH = new DepthStencilState(CompareOp.ALWAYS_PASS, false);

    private static RenderPipeline.Builder base(String location, String frag, BlendFunction blend) {
        return RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                .withLocation(Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "pipeline/" + location))
                .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
                .withFragmentShader(Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "core/" + frag))
                .withUniform("DUSkyView", UniformType.UNIFORM_BUFFER)
                .withUniform("DUSkyLayer", UniformType.UNIFORM_BUFFER)
                .withColorTargetState(new ColorTargetState(blend))
                .withDepthStencilState(NO_DEPTH);
    }

    private static RenderPipeline build(String location, String frag, BlendFunction blend) {
        return base(location, frag, blend).build();
    }

    private static RenderPipeline buildSampled(String location, String frag, BlendFunction blend) {
        return base(location, frag, blend).withSampler("Sampler0").build();
    }

    /** Fullscreen additive pass driven by DUSkyView alone (no per-layer params) — P2-10 Sky FX. */
    private static RenderPipeline viewOnly(String location, String frag) {
        return RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                .withLocation(Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "pipeline/" + location))
                .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
                .withFragmentShader(Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "core/" + frag))
                .withUniform("DUSkyView", UniformType.UNIFORM_BUFFER)
                .withColorTargetState(new ColorTargetState(BlendFunction.ADDITIVE))
                .withDepthStencilState(NO_DEPTH)
                .build();
    }

    /** P2-10 custom sun: disc + halo. */
    public static final RenderPipeline SUN = viewOnly("du_sky_sun", "du_sky_sun");
    /** P2-10 custom moon: disc + procedural phase crescent. */
    public static final RenderPipeline MOON = viewOnly("du_sky_moon", "du_sky_moon");
    /** P2-10 aurora curtains. */
    public static final RenderPipeline AURORA = viewOnly("du_sky_aurora", "du_sky_aurora");

    public static final RenderPipeline STARFIELD = build("du_sky_stars", "du_sky_stars", BlendFunction.ADDITIVE);
    public static final RenderPipeline NEBULA = build("du_sky_nebula", "du_sky_nebula", BlendFunction.ADDITIVE);
    /** P3-2: samples the sky-view LUT (needs the DUAtmo params UBO alongside the layer UBOs). */
    public static final RenderPipeline ATMOSPHERE = base("du_sky_atmosphere", "du_sky_atmosphere", BlendFunction.TRANSLUCENT)
            .withUniform("DUAtmo", UniformType.UNIFORM_BUFFER)
            .withSampler("SkyViewSampler")
            .build();

    // P3-2 LUT generation passes (fullscreen, no blend — each fully overwrites its small target).
    private static RenderPipeline.Builder lutGen(String name) {
        return RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                .withLocation(Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "pipeline/" + name))
                .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
                .withFragmentShader(Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "core/" + name))
                .withUniform("DUAtmo", UniformType.UNIFORM_BUFFER)
                .withColorTargetState(ColorTargetState.DEFAULT)   // no blend, write all
                .withDepthStencilState(NO_DEPTH);
    }

    public static final RenderPipeline ATMO_TRANSMITTANCE = lutGen("du_atmo_transmittance").build();
    public static final RenderPipeline ATMO_MULTISCATTER = lutGen("du_atmo_multiscatter")
            .withSampler("TransSampler")
            .build();
    public static final RenderPipeline ATMO_SKYVIEW = lutGen("du_atmo_skyview")
            .withSampler("TransSampler")
            .withSampler("MsSampler")
            .build();
    /** Slice 2: aerial-perspective atlas (needs the frame's ray matrix from DUSkyView). */
    public static final RenderPipeline ATMO_AERIAL = lutGen("du_atmo_aerial")
            .withUniform("DUSkyView", UniformType.UNIFORM_BUFFER)
            .withSampler("TransSampler")
            .withSampler("MsSampler")
            .build();
    public static final RenderPipeline TEXTURE_ADDITIVE = buildSampled("du_sky_tex_add", "du_sky_texture", BlendFunction.ADDITIVE);
    public static final RenderPipeline TEXTURE_ALPHA = buildSampled("du_sky_tex_alpha", "du_sky_texture", BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA);
    public static final RenderPipeline CUBEMAP_ADDITIVE = buildSampled("du_sky_cube_add", "du_sky_cubemap", BlendFunction.ADDITIVE);
    public static final RenderPipeline CUBEMAP_ALPHA = buildSampled("du_sky_cube_alpha", "du_sky_cubemap", BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA);

    public static RenderPipeline forLayer(DUSkyLayer layer) {
        return switch (layer.type) {
            case STARFIELD -> STARFIELD;
            case NEBULA -> NEBULA;
            case ATMOSPHERE -> ATMOSPHERE;
            case TEXTURE -> layer.additive ? TEXTURE_ADDITIVE : TEXTURE_ALPHA;
            case CUBEMAP -> layer.additive ? CUBEMAP_ADDITIVE : CUBEMAP_ALPHA;
        };
    }

    @SubscribeEvent
    public static void onRegisterPipelines(RegisterRenderPipelinesEvent event) {
        event.registerPipeline(SUN);
        event.registerPipeline(MOON);
        event.registerPipeline(AURORA);
        event.registerPipeline(STARFIELD);
        event.registerPipeline(NEBULA);
        event.registerPipeline(ATMOSPHERE);
        event.registerPipeline(ATMO_TRANSMITTANCE);
        event.registerPipeline(ATMO_MULTISCATTER);
        event.registerPipeline(ATMO_SKYVIEW);
        event.registerPipeline(ATMO_AERIAL);
        event.registerPipeline(TEXTURE_ADDITIVE);
        event.registerPipeline(TEXTURE_ALPHA);
        event.registerPipeline(CUBEMAP_ADDITIVE);
        event.registerPipeline(CUBEMAP_ALPHA);
    }
}
