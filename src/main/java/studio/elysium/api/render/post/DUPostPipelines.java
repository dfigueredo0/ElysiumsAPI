package studio.elysium.api.render.post;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.SourceFactor;
import com.mojang.blaze3d.shaders.UniformType;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent;
import studio.elysium.api.ElysiumAPI;

/**
 * <p>All are built on vanilla's {@code POST_PROCESSING_SNIPPET} (EMPTY vertex format, drawn
 * vertexless via {@code draw(0, 3)}) and reuse vanilla's {@code core/screenquad} fullscreen
 * vertex shader — exactly how {@code PostChain.createPass} assembles a pass. Each declares an
 * explicit no-blend color state and a disabled depth state ({@code ALWAYS_PASS}, no write) so the
 * passes don't depend on a depth attachment (the bloom targets have none).</p>
 *
 * <p>Chain order at runtime (see {@link DUPostChain}): fog → bright-extract → blur H → blur V →
 * composite.</p>
 */
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUPostPipelines {
    private DUPostPipelines() {}

    private static final ColorTargetState COLOR = ColorTargetState.DEFAULT; // no blend, write all
    private static final DepthStencilState NO_DEPTH = new DepthStencilState(CompareOp.ALWAYS_PASS, false);

    // Multiply blend: result.rgb = src.rgb * dst.rgb (srcFactor DST_COLOR, dstFactor ZERO); alpha is
    // left as the destination's (srcAlpha ZERO, dstAlpha ONE). Used by the SSAO composite to darken
    // the scene by the occlusion factor.
    private static final BlendFunction MULTIPLY =
            new BlendFunction(SourceFactor.DST_COLOR, DestFactor.ZERO, SourceFactor.ZERO, DestFactor.ONE);

    private static Identifier du(String path) {
        return Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, path);
    }

    private static RenderPipeline.Builder post(String location, String fragShader) {
        return RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                .withLocation(du("pipeline/" + location))
                .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
                .withFragmentShader(du("core/" + fragShader))
                .withColorTargetState(COLOR)
                .withDepthStencilState(NO_DEPTH);
    }

    /** Like {@link #post} but additive-blended onto the target (for composites that add light). */
    private static RenderPipeline.Builder postAdditive(String location, String fragShader) {
        return RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                .withLocation(du("pipeline/" + location))
                .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
                .withFragmentShader(du("core/" + fragShader))
                .withColorTargetState(new ColorTargetState(BlendFunction.ADDITIVE))
                .withDepthStencilState(NO_DEPTH);
    }

    /** Like {@link #post} but multiply-blended onto the target (for AO that darkens the scene). */
    private static RenderPipeline.Builder postMultiply(String location, String fragShader) {
        return RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                .withLocation(du("pipeline/" + location))
                .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
                .withFragmentShader(du("core/" + fragShader))
                .withColorTargetState(new ColorTargetState(MULTIPLY))
                .withDepthStencilState(NO_DEPTH);
    }

    // Translucent blend: result = src.rgb * src.a + dst.rgb * (1 - src.a); alpha keeps the
    // destination's. Lets the fog pass mix toward its colour without a scene copy.
    private static final BlendFunction ALPHA =
            new BlendFunction(SourceFactor.SRC_ALPHA, DestFactor.ONE_MINUS_SRC_ALPHA, SourceFactor.ZERO, DestFactor.ONE);

    /** P2 atmospheric fog: analytic height+distance fog + border fog, alpha-blended onto the scene. */
    public static final RenderPipeline FOG = RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
            .withLocation(du("pipeline/du_post_fog"))
            .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
            .withFragmentShader(du("core/du_fog"))
            .withColorTargetState(new ColorTargetState(ALPHA))
            .withDepthStencilState(NO_DEPTH)
            .withSampler("DepthSampler")
            .withSampler("CloudSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUFog", UniformType.UNIFORM_BUFFER)
            .build();

    // Premultiplied-alpha blend: result = src.rgb + dst.rgb * (1 - src.a). The cloud march
    // accumulates scatter already weighted by transmittance (premultiplied by construction), so a
    // straight-alpha blend would double-count the alpha.
    private static final BlendFunction PREMULT =
            new BlendFunction(SourceFactor.ONE, DestFactor.ONE_MINUS_SRC_ALPHA, SourceFactor.ZERO, DestFactor.ONE);

    /** Volumetric cloud march (half-res, premultiplied scatter into cloudRaw). No blend. */
    public static final RenderPipeline CLOUDS = post("du_post_clouds", "du_clouds")
            .withSampler("DepthSampler")
            .withSampler("NoiseSampler")
            .withSampler("BlueSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUCloud", UniformType.UNIFORM_BUFFER)
            .build();

    /** Cloud denoise: the same 5x5 bilateral as the composite, run half-res-to-half-res first
     *  (no blend) so the composite's second pass stacks to an effective ~9x9 — thin drifting
     *  sunlit wisps carry too much variance for one iteration + TAA. */
    public static final RenderPipeline CLOUDS_DENOISE = post("du_post_clouds_denoise", "du_clouds_composite")
            .withSampler("InSampler")
            .build();

    /** Cloud composite: upsample cloudRaw onto the main target, premultiplied blend. */
    public static final RenderPipeline CLOUDS_COMPOSITE = RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
            .withLocation(du("pipeline/du_post_clouds_composite"))
            .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
            .withFragmentShader(du("core/du_clouds_composite"))
            .withColorTargetState(new ColorTargetState(PREMULT))
            .withDepthStencilState(NO_DEPTH)
            .withSampler("InSampler")
            .build();

    /** Bloom bright-extract: keeps pixels above a luma threshold. */
    public static final RenderPipeline BRIGHT = post("du_post_bright", "du_bright")
            .withSampler("InSampler")
            .build();

    /** Separable Gaussian blur, horizontal pass (HORIZONTAL define set). */
    public static final RenderPipeline BLUR_H = post("du_post_blur_h", "du_blur")
            .withShaderDefine("HORIZONTAL")
            .withSampler("InSampler")
            .build();

    /** Separable Gaussian blur, vertical pass. */
    public static final RenderPipeline BLUR_V = post("du_post_blur_v", "du_blur")
            .withSampler("InSampler")
            .build();

    /** Final composite: (fogged) scene * tint * pulse + bloom * intensity. */
    public static final RenderPipeline COMPOSITE = post("du_post_composite", "du_post")
            .withSampler("InSampler")
            .withSampler("BloomSampler")
            .withUniform("DUFrame", UniformType.UNIFORM_BUFFER)
            .build();

    /** Debug-only: linearized grayscale depth for the Target Inspector. */
    public static final RenderPipeline DEPTHVIZ = post("du_post_depthviz", "du_depthviz")
            .withSampler("DepthSampler")
            .withUniform("DUFrame", UniformType.UNIFORM_BUFFER)
            .build();

    /** Bloom: soft-knee bright-extract from the HDR overlay (threshold from the DULook UBO). */
    public static final RenderPipeline BLOOM_PREFILTER = post("du_post_bloom_prefilter", "du_bloom_prefilter")
            .withSampler("InSampler")
            .withSampler("SceneSampler")
            .withSampler("EmissiveSampler")
            .withSampler("DepthSampler")
            .withUniform("DULook", UniformType.UNIFORM_BUFFER)
            .build();

    /** Temporal resolve (P2-2 Stage A): camera reprojection + neighborhood-clamped history blend. */
    public static final RenderPipeline TAA_RESOLVE = post("du_post_taa", "du_taa")
            .withSampler("InSampler")
            .withSampler("HistorySampler")
            .withSampler("DepthSampler")
            .withSampler("WaterMaskSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUTaa", UniformType.UNIFORM_BUFFER)
            .build();

    /** SSAO: view-space hemisphere occlusion from depth + geometry normals (+ optional Hi-Z). */
    public static final RenderPipeline SSAO = post("du_post_ssao", "du_ssao")
            .withSampler("DepthSampler")
            .withSampler("NormalSampler")
            .withSampler("HiZSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUSsao", UniformType.UNIFORM_BUFFER)
            .build();

    /** SSAO: reprojected temporal EMA of the raw AO (P2-2 Stage C), before the bilateral blur. */
    public static final RenderPipeline SSAO_TEMPORAL = post("du_post_ssao_temporal", "du_ssao_temporal")
            .withSampler("InSampler")
            .withSampler("HistorySampler")
            .withSampler("DepthSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUTaa", UniformType.UNIFORM_BUFFER)
            .withUniform("DUSsao", UniformType.UNIFORM_BUFFER)
            .build();

    /** SSAO: depth-aware (bilateral) blur of the raw AO to kill the IGN noise. */
    public static final RenderPipeline SSAO_BLUR = post("du_post_ssao_blur", "du_ssao_blur")
            .withSampler("InSampler")
            .withSampler("DepthSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .build();

    /** SSAO: multiply the blurred AO into the scene (before the additive passes). */
    public static final RenderPipeline SSAO_COMPOSITE = postMultiply("du_post_ssao_composite", "du_ssao_composite")
            .withSampler("InSampler")
            .withSampler("DepthSampler")
            .withSampler("OpaqueDepthSampler")
            .build();

    /** Hi-Z pyramid level 0: linearize the scene depth into packed RGBA8. */
    public static final RenderPipeline HIZ_INIT = post("du_post_hiz_init", "du_hiz_init")
            .withSampler("DepthSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .build();

    /** Hi-Z pyramid: min (closest) downsample of the previous level. */
    public static final RenderPipeline HIZ_DOWN = post("du_post_hiz_down", "du_hiz_down")
            .withSampler("InSampler")
            .build();

    /** Hi-Z debug viz: unpack a chosen level to grayscale for the Target Inspector. */
    public static final RenderPipeline HIZ_VIZ = post("du_post_hiz_viz", "du_hiz_viz")
            .withSampler("InSampler")
            .build();

    /** Shadow-map debug viz (Stage A): raw sun's-eye depth as grayscale for the Target Inspector. */
    public static final RenderPipeline SHADOW_VIZ = post("du_post_shadow_viz", "du_shadow_viz")
            .withSampler("DepthSampler")
            .build();

    /** Shadow apply (Stage B + Stage D colored): sample the opaque sun's-eye map per fragment, multiply-darken
     *  shadowed terrain, and tint by the translucent occluder map where one occludes a sun-lit fragment. */
    public static final RenderPipeline SHADOW_APPLY = postMultiply("du_post_shadow_apply", "du_shadow_apply")
            .withSampler("DepthSampler")
            .withSampler("NormalSampler")
            .withSampler("ShadowSampler")
            .withSampler("ColoredDepthSampler")
            .withSampler("ColoredTintSampler")
            .withSampler("EntityShadowSampler")
            .withSampler("OpaqueDepthSampler")
            .withSampler("CausticSampler")
            .withUniform("DUShadow", UniformType.UNIFORM_BUFFER)
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .build();

    /** final color grade + directional sky-tint (overwrites the composited frame). No blend. */
    public static final RenderPipeline COLOR_GRADE = post("du_post_color_grade", "du_color_grade")
            .withSampler("InSampler")
            .withSampler("DepthSampler")                              // P2-9 DoF circle of confusion
            .withSampler("LutSampler")                                // image LUT (strip 1024x32)
            .withUniform("DUGrade", UniformType.UNIFORM_BUFFER)
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUGodray", UniformType.UNIFORM_BUFFER)
            .withUniform("DUFog", UniformType.UNIFORM_BUFFER)         // near/far for depth linearize
            .build();

    /** ripple sim: advance the height field (reproject + damped wave eq + injection) into the
     * float ping-pong target. Reads the previous field; written by {@code DUWaterSim} at AfterSky. */
    public static final RenderPipeline WATER_SIM = post("du_post_water_sim", "du_water_sim")
            .withSampler("PrevField")
            .withUniform("DUWaterSim", UniformType.UNIFORM_BUFFER)
            .build();

    /** SSR: refined raymarch + sky fallback + fresnel blend + roughness + temporal accum. */
    public static final RenderPipeline SSR = post("du_post_ssr", "du_ssr")
            .withSampler("SceneColorSampler")
            .withSampler("SceneDepthSampler")
            .withSampler("WaterGbufSampler")
            .withSampler("HistorySampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUSsr", UniformType.UNIFORM_BUFFER)
            .withUniform("DUGodray", UniformType.UNIFORM_BUFFER)
            .withUniform("DUTaa", UniformType.UNIFORM_BUFFER)
            .withUniform("DUFog", UniformType.UNIFORM_BUFFER)
            .build();

    /** underwater scene fog: exp distance-tint the scene toward the underwater colour. */
    public static final RenderPipeline UNDERWATER = post("du_post_underwater", "du_underwater")
            .withSampler("InSampler")
            .withSampler("DepthSampler")
            .withSampler("ShadowSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUWaterFog", UniformType.UNIFORM_BUFFER)
            .withUniform("DUShadow", UniformType.UNIFORM_BUFFER)
            .build();

    /** god rays: sky/occlusion mask from depth, softened by atmospheric-fog inscatter (P2). */
    public static final RenderPipeline GODRAY_MASK = post("du_post_godray_mask", "du_godray_mask")
            .withSampler("DepthSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUFog", UniformType.UNIFORM_BUFFER)
            .build();

    /** god rays: radial light-scattering blur of the mask toward the sun. */
    public static final RenderPipeline GODRAY_BLUR = post("du_post_godray_blur", "du_godray_blur")
            .withSampler("InSampler")
            .withUniform("DUGodray", UniformType.UNIFORM_BUFFER)
            .build();

    /** god rays: tint by sun colour/gain and add onto the scene. */
    public static final RenderPipeline GODRAY_COMPOSITE = postAdditive("du_post_godray_composite", "du_godray_composite")
            .withSampler("InSampler")
            .withUniform("DUGodray", UniformType.UNIFORM_BUFFER)
            .build();

    // Wetness blend: result = src.rgb + dst.rgb * src.a — one pass both darkens the scene (alpha)
    // and adds the puddle shine (rgb), so no scene copy is needed.
    private static final BlendFunction WET_BLEND =
            new BlendFunction(SourceFactor.ONE, DestFactor.SRC_ALPHA, SourceFactor.ZERO, DestFactor.ONE);

    /** P2-7 weather wetness: rain-driven wet darkening + analytic puddle reflection. */
    public static final RenderPipeline WETNESS = RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
            .withLocation(du("pipeline/du_post_wetness"))
            .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
            .withFragmentShader(du("core/du_wetness"))
            .withColorTargetState(new ColorTargetState(WET_BLEND))
            .withDepthStencilState(NO_DEPTH)
            .withSampler("DepthSampler")
            .withSampler("NormalSampler")
            .withSampler("ShadowSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUShadow", UniformType.UNIFORM_BUFFER)
            .withUniform("DUWet", UniformType.UNIFORM_BUFFER)
            .withUniform("DUFog", UniformType.UNIFORM_BUFFER)
            .build();

    /** SMAA 1x (P2): edge detection (redmean + local contrast adaptation). */
    public static final RenderPipeline SMAA_EDGES = post("du_post_smaa_edges", "du_smaa_edges")
            .withSampler("InSampler")
            .build();

    /** SMAA 1x (P2): blending-weight calculation from the edges + area/search LUTs. */
    public static final RenderPipeline SMAA_WEIGHTS = post("du_post_smaa_weights", "du_smaa_weights")
            .withSampler("EdgesSampler")
            .withSampler("AreaSampler")
            .withSampler("SearchSampler")
            .build();

    /** SMAA 1x (P2): neighbourhood blend of the scene along the dominant edge axis. */
    public static final RenderPipeline SMAA_BLEND = post("du_post_smaa_blend", "du_smaa_blend")
            .withSampler("InSampler")
            .withSampler("WeightsSampler")
            .build();

    /** rim light: Fresnel edge glow from the Task 3 normals, added onto the scene. */
    public static final RenderPipeline RIM = postAdditive("du_post_rim", "du_rim")
            .withSampler("NormalSampler")
            .withSampler("DepthSampler")
            .withUniform("DUView", UniformType.UNIFORM_BUFFER)
            .withUniform("DUGodray", UniformType.UNIFORM_BUFFER)
            .build();

    /**
     * HDR foundation + bloom: tone map (exposure + ACES/Reinhard) the float HDR
     * VFX-overlay <b>plus</b> the blurred bloom, and composite it <b>additively</b> onto the pristine
     * main target. Additive (not overwrite) so the base scene is untouched and only the glow overlay
     * is added — where overlay and bloom are empty, {@code tonemap(0) == 0} adds nothing.
     */
    public static final RenderPipeline TONEMAP = RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
            .withLocation(du("pipeline/du_post_tonemap"))
            .withVertexShader(Identifier.withDefaultNamespace("core/screenquad"))
            .withFragmentShader(du("core/du_tonemap"))
            .withColorTargetState(new ColorTargetState(BlendFunction.ADDITIVE))
            .withDepthStencilState(NO_DEPTH)
            .withSampler("InSampler")
            .withSampler("BloomSampler")
            .withUniform("DULook", UniformType.UNIFORM_BUFFER)
            .build();

    @SubscribeEvent
    public static void onRegisterPipelines(RegisterRenderPipelinesEvent event) {
        event.registerPipeline(FOG);
        event.registerPipeline(CLOUDS);
        event.registerPipeline(CLOUDS_DENOISE);
        event.registerPipeline(CLOUDS_COMPOSITE);
        event.registerPipeline(BRIGHT);
        event.registerPipeline(BLUR_H);
        event.registerPipeline(BLUR_V);
        event.registerPipeline(COMPOSITE);
        event.registerPipeline(DEPTHVIZ);
        event.registerPipeline(BLOOM_PREFILTER);
        event.registerPipeline(TAA_RESOLVE);
        event.registerPipeline(SSAO_TEMPORAL);
        event.registerPipeline(SSAO);
        event.registerPipeline(SSAO_BLUR);
        event.registerPipeline(SSAO_COMPOSITE);
        event.registerPipeline(HIZ_INIT);
        event.registerPipeline(HIZ_DOWN);
        event.registerPipeline(HIZ_VIZ);
        event.registerPipeline(SHADOW_VIZ);
        event.registerPipeline(SHADOW_APPLY);
        event.registerPipeline(COLOR_GRADE);
        event.registerPipeline(WATER_SIM);
        event.registerPipeline(SSR);
        event.registerPipeline(UNDERWATER);
        event.registerPipeline(GODRAY_MASK);
        event.registerPipeline(GODRAY_BLUR);
        event.registerPipeline(GODRAY_COMPOSITE);
        event.registerPipeline(RIM);
        event.registerPipeline(WETNESS);
        event.registerPipeline(SMAA_EDGES);
        event.registerPipeline(SMAA_WEIGHTS);
        event.registerPipeline(SMAA_BLEND);
        event.registerPipeline(TONEMAP);
    }
}
