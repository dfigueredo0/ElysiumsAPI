package studio.elysium.api.render.debug;

import studio.elysium.api.ElysiumAPI;
import imgui.ImGui;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import net.minecraft.client.Minecraft;
import org.joml.Vector3f;
import studio.elysium.api.render.vfx.DUVFX;
import studio.elysium.api.render.DUScreenShake;
import studio.elysium.api.render.core.DUCloudData;
import studio.elysium.api.render.core.DUFogData;
import studio.elysium.api.render.core.DUMaterialAtlas;
import studio.elysium.api.render.core.DUPresets;
import studio.elysium.api.render.core.DUFrameData;
import studio.elysium.api.render.core.DUGodrayData;
import studio.elysium.api.render.core.DUGradeData;
import studio.elysium.api.render.core.DUSsaoData;
import studio.elysium.api.render.core.DUTaaData;
import studio.elysium.api.render.core.DUSsrData;
import studio.elysium.api.render.core.DUWaterData;
import studio.elysium.api.render.core.DUWetData;
import studio.elysium.api.render.core.DULookData;
import studio.elysium.api.render.water.DUWater;
import studio.elysium.api.render.foliage.DUFoliage;
import studio.elysium.api.render.water.DUWaterSim;
import studio.elysium.api.render.post.DUEmissiveBuffer;
import studio.elysium.api.render.post.DUPlanarReflection;
import studio.elysium.api.render.post.DUPostChain;
import studio.elysium.api.render.post.DUShadowPass;
import studio.elysium.api.render.core.DUShadowData;
import studio.elysium.api.render.sky.DUSkyLayer;
import studio.elysium.api.render.sky.DUSkyRenderer;
import studio.elysium.api.render.sky.DUSkybox;
import studio.elysium.api.render.sky.planet.DUPlanetRenderer;
import net.minecraft.resources.Identifier;
import studio.elysium.api.planet.PlanetDef;
import studio.elysium.api.planet.PlanetRegistry;
import studio.elysium.api.render.vfx.beam.*;
import studio.elysium.api.render.vfx.bolt.BoltConfig;
import studio.elysium.api.render.vfx.bolt.DUBolts;
import studio.elysium.api.render.vfx.DUEmissiveDemo;
import studio.elysium.api.render.vfx.DUWorldRenderer;

import java.util.ArrayList;
import java.util.List;

public final class DUDebugWindows {
    private static final float[] fog = { 0F };
    private static final float[] bloom = { 1F };
    private static final float[] sky = { 1F, 1F, 1F };

    // HDR look stack
    private static final float[] exposure = { DULookData.exposure };
    private static final ImInt tonemapOp = new ImInt(DULookData.operator);
    private static final String[] TONEMAP_OPS = { "Reinhard", "ACES (filmic)" };

    // Bloom
    private static final float[] bloomThreshold = { DULookData.bloomThreshold };
    private static final float[] bloomIntensity = { DULookData.bloomIntensity };
    private static final int[] bloomRadius = { DULookData.bloomRadius };
    private static final float[] sceneBloomThreshold = { DULookData.sceneBloomThreshold };
    private static final float[] sceneBloomStrength = { DULookData.sceneBloomStrength };
    private static final float[] emissiveBloomStrength = { DULookData.emissiveBloomStrength };
    private static final float[] taaBlend = { DUTaaData.blendFactor };
    private static final float[] taaOffcenter = { DUTaaData.offcenterRejection };
    private static final float[] taaWaterDamp = { DUTaaData.waterDamp };
    private static final float[] taaJitterScale = { DUTaaData.jitterScale };

    // God rays + rim light
    private static final ImBoolean godrayEnabled = new ImBoolean(DUGodrayData.godrayEnabled);
    private static final float[] godrayIntensity = { DUGodrayData.intensity };
    private static final float[] godrayDensity = { DUGodrayData.density };
    private static final float[] godrayDecay = { DUGodrayData.decay };
    private static final float[] godrayWeight = { DUGodrayData.weight };
    private static final int[] godraySamples = { DUGodrayData.sampleCount };
    private static final float[] godrayColor = { DUGodrayData.sunColor.x, DUGodrayData.sunColor.y, DUGodrayData.sunColor.z };
    private static final ImBoolean rimEnabled = new ImBoolean(DUGodrayData.rimEnabled);
    private static final float[] rimStrength = { DUGodrayData.rimStrength };
    private static final float[] rimPower = { DUGodrayData.rimPower };
    private static final float[] rimColor = { DUGodrayData.rimColor.x, DUGodrayData.rimColor.y, DUGodrayData.rimColor.z };
    private static final ImBoolean silverEnabled = new ImBoolean(DUGodrayData.silverEnabled);
    private static final float[] silverStrength = { DUGodrayData.silverStrength };
    private static final float[] silverPower = { DUGodrayData.silverPower };
    private static final float[] silverScatter = { DUGodrayData.silverScatterPower };
    private static final float[] silverColor = { DUGodrayData.silverColor.x, DUGodrayData.silverColor.y, DUGodrayData.silverColor.z };
    // Color grade
    private static final ImBoolean gradeEnabled = new ImBoolean(DUGradeData.enabled);
    private static final ImBoolean gradeLutOn = new ImBoolean(DUGradeData.lutEnabled);
    private static final float[] gradeLutStrength = { DUGradeData.lutStrength };
    private static final ImInt gradeLutIndex = new ImInt(DUGradeData.lutIndex);
    /** Order matches DUPostChain.GRADE_LUTS. */
    private static final String[] GRADE_LUT_NAMES = { "Identity (neutral)", "Teal-Orange" };
    private static final float[] gradeContrast = { DUGradeData.contrast };
    private static final float[] gradeSaturation = { DUGradeData.saturation };
    private static final float[] gradeTemperature = { DUGradeData.temperature };
    private static final float[] gradeTint = { DUGradeData.tint };
    private static final float[] gradeLift = { DUGradeData.lift.x, DUGradeData.lift.y, DUGradeData.lift.z };
    private static final float[] gradeGamma = { DUGradeData.gamma.x, DUGradeData.gamma.y, DUGradeData.gamma.z };
    private static final float[] gradeGain = { DUGradeData.gain.x, DUGradeData.gain.y, DUGradeData.gain.z };
    private static final ImBoolean gradeSkyEnabled = new ImBoolean(DUGradeData.skyEnabled);
    private static final float[] gradeSkyStrength = { DUGradeData.skyStrength };
    private static final float[] gradeSkyWarm = { DUGradeData.skyWarm.x, DUGradeData.skyWarm.y, DUGradeData.skyWarm.z };
    private static final float[] gradeSkyCool = { DUGradeData.skyCool.x, DUGradeData.skyCool.y, DUGradeData.skyCool.z };
    private static final ImBoolean gradeSkyFromDim = new ImBoolean(DUGradeData.skyFromDimension);
    private static final float[] gradeSkyDimScale = { DUGradeData.skyDimScale };

    private static final ImBoolean ssaoEnabled = new ImBoolean(DUSsaoData.ssaoEnabled);
    private static final ImBoolean ssaoHiZ = new ImBoolean(DUSsaoData.hiZEnabled);
    private static final float[] ssaoHiZLodBias = { DUSsaoData.hiZLodBias };
    private static final float[] ssaoRadius = { DUSsaoData.radius };
    private static final float[] ssaoBias = { DUSsaoData.bias };
    private static final float[] ssaoIntensity = { DUSsaoData.intensity };
    private static final float[] ssaoPower = { DUSsaoData.power };
    private static final int[] ssaoSamples = { DUSsaoData.sampleCount };
    // Custom sun/moon + aurora (P2-10)
    private static final float[] sunPathRotation = { DUFrameData.sunPathRotationDeg };
    private static final float[] sunDiscColor = { DUSkyRenderer.sunColor.x, DUSkyRenderer.sunColor.y, DUSkyRenderer.sunColor.z };
    private static final float[] sunDiscRadius = { DUSkyRenderer.sunRadiusDeg };
    private static final float[] sunDiscSoft = { DUSkyRenderer.sunEdgeSoftness };
    private static final float[] sunDiscGlow = { DUSkyRenderer.sunGlow };
    private static final float[] moonDiscColor = { DUSkyRenderer.moonColor.x, DUSkyRenderer.moonColor.y, DUSkyRenderer.moonColor.z };
    private static final float[] moonDiscRadius = { DUSkyRenderer.moonRadiusDeg };
    private static final float[] moonDiscSoft = { DUSkyRenderer.moonEdgeSoftness };
    private static final float[] moonDiscGlow = { DUSkyRenderer.moonGlow };
    private static final float[] auroraStrength = { DUSkyRenderer.auroraStrength };
    private static final float[] auroraScale = { DUSkyRenderer.auroraScale };
    private static final float[] auroraSpeed = { DUSkyRenderer.auroraSpeed };
    private static final float[] auroraColA = { DUSkyRenderer.auroraColorA.x, DUSkyRenderer.auroraColorA.y, DUSkyRenderer.auroraColorA.z };
    private static final float[] auroraColB = { DUSkyRenderer.auroraColorB.x, DUSkyRenderer.auroraColorB.y, DUSkyRenderer.auroraColorB.z };
    private static final float[] auroraColC = { DUSkyRenderer.auroraColorC.x, DUSkyRenderer.auroraColorC.y, DUSkyRenderer.auroraColorC.z };
    private static final int[] auroraSteps = { DUSkyRenderer.auroraSteps };
    private static final float[] auroraHeight = { DUSkyRenderer.auroraHeight };
    private static final float[] auroraThickness = { DUSkyRenderer.auroraThickness };
    private static final float[] auroraBottomFade = { DUSkyRenderer.auroraBottomFade };
    private static final float[] auroraTilt = { DUSkyRenderer.auroraTilt };
    private static final float[] auroraAxisYaw = { DUSkyRenderer.auroraAxisYaw };
    private static final int[] auroraBands = { DUSkyRenderer.auroraBands };
    private static final float[] auroraBandSpacing = { DUSkyRenderer.auroraBandSpacing };
    private static final float[] auroraWaveAmp = { DUSkyRenderer.auroraWaveAmp };
    private static final float[] auroraWaveLen = { DUSkyRenderer.auroraWaveLen };
    private static final float[] auroraWidth = { DUSkyRenderer.auroraWidth };
    private static final float[] auroraStop1 = { DUSkyRenderer.auroraStop1 };
    private static final float[] auroraStop2 = { DUSkyRenderer.auroraStop2 };
    // Cinematic FX (P2-9)
    private static final float[] cineVignette = { DUGradeData.vignetteStrength };
    private static final float[] cineVignettePow = { DUGradeData.vignettePower };
    private static final float[] cineGrain = { DUGradeData.grainStrength };
    private static final float[] cineCa = { DUGradeData.caStrength };
    private static final float[] cineDofFocus = { DUGradeData.dofFocus };
    private static final float[] cineDofRange = { DUGradeData.dofRange };
    private static final float[] cineDofRadius = { DUGradeData.dofMaxRadius };
    // Wavy foliage (P2-8)
    private static final imgui.type.ImString presetName = new imgui.type.ImString(64);
    private static String presetStatus = null;
    private static String presetOverwrite = null;
    private static final float[] folStrength = { DUFoliage.strength };
    private static final float[] matIceFog = { DUMaterialAtlas.iceFogDensity };
    private static final float[] matIceAlphaMin = { DUMaterialAtlas.iceAlphaMin };
    private static final float[] matIceAlphaMax = { DUMaterialAtlas.iceAlphaMax };
    private static final float[] matIceRefl = { DUMaterialAtlas.iceReflectivity };
    private static final float[] planarOffset = { DUPlanarReflection.planeOffset };
    private static final float[] planarDistort = { DUPlanarReflection.distort };
    private static final float[] planarStrength = { DUPlanarReflection.strength };
    private static final float[] matIceColor = { DUMaterialAtlas.iceDeepColor[0],
            DUMaterialAtlas.iceDeepColor[1], DUMaterialAtlas.iceDeepColor[2] };
    private static final float[] folSpeed = { DUFoliage.speed };
    private static final float[] folRainBoost = { DUFoliage.rainBoost };
    // Weather wetness (P2-7)
    private static final float[] wetOverride = { DUWetData.wetnessOverride };
    private static final float[] wetDarken = { DUWetData.wetDarken };
    private static final float[] wetPuddleCov = { DUWetData.puddleCoverage };
    private static final float[] wetPuddleScale = { DUWetData.puddleScale };
    private static final float[] wetGloss = { DUWetData.glossStrength };
    private static final float[] wetSpecPower = { DUWetData.specPower };
    private static final int[] wetDrops = { DUWetData.rainDropsPerTick };
    private static final float[] wetDropStrength = { DUWetData.rainDropStrength };
    private static final float[] wetDropRadius = { DUWetData.rainDropRadius };

    // Atmospheric fog (P2)
    // Volumetric clouds
    private static final ImBoolean cloudEnabled = new ImBoolean(DUCloudData.enabled);
    private static final float[] cloudBase = { DUCloudData.baseAltitude };
    private static final float[] cloudTop = { DUCloudData.topAltitude };
    private static final float[] cloudCoverage = { DUCloudData.coverage };
    private static final float[] cloudDensity = { DUCloudData.density };
    private static final float[] cloudNoiseScale = { DUCloudData.noiseScale };
    private static final int[] cloudSteps = { DUCloudData.maxSteps };
    private static final float[] cloudMaxDist = { DUCloudData.maxDistance };
    private static final float[] cloudPhaseG = { DUCloudData.phaseG };
    private static final float[] cloudSunIntensity = { DUCloudData.sunIntensity };
    private static final float[] cloudAmbientK = { DUCloudData.ambientK };
    private static final float[] cloudPowder = { DUCloudData.powderK };
    private static final float[] cloudMultiK = { DUCloudData.multiK };
    private static final float[] cloudWindSpeed = { DUCloudData.windSpeed };
    private static final float[] cloudWindShear = { DUCloudData.windShear };
    private static final float[] cloudDistFade = { DUCloudData.distFadeStart };
    private static final float[] cloudDissolve = { DUCloudData.dissolveReach };
    private static final float[] cloudAltPenalty = { DUCloudData.altPenaltyK };
    private static final float[] cloudDetailLod = { DUCloudData.detailLod };
    private static final float[] cloudBillow = { DUCloudData.billowMix };
    private static final float[] cloudEdgeWidth = { DUCloudData.edgeWidth };
    private static final float[] cloudShapeWarp = { DUCloudData.shapeWarp };
    private static final float[] cloudJitterAmp = { DUCloudData.jitterAmplitude };

    private static final ImBoolean fogEnabled = new ImBoolean(DUFogData.enabled);
    private static final float[] fogDensitySlider = { DUFogData.density };
    private static final float[] fogFalloff = { DUFogData.heightFalloff };
    private static final float[] fogBaseHeight = { DUFogData.baseHeight };
    private static final float[] fogBorderStart = { DUFogData.borderStart };
    private static final float[] fogBorderEnd = { DUFogData.borderEnd };
    private static final float[] fogBaseColor = { DUFogData.baseColor.x, DUFogData.baseColor.y, DUFogData.baseColor.z };
    private static final ImBoolean fogAtmoTint = new ImBoolean(DUFogData.atmosphereTint);
    private static final float[] fogWarmPower = { DUFogData.warmPower };
    private static final float[] fogRainBoost = { DUFogData.rainBoost };
    private static final float[] fogNightFloor = { DUFogData.nightFloor };
    private static final float[] fogSkyAmount = { DUFogData.skyFogAmount };
    private static final float[] fogGodray = { DUFogData.godrayCoupling };
    // Water
    private static final ImBoolean waterEnabled = new ImBoolean(DUWaterData.enabled);
    private static final ImBoolean waterProbe = new ImBoolean(DUWaterData.debugProbe);
    private static final float[] waterAlphaK = { DUWaterData.alphaK };
    private static final float[] waterAlphaMin = { DUWaterData.alphaMin };
    private static final float[] waterAlphaMax = { DUWaterData.alphaMax };
    private static final float[] waterFogDensity = { DUWaterData.fogDensity };
    private static final float[] waterDeep = { DUWaterData.deepColor.x, DUWaterData.deepColor.y, DUWaterData.deepColor.z };
    private static final float[] waterShallow = { DUWaterData.shallowColor.x, DUWaterData.shallowColor.y, DUWaterData.shallowColor.z };
    private static final float[] waterFoamWidth = { DUWaterData.foamWidth };
    private static final float[] waterFoam = { DUWaterData.foamColor.x, DUWaterData.foamColor.y, DUWaterData.foamColor.z };
    private static final float[] waterF0 = { DUWaterData.fresnelF0 };
    private static final float[] waterGlint = { DUWaterData.glint };
    private static final float[] waterNormalScale = { DUWaterData.normalScale };
    private static final float[] waterNormalStrength = { DUWaterData.normalStrength };
    private static final float[] waterRegionalVar = { DUWaterData.regionalVariation };
    private static final float[] waterReflectivity = { DUWaterData.reflectivity };
    private static final float[] waterBiomeTint = { DUWaterData.biomeTint };
    private static final float[] waterAbsorption = { DUWaterData.absorptionScale };
    private static final float[] waterScatterBright = { DUWaterData.scatterBright };
    private static final float[] waterBehindLift = { DUWaterData.behindLift };
    private static final float[] waterCaustic = { DUShadowData.causticStrength };
    private static final float[] waterShafts = { DUWaterData.shaftStrength };
    private static final float[] waterNormalSpeed = { DUWaterData.normalSpeed };
    private static final ImBoolean waterWaves = new ImBoolean(DUWaterData.wavesEnabled);
    private static final float[] waterWaveAmp = { DUWaterData.waveAmplitude };
    private static final float[] waterWaveLen = { DUWaterData.waveLength };
    private static final float[] waterWaveSpeed = { DUWaterData.waveSpeed };
    private static final float[] waterWaveSteep = { DUWaterData.waveSteepness };
    private static final float[] waterUnderColor = { DUWaterData.underColor.x, DUWaterData.underColor.y, DUWaterData.underColor.z };
    private static final float[] waterUnderFresPow = { DUWaterData.underFresnelPow };
    private static final float[] waterUnderClarity = { DUWaterData.underwaterClarity };
    private static final float[] waterUnderAlphaMin = { DUWaterData.underAlphaMin };
    private static final float[] waterUnderAlphaMax = { DUWaterData.underAlphaMax };
    private static final ImBoolean waterUnderFog = new ImBoolean(DUWaterData.underwaterFog);
    private static final float[] waterUnderFogColor = { DUWaterData.underwaterFogColor.x, DUWaterData.underwaterFogColor.y, DUWaterData.underwaterFogColor.z };
    private static final float[] waterUnderFogDensity = { DUWaterData.underwaterFogDensity };
    private static final ImBoolean waterRipple = new ImBoolean(DUWaterData.rippleEnabled);
    private static final ImBoolean waterRippleSrc = new ImBoolean(DUWaterData.rippleTestSource);
    private static final float[] waterRippleProp = { DUWaterData.ripplePropagation };
    private static final float[] waterRippleDamping = { DUWaterData.rippleDamping };
    private static final float[] waterRippleDecay = { DUWaterData.rippleHeightDecay };
    private static final float[] waterRippleNStr = { DUWaterData.rippleNormalStrength };
    private static final float[] waterRippleDisp = { DUWaterData.rippleDisplaceScale };
    private static final float[] waterRippleInjStr = { DUWaterData.rippleInjectStrength };
    private static final float[] waterRippleInjRad = { DUWaterData.rippleInjectRadius };
    private static final ImBoolean waterWakes = new ImBoolean(DUWaterData.wakesEnabled);
    private static final float[] waterWakeStr = { DUWaterData.wakeStrength };
    private static final float[] waterWakeRad = { DUWaterData.wakeRadius };
    private static final float[] waterWakeThresh = { DUWaterData.wakeSpeedThreshold };
    private static final ImBoolean waterCharge = new ImBoolean(DUWaterData.chargeEnabled);
    private static final ImBoolean waterDebugCharge = new ImBoolean(DUWaterData.debugCharge);
    private static final float[] waterChargeStr = { DUWaterData.chargeStrength };
    private static final float[] waterChargeRad = { DUWaterData.chargeRadius };
    // SSR
    private static final ImBoolean ssrEnabled = new ImBoolean(DUSsrData.enabled);
    private static final int[] ssrMaxSteps = { DUSsrData.maxSteps };
    private static final float[] ssrMaxDist = { DUSsrData.maxDistance };
    private static final float[] ssrStride = { DUSsrData.stride };
    private static final float[] ssrThickness = { DUSsrData.thickness };
    private static final int[] ssrRefine = { DUSsrData.refineSteps };
    private static final float[] ssrEdgeFade = { DUSsrData.edgeFade };
    private static final float[] ssrFresnelStr = { DUSsrData.fresnelStrength };
    private static final float[] ssrRoughness = { DUSsrData.roughness };
    private static final float[] ssrGhostClamp = { DUSsrData.ghostClamp };
    private static final ImBoolean ssrFallback = new ImBoolean(DUSsrData.fallbackEnabled);
    private static final float[] ssrZenith = { DUSsrData.skyZenith.x, DUSsrData.skyZenith.y, DUSsrData.skyZenith.z };
    private static final float[] ssrHorizon = { DUSsrData.skyHorizon.x, DUSsrData.skyHorizon.y, DUSsrData.skyHorizon.z };
    private static final float[] ssrSunStr = { DUSsrData.sunStrength };
    private static final float[] ssrSunSharp = { DUSsrData.sunSharpness };
    private static final ImBoolean ssrTemporal = new ImBoolean(DUSsrData.temporalEnabled);
    private static final float[] ssrMaxFeedback = { DUSsrData.maxFeedback };
    private static final ImBoolean ssaoTemporal = new ImBoolean(DUSsaoData.temporalEnabled);
    private static final float[] ssaoTemporalFeedback = { DUSsaoData.temporalFeedback };

    // Shadows — producer (Stage A: sun's-eye depth map) + receiver (Stage B: hard shadows)
    private static final ImBoolean shadowEnabled = new ImBoolean(DUShadowPass.enabled);
    private static final ImBoolean shadowMatchRender = new ImBoolean(DUShadowPass.matchRenderDistance);
    private static final int[] shadowResolution = { DUShadowPass.resolution };
    private static final float[] shadowCoverage = { DUShadowPass.coverageBlocks };
    private static final float[] shadowDepthHeight = { DUShadowPass.depthHeight };
    private static final ImBoolean shadowEyeTowardSun = new ImBoolean(DUShadowPass.eyeTowardSun);
    private static final ImBoolean shadowLockAzimuth = new ImBoolean(DUShadowPass.lockShadowAzimuth);
    private static final float[] shadowAzimuth = {DUShadowPass.shadowAzimuthDeg};
    private static final ImBoolean shadowOwnVisibleSet = new ImBoolean(DUShadowPass.ownVisibleSet);
    private static final float[] shadowLeafUnits = { DUShadowPass.leafBiasUnits };
    private static final float[] shadowLeafFactor = { DUShadowPass.leafBiasFactor };
    private static final ImBoolean shadowApply = new ImBoolean(DUShadowData.enabled);
    private static final float[] shadowStrength = { DUShadowData.strength };
    private static final float[] iceShadowStr = { DUShadowData.iceShadowStrength };
    private static final float[] shadowDepthBias = { DUShadowData.depthBias };
    private static final float[] shadowNormalOffset = { DUShadowData.normalOffset };
    private static final float[] shadowSlopeBias = { DUShadowData.slopeBias };
    private static final float[] shadowTint = { DUShadowData.tint.x, DUShadowData.tint.y, DUShadowData.tint.z };
    private static final float[] shadowPcfRadius = { DUShadowData.pcfRadius };
    private static final float[] shadowDrawSoft = { DUShadowData.drawSoftScale };
    private static final int[] shadowPcfTaps = { DUShadowData.pcfTaps };
    private static final float[] shadowPcfPenumbra = { DUShadowData.pcfPenumbra };
    private static final ImBoolean shadowColored = new ImBoolean(DUShadowData.coloredEnabled);
    private static final ImBoolean shadowColoredWater = new ImBoolean(DUShadowData.waterColoredShadows);
    private static final float[] shadowColoredStrength = { DUShadowData.coloredStrength };
    private static final float[] shadowColoredWaterOpacity = { DUShadowData.coloredWaterOpacity };
    private static final int[] shadowColoredTaps = { DUShadowData.coloredFilterTaps };
    private static final float[] shadowColoredRadius = { DUShadowData.coloredFilterRadius };
    private static final ImBoolean shadowTintRebuild = new ImBoolean(DUShadowPass.tintAllFacesRebuild);

    private static final float[] testColor = { 0.2F, 0.6F, 1.0F };
    private static final float[] testWidth = { 0.25F };

    private static final float[] emColor = { 0.4F, 0.8F, 1.0F };
    private static final float[] emSize = { 0.6F };
    private static final float[] emStrength = { 1.5F };
    private static final float[] emPulseSpeed = { 0.15F };

    private static final int[] vfxCount = { 16 };
    private static final float[] shakeAmount = { 1.5F };
    private static final int[] shakeDuration = { 12 };

    private static final int[] vortexCount = { 80 };
    private static final float[] vortexRadius = { 2.5F };
    private static final float[] vortexOrbitSpeed = { 0.25F };
    private static final float[] vortexBurstSpeed = { 0.25F };

    private static final ImInt beamType = new ImInt(1); // 0 straight, 1 spiral, 2 sine, 3 wobble
    private static final String[] BEAM_TYPES = { "Straight", "Spiral", "Sine", "Wobble" };
    private static final float[] beamWidth = { 0.12F };
    private static final float[] beamColor = { 0.5F, 0.8F, 1.0F };
    private static final float[] beamAlpha = { 0.3F };
    private static final int[] beamLifetime = { 40 };
    private static final float[] beamLength = { 16F };
    private static final float[] beamRadius = { 0.4F };
    private static final float[] beamTurns = { 4F };
    private static final float[] beamAmplitude = { 0.5F };
    private static final float[] beamFrequency = { 3F };
    private static final float[] beamAnim = { 0.4F };

    private static final int[] boltSegments = { 6 };
    private static final float[] boltDisp = { 1.2F };
    private static final float[] boltFork = { 0.18F };
    private static final int[] boltForkDepth = { 3 };
    private static final float[] boltWidth = { 0.09F };
    private static final float[] boltColor = { 0.6F, 0.8F, 1.0F };
    private static final int[] boltLifetime = { 8 };

    // Skybox controls
    private static final ImInt skyPreset = new ImInt(0);
    private static final String[] SKY_PRESETS = { "Airless Starfield", "Thick Atmosphere", "Textured Nebula", "Cubemap (Panorama)" };
    private static final float[] skyTmpFloat = { 0F };
    private static final float[] skyTmp3 = { 0F, 0F, 0F };

    private static final ImBoolean skyEnabled = new ImBoolean(DUSkyRenderer.isEnabled());
    private static final ImBoolean planetsEnabled = new ImBoolean(DUPlanetRenderer.isEnabled());
    private static final ImBoolean lockSun = new ImBoolean(DUFrameData.lockSunDir);
    private static final ImBoolean postFx = new ImBoolean(DUPostChain.isEnabled());
    private static final ImBoolean emBase = new ImBoolean(DUEmissiveDemo.showBase);
    private static final ImBoolean emEmissive = new ImBoolean(DUEmissiveDemo.showEmissive);
    private static final ImBoolean emGlow = new ImBoolean(DUEmissiveDemo.showGlow);

    private DUDebugWindows() {}

    public static void render() {
        if (ImGui.begin("Dragon Universe - Render Debug")) {
            if (studio.elysium.api.render.compat.DUIrisCompat.shaderPackActive()) {
                ImGui.textColored(1.0f, 0.8f, 0.2f, 1.0f,
                        "Iris shaderpack active - DU look stack is standing down.");
                ImGui.textColored(1.0f, 0.8f, 0.2f, 1.0f,
                        "(Sky, shadows, water FX, planar, post all suspended; toggles below are inert.)");
                ImGui.separator();
            }
            if (ImGui.collapsingHeader("Presets")) {
                ImGui.text("Save/load the whole look as JSON (config/elysiumapi/presets/).");
                ImGui.text("Share a look = share the file. Loaded values apply next frame.");
                ImGui.text("Note: sliders may show stale values after Load until moved.");
                ImGui.inputText("Name", presetName);
                ImGui.sameLine();
                if (ImGui.button("Save")) {
                    if (DUPresets.exists(presetName.get())) {
                        presetOverwrite = presetName.get();   // confirm before clobbering
                    } else {
                        presetStatus = DUPresets.save(presetName.get());
                        presetStatus = presetStatus == null ? "saved '" + presetName.get() + "'" : presetStatus;
                    }
                }
                if (presetOverwrite != null) {
                    ImGui.text("Overwrite '" + presetOverwrite + "'?");
                    ImGui.sameLine();
                    if (ImGui.button("Yes##ow")) {
                        presetStatus = DUPresets.save(presetOverwrite);
                        presetStatus = presetStatus == null ? "saved '" + presetOverwrite + "'" : presetStatus;
                        presetOverwrite = null;
                    }
                    ImGui.sameLine();
                    if (ImGui.button("No##ow")) {
                        presetOverwrite = null;
                    }
                }
                for (String name : DUPresets.list()) {
                    ImGui.text(name);
                    ImGui.sameLine();
                    if (ImGui.button("Load##" + name)) {
                        presetStatus = DUPresets.load(name);
                        presetStatus = presetStatus == null ? "loaded '" + name + "'" : presetStatus;
                    }
                    ImGui.sameLine();
                    if (ImGui.button("Delete##" + name)) {
                        DUPresets.delete(name);
                        presetStatus = "deleted '" + name + "'";
                    }
                }
                if (presetStatus != null) {
                    ImGui.text(presetStatus);
                }
            }

            if (ImGui.collapsingHeader("Post FX (HDR look stack)")) {
                if (ImGui.checkbox("Enable look stack", postFx)) {
                    DUPostChain.setEnabled(postFx.get());
                }
                ImGui.text("HDR foundation: blit -> VFX (additive, HDR) -> tonemap.");
                ImGui.text("Additive VFX now accumulate past 1.0 instead of clipping to white.");
                if (ImGui.sliderFloat("Exposure", exposure, 0.1f, 8.0f)) {
                    DULookData.exposure = exposure[0];
                }
                if (ImGui.combo("Tonemap operator", tonemapOp, TONEMAP_OPS)) {
                    DULookData.operator = tonemapOp.get();
                }
                ImGui.separator();
                ImGui.text("Bloom: bright-extract -> blur -> add before tonemap.");
                if (ImGui.sliderFloat("Bloom threshold", bloomThreshold, 0.0f, 4.0f)) {
                    DULookData.bloomThreshold = bloomThreshold[0];
                }
                if (ImGui.sliderFloat("Bloom intensity", bloomIntensity, 0.0f, 3.0f)) {
                    DULookData.bloomIntensity = bloomIntensity[0];
                }
                if (ImGui.sliderInt("Bloom radius (blur passes)", bloomRadius, 1, 8)) {
                    DULookData.bloomRadius = bloomRadius[0];
                }
                ImGui.separator();
                ImGui.text("Scene bloom (P2-1a): near-white scene texels (sun, glowstone,");
                ImGui.text("emissive, SSR glints) join the prefilter pre-tonemap.");
                if (ImGui.checkbox("Scene bloom", DULookData.sceneBloomEnabled)) {
                    DULookData.sceneBloomEnabled = !DULookData.sceneBloomEnabled;
                }
                if (ImGui.sliderFloat("Scene threshold", sceneBloomThreshold, 0.5f, 1.0f)) {
                    DULookData.sceneBloomThreshold = sceneBloomThreshold[0];
                }
                if (ImGui.sliderFloat("Scene strength", sceneBloomStrength, 0.0f, 4.0f)) {
                    DULookData.sceneBloomStrength = sceneBloomStrength[0];
                }
                ImGui.separator();
                ImGui.text("Emissive bloom (P2-1 MRT): per-material terrain emitters (glowstone,");
                ImGui.text("lava, sea lanterns) via the blocklight-15 bright-buffer.");
                if (ImGui.checkbox("Emissive bloom", DULookData.emissiveBloomEnabled)) {
                    DULookData.emissiveBloomEnabled = !DULookData.emissiveBloomEnabled;
                }
                if (ImGui.sliderFloat("Emissive strength", emissiveBloomStrength, 0.0f, 8.0f)) {
                    DULookData.emissiveBloomStrength = emissiveBloomStrength[0];
                }
                ImGui.text(String.format("buffer: %s  shader: %s",
                        DUEmissiveBuffer.wasWrittenThisFrame() ? "fresh" : "stale/absent",
                        DUEmissiveBuffer.shaderReady() ? "ready" : "not ready"));
            }

            if (ImGui.collapsingHeader("Temporal Resolve (P2-2 Stage A)")) {
                ImGui.text("Camera-reprojected history blend on the final frame: converges SSR");
                ImGui.text("boil / PCF & IGN noise. No jitter yet (that's Stage B = real TAA).");
                if (ImGui.checkbox("Temporal resolve", DUTaaData.enabled)) {
                    DUTaaData.enabled = !DUTaaData.enabled;
                }
                if (ImGui.sliderFloat("History blend", taaBlend, 0.0f, 0.97f)) {
                    DUTaaData.blendFactor = taaBlend[0];
                }
                if (ImGui.sliderFloat("Off-center rejection", taaOffcenter, 0.0f, 1.0f)) {
                    DUTaaData.offcenterRejection = taaOffcenter[0];
                }
                if (ImGui.sliderFloat("Water history damp", taaWaterDamp, 0.0f, 1.0f)) {
                    DUTaaData.waterDamp = taaWaterDamp[0];
                }
                ImGui.separator();
                ImGui.text("Stage B: sub-pixel projection jitter (real TAA). Edges converge");
                ImGui.text("over frames; needs the resolve above ON or it's just wobble.");
                if (ImGui.checkbox("Projection jitter", DUTaaData.jitterEnabled)) {
                    DUTaaData.jitterEnabled = !DUTaaData.jitterEnabled;
                }
                if (ImGui.sliderFloat("Jitter scale (px)", taaJitterScale, 0.0f, 2.0f)) {
                    DUTaaData.jitterScale = taaJitterScale[0];
                }
                ImGui.text(String.format("jitter NDC = (%.5f, %.5f)", DUTaaData.jitterX, DUTaaData.jitterY));
                ImGui.separator();
                ImGui.text("SMAA 1x (P2-6, mellow port): morphological edge AA on the final frame.");
                ImGui.text("Optional polish — TAA already antialiases; try it with TAA off.");
                if (ImGui.checkbox("SMAA", DUPostChain.smaaEnabled)) {
                    DUPostChain.smaaEnabled = !DUPostChain.smaaEnabled;
                }
            }

            if (ImGui.collapsingHeader("Wavy Foliage (P2-8)")) {
                ImGui.text("Vertex sway for plants/leaves via an atlas-UV weight mask in the Sodium");
                ImGui.text("terrain VSH. Grass/crops pin at the base, leaves breathe whole, vines hang.");
                ImGui.text("Rain gusts scale the sway. Shadow map sways in step (shared program).");
                if (ImGui.checkbox("Enable wavy foliage", DUFoliage.enabled)) {
                    DUFoliage.enabled = !DUFoliage.enabled;
                }
                if (ImGui.sliderFloat("Sway strength (blocks)", folStrength, 0.0f, 0.2f, "%.3f")) {
                    DUFoliage.strength = folStrength[0];
                }
                if (ImGui.sliderFloat("Sway speed", folSpeed, 0.0f, 4.0f)) {
                    DUFoliage.speed = folSpeed[0];
                }
                if (ImGui.sliderFloat("Rain gust boost", folRainBoost, 0.0f, 4.0f)) {
                    DUFoliage.rainBoost = folRainBoost[0];
                }
                if (ImGui.button("Rebuild sway mask")) {
                    DUFoliage.invalidateMask();
                }
            }

            if (ImGui.collapsingHeader("Planar reflections (P1)")) {
                ImGui.text("Mirrored-camera re-render of terrain into a half-res FBO (exact planar");
                ImGui.text("mirror for calm water/ice; replaces SSR there once sampling lands).");
                ImGui.text("P1 = pass only; view it in the Target Inspector.");
                if (ImGui.checkbox("Enable planar pass", DUPlanarReflection.enabled)) {
                    DUPlanarReflection.enabled = !DUPlanarReflection.enabled;
                    DUPlanarReflection.resetFailed();
                }
                if (ImGui.sliderFloat("Plane offset (vs sea level)", planarOffset, -1.0f, 1.0f, "%.2f")) {
                    DUPlanarReflection.planeOffset = planarOffset[0];
                }
                if (ImGui.sliderFloat("Wave UV distort", planarDistort, 0.0f, 0.3f, "%.3f")) {
                    DUPlanarReflection.distort = planarDistort[0];
                }
                if (ImGui.sliderFloat("Reflection strength", planarStrength, 0.0f, 2.0f)) {
                    DUPlanarReflection.strength = planarStrength[0];
                }
                if (ImGui.checkbox("Player in reflection (experimental)", DUPlanarReflection.playerInReflection)) {
                    DUPlanarReflection.playerInReflection = !DUPlanarReflection.playerInReflection;
                }
                ImGui.text("If your camera-view torso ever ghosts, turn the player toggle off.");
            }

            if (ImGui.collapsingHeader("Material atlas (Path B)")) {
                ImGui.text("Data-driven material-class atlas (tags/light emission). Feeds the");
                ImGui.text("emissive bright-buffer tag + translucent ice absorption.");
                if (ImGui.checkbox("Enable material atlas", DUMaterialAtlas.enabled)) {
                    DUMaterialAtlas.enabled = !DUMaterialAtlas.enabled;
                }
                if (ImGui.sliderFloat("Ice fog density", matIceFog, 0.0f, 2.0f, "%.3f")) {
                    DUMaterialAtlas.iceFogDensity = matIceFog[0];
                }
                if (ImGui.sliderFloat("Ice alpha floor", matIceAlphaMin, 0.0f, 1.0f)) {
                    DUMaterialAtlas.iceAlphaMin = matIceAlphaMin[0];
                }
                if (ImGui.sliderFloat("Ice alpha cap", matIceAlphaMax, 0.0f, 1.0f)) {
                    DUMaterialAtlas.iceAlphaMax = matIceAlphaMax[0];
                }
                if (ImGui.sliderFloat("Ice reflectivity", matIceRefl, 0.0f, 4.0f)) {
                    DUMaterialAtlas.iceReflectivity = matIceRefl[0];
                }
                if (ImGui.colorEdit3("Ice deep color", matIceColor)) {
                    DUMaterialAtlas.iceDeepColor[0] = matIceColor[0];
                    DUMaterialAtlas.iceDeepColor[1] = matIceColor[1];
                    DUMaterialAtlas.iceDeepColor[2] = matIceColor[2];
                }
                if (ImGui.button("Rebuild material atlas")) {
                    DUMaterialAtlas.invalidate();
                }
            }

            if (ImGui.collapsingHeader("Weather FX (P2-7)")) {
                ImGui.text("Rain wetness: darkened wet ground + puddles (analytic sky/sun shine),");
                ImGui.text("gated to sky-exposed terrain via the shadow map. Rain ripples feed the");
                ImGui.text("water sim. Test without weather via the override slider (-1 = auto).");
                if (ImGui.checkbox("Enable wetness", DUWetData.enabled)) {
                    DUWetData.enabled = !DUWetData.enabled;
                }
                ImGui.text(String.format("wetness = %.2f (smoothed)", DUWetData.wetness));
                if (ImGui.sliderFloat("Override (-1 = auto)", wetOverride, -1.0f, 1.0f)) {
                    DUWetData.wetnessOverride = wetOverride[0];
                }
                if (ImGui.sliderFloat("Wet darkening", wetDarken, 0.0f, 0.8f)) {
                    DUWetData.wetDarken = wetDarken[0];
                }
                if (ImGui.sliderFloat("Puddle coverage", wetPuddleCov, 0.0f, 1.0f)) {
                    DUWetData.puddleCoverage = wetPuddleCov[0];
                }
                if (ImGui.sliderFloat("Puddle scale (1/blocks)", wetPuddleScale, 0.01f, 0.3f, "%.3f")) {
                    DUWetData.puddleScale = wetPuddleScale[0];
                }
                if (ImGui.sliderFloat("Puddle gloss", wetGloss, 0.0f, 3.0f)) {
                    DUWetData.glossStrength = wetGloss[0];
                }
                if (ImGui.sliderFloat("Sun glint power", wetSpecPower, 8.0f, 256.0f)) {
                    DUWetData.specPower = wetSpecPower[0];
                }
                ImGui.separator();
                if (ImGui.checkbox("Rain ripples on water", DUWetData.rainRipples)) {
                    DUWetData.rainRipples = !DUWetData.rainRipples;
                }
                if (ImGui.sliderInt("Drops per tick", wetDrops, 0, 24)) {
                    DUWetData.rainDropsPerTick = wetDrops[0];
                }
                if (ImGui.sliderFloat("Drop strength", wetDropStrength, 0.0f, 1.0f)) {
                    DUWetData.rainDropStrength = wetDropStrength[0];
                }
                if (ImGui.sliderFloat("Drop radius (blocks)", wetDropRadius, 0.1f, 1.5f)) {
                    DUWetData.rainDropRadius = wetDropRadius[0];
                }
            }

            if (ImGui.collapsingHeader("Volumetric Clouds")) {
                ImGui.text("Raymarched slab clouds (half-res, premult), composited before the");
                ImGui.text("weather pass so rain falls in front. Vanilla clouds suppressed.");
                if (ImGui.checkbox("Enable clouds", cloudEnabled)) {
                    DUCloudData.enabled = cloudEnabled.get();
                }
                if (ImGui.sliderFloat("Base altitude (world Y)", cloudBase, 64.0f, 320.0f)) {
                    DUCloudData.baseAltitude = cloudBase[0];
                }
                if (ImGui.sliderFloat("Top altitude (world Y)", cloudTop, 64.0f, 384.0f)) {
                    DUCloudData.topAltitude = cloudTop[0];
                }
                ImGui.text("Thin slab on purpose: density x span is the optical-depth invariant.");
                if (ImGui.sliderFloat("Coverage", cloudCoverage, 0.0f, 1.0f)) {
                    DUCloudData.coverage = cloudCoverage[0];
                }
                if (ImGui.sliderFloat("Density (per block)", cloudDensity, 0.0f, 1.0f, "%.3f")) {
                    DUCloudData.density = cloudDensity[0];
                }
                if (ImGui.sliderFloat("Noise scale", cloudNoiseScale, 0.001f, 0.05f, "%.4f")) {
                    DUCloudData.noiseScale = cloudNoiseScale[0];
                }
                if (ImGui.sliderInt("Max march steps", cloudSteps, 8, 96)) {
                    DUCloudData.maxSteps = cloudSteps[0];
                }
                if (ImGui.sliderFloat("Max march distance", cloudMaxDist, 1000.0f, 32768.0f, "%.0f")) {
                    DUCloudData.maxDistance = cloudMaxDist[0];
                }
                ImGui.text("(Per-step length caps at 32 blocks - range scales with steps.)");
                if (ImGui.sliderFloat("Phase g (forward scatter)", cloudPhaseG, 0.0f, 0.95f)) {
                    DUCloudData.phaseG = cloudPhaseG[0];
                }
                if (ImGui.sliderFloat("Sun intensity", cloudSunIntensity, 0.0f, 8.0f)) {
                    DUCloudData.sunIntensity = cloudSunIntensity[0];
                }
                if (ImGui.sliderFloat("Ambient gain", cloudAmbientK, 0.0f, 2.0f)) {
                    DUCloudData.ambientK = cloudAmbientK[0];
                }
                if (ImGui.sliderFloat("Powder (dark edge)", cloudPowder, 0.0f, 1.0f)) {
                    DUCloudData.powderK = cloudPowder[0];
                }
                if (ImGui.sliderFloat("Multi-scatter fill", cloudMultiK, 0.0f, 1.0f)) {
                    DUCloudData.multiK = cloudMultiK[0];
                }
                if (ImGui.sliderFloat("Wind speed (blocks/tick)", cloudWindSpeed, 0.0f, 1.0f, "%.3f")) {
                    DUCloudData.windSpeed = cloudWindSpeed[0];
                }
                if (ImGui.sliderFloat("Wind shear (x height)", cloudWindShear, 0.0f, 20.0f)) {
                    DUCloudData.windShear = cloudWindShear[0];
                }
                if (ImGui.sliderFloat("Distance fade start (x budget)", cloudDistFade, 0.0f, 1.0f)) {
                    DUCloudData.distFadeStart = cloudDistFade[0];
                }
                if (ImGui.sliderFloat("Horizon dissolve reach (blocks)", cloudDissolve, 200.0f, 12000.0f, "%.0f")) {
                    DUCloudData.dissolveReach = cloudDissolve[0];
                }
                if (ImGui.sliderFloat("Vertical shape penalty", cloudAltPenalty, 0.0f, 1.0f)) {
                    DUCloudData.altPenaltyK = cloudAltPenalty[0];
                }
                if (ImGui.sliderFloat("Detail LOD floor (blocks; lower = grainier)", cloudDetailLod, 0.5f, 48.0f)) {
                    DUCloudData.detailLod = cloudDetailLod[0];
                }
                if (ImGui.sliderFloat("Billow (Worley-ish) mix", cloudBillow, 0.0f, 1.0f)) {
                    DUCloudData.billowMix = cloudBillow[0];
                }
                if (ImGui.sliderFloat("Edge softness (lower = crisper)", cloudEdgeWidth, 0.01f, 0.3f, "%.3f")) {
                    DUCloudData.edgeWidth = cloudEdgeWidth[0];
                }
                if (ImGui.sliderFloat("Shape warp (billow/curl)", cloudShapeWarp, 0.0f, 1.0f)) {
                    DUCloudData.shapeWarp = cloudShapeWarp[0];
                }
                if (ImGui.sliderFloat("Jitter amplitude (lower = calmer)", cloudJitterAmp, 0.0f, 1.0f)) {
                    DUCloudData.jitterAmplitude = cloudJitterAmp[0];
                }
                ImGui.text("Raw march output: Target Inspector -> Cloud raw march.");
            }

            if (ImGui.collapsingHeader("Atmospheric Fog (P2)")) {
                ImGui.text("Analytic height+distance fog, coloured from the dimension atmosphere.");
                ImGui.text("Border fog fades geometry at the render-distance edge. Skipped underwater.");
                if (ImGui.checkbox("Enable fog", fogEnabled)) {
                    DUFogData.enabled = fogEnabled.get();
                }
                if (ImGui.sliderFloat("Density (per block)", fogDensitySlider, 0.0f, 0.05f, "%.4f")) {
                    DUFogData.density = fogDensitySlider[0];
                }
                if (ImGui.sliderFloat("Height falloff (per block)", fogFalloff, 0.0f, 0.1f, "%.4f")) {
                    DUFogData.heightFalloff = fogFalloff[0];
                }
                if (ImGui.sliderFloat("Base height (world Y)", fogBaseHeight, -64.0f, 320.0f)) {
                    DUFogData.baseHeight = fogBaseHeight[0];
                }
                if (ImGui.sliderFloat("Border start (x render dist)", fogBorderStart, 0.0f, 1.0f)) {
                    DUFogData.borderStart = fogBorderStart[0];
                }
                if (ImGui.sliderFloat("Border end (x render dist)", fogBorderEnd, 0.0f, 1.5f)) {
                    DUFogData.borderEnd = fogBorderEnd[0];
                }
                if (ImGui.colorEdit3("Base color", fogBaseColor)) {
                    DUFogData.baseColor.set(fogBaseColor[0], fogBaseColor[1], fogBaseColor[2]);
                }
                if (ImGui.checkbox("Tint from dimension atmosphere (Rayleigh)", fogAtmoTint)) {
                    DUFogData.atmosphereTint = fogAtmoTint.get();
                }
                if (ImGui.sliderFloat("Sunward warm power", fogWarmPower, 1.0f, 32.0f)) {
                    DUFogData.warmPower = fogWarmPower[0];
                }
                if (ImGui.sliderFloat("Rain density boost", fogRainBoost, 0.0f, 8.0f)) {
                    DUFogData.rainBoost = fogRainBoost[0];
                }
                if (ImGui.sliderFloat("Night brightness floor", fogNightFloor, 0.0f, 1.0f)) {
                    DUFogData.nightFloor = fogNightFloor[0];
                }
                if (ImGui.sliderFloat("Sky fog (horizon melt)", fogSkyAmount, 0.0f, 1.0f)) {
                    DUFogData.skyFogAmount = fogSkyAmount[0];
                }
                if (ImGui.sliderFloat("God-ray fog coupling", fogGodray, 0.0f, 2.0f)) {
                    DUFogData.godrayCoupling = fogGodray[0];
                }
            }

            if (ImGui.collapsingHeader("God Rays & Rim")) {
                ImGui.text("Rays emanate from the sun direction (Per-Frame UBO -> sunDir),");
                ImGui.text("masked by sky vs. geometry. Sun must be in front of the camera.");
                if (ImGui.button("Aim sun at look direction")) {
                    aimSunAtCamera();
                }
                ImGui.sameLine();
                ImGui.text(DUFrameData.lockSunDir ? "(sun locked)" : "(sun auto / day cycle)");
                // gate is the 0..1 visibility fade: 1 on-screen, ramping to 0 as the sun leaves the
                // frame, 0 when grazing/behind. "Aim sun at look direction" should read ~ (0.50, 0.50).
                ImGui.text(String.format("sun screen = (%.3f, %.3f)  gate=%.2f",
                        DUGodrayData.lastSunU(), DUGodrayData.lastSunV(), DUGodrayData.lastSunGate()));

                if (ImGui.checkbox("Enable god rays", godrayEnabled)) {
                    DUGodrayData.godrayEnabled = godrayEnabled.get();
                }
                if (ImGui.sliderFloat("Ray intensity (exposure)", godrayIntensity, 0.0f, 3.0f)) {
                    DUGodrayData.intensity = godrayIntensity[0];
                }
                if (ImGui.sliderFloat("Density", godrayDensity, 0.0f, 2.0f)) {
                    DUGodrayData.density = godrayDensity[0];
                }
                if (ImGui.sliderFloat("Decay", godrayDecay, 0.5f, 1.0f)) {
                    DUGodrayData.decay = godrayDecay[0];
                }
                if (ImGui.sliderFloat("Weight", godrayWeight, 0.0f, 2.0f)) {
                    DUGodrayData.weight = godrayWeight[0];
                }
                if (ImGui.sliderInt("Samples", godraySamples, 8, 128)) {
                    DUGodrayData.sampleCount = godraySamples[0];
                }
                if (ImGui.colorEdit3("Ray color", godrayColor)) {
                    DUGodrayData.sunColor.set(godrayColor[0], godrayColor[1], godrayColor[2]);
                }

                ImGui.separator();
                ImGui.text("Rim light (geometry normals): Fresnel pow(1-dot(N,V),power) * sun-facing.");
                ImGui.text("Sun-driven & world-space -> persists as you turn. Put the sun to the side.");
                if (ImGui.checkbox("Enable rim light", rimEnabled)) {
                    DUGodrayData.rimEnabled = rimEnabled.get();
                }
                if (ImGui.sliderFloat("Rim strength", rimStrength, 0.0f, 4.0f)) {
                    DUGodrayData.rimStrength = rimStrength[0];
                }
                if (ImGui.sliderFloat("Rim power", rimPower, 0.5f, 8.0f)) {
                    DUGodrayData.rimPower = rimPower[0];
                }
                if (ImGui.colorEdit3("Rim color", rimColor)) {
                    DUGodrayData.rimColor.set(rimColor[0], rimColor[1], rimColor[2]);
                }

                ImGui.separator();
                ImGui.text("Silver-lining (clouds): back-lit cloud-edge glow. Fancy/Fast graphics; look");
                ImGui.text("toward the sun with clouds in front. Needs cloud normals.");
                if (ImGui.checkbox("Enable silver-lining", silverEnabled)) {
                    DUGodrayData.silverEnabled = silverEnabled.get();
                }
                if (ImGui.sliderFloat("Silver strength", silverStrength, 0.0f, 6.0f)) {
                    DUGodrayData.silverStrength = silverStrength[0];
                }
                if (ImGui.sliderFloat("Silver edge power", silverPower, 0.5f, 8.0f)) {
                    DUGodrayData.silverPower = silverPower[0];
                }
                if (ImGui.sliderFloat("Silver scatter focus", silverScatter, 1.0f, 32.0f)) {
                    DUGodrayData.silverScatterPower = silverScatter[0];
                }
                if (ImGui.colorEdit3("Silver color", silverColor)) {
                    DUGodrayData.silverColor.set(silverColor[0], silverColor[1], silverColor[2]);
                }

                ImGui.separator();
                ImGui.text("SSAO: hemisphere occlusion (geometry normals + depth), bilateral-blurred and");
                ImGui.text("multiplied into the scene before the additive passes. Inspect raw vs. blurred.");
                if (ImGui.checkbox("Enable SSAO", ssaoEnabled)) {
                    DUSsaoData.ssaoEnabled = ssaoEnabled.get();
                }
                if (ImGui.sliderFloat("AO radius (blocks)", ssaoRadius, 0.1f, 4.0f)) {
                    DUSsaoData.radius = ssaoRadius[0];
                }
                if (ImGui.sliderFloat("AO bias", ssaoBias, 0.0f, 0.2f)) {
                    DUSsaoData.bias = ssaoBias[0];
                }
                if (ImGui.sliderFloat("AO intensity", ssaoIntensity, 0.0f, 3.0f)) {
                    DUSsaoData.intensity = ssaoIntensity[0];
                }
                if (ImGui.sliderFloat("AO power (contrast)", ssaoPower, 0.5f, 8.0f)) {
                    DUSsaoData.power = ssaoPower[0];
                }
                if (ImGui.sliderInt("AO samples", ssaoSamples, 4, 64)) {
                    DUSsaoData.sampleCount = ssaoSamples[0];
                }
                ImGui.text("Temporal filter (P2-2 Stage C): reprojected AO accumulation; also");
                ImGui.text("rotates the IGN kernel per frame while active.");
                if (ImGui.checkbox("SSAO temporal filter", ssaoTemporal)) {
                    DUSsaoData.temporalEnabled = ssaoTemporal.get();
                }
                if (ImGui.sliderFloat("AO history feedback", ssaoTemporalFeedback, 0.0f, 0.97f)) {
                    DUSsaoData.temporalFeedback = ssaoTemporalFeedback[0];
                }
                if (ImGui.checkbox("Hi-Z distance persistence", ssaoHiZ)) {
                    DUSsaoData.hiZEnabled = ssaoHiZ.get();
                }
                if (ImGui.sliderFloat("Hi-Z LOD bias", ssaoHiZLodBias, -2.0f, 4.0f)) {
                    DUSsaoData.hiZLodBias = ssaoHiZLodBias[0];
                }
                ImGui.text("(Hi-Z: distant contact shadows persist instead of fading. +bias = coarser/more");
                ImGui.text("persistent but softer; -bias = finer. Inspect the pyramid below.)");
            }

            if (ImGui.collapsingHeader("Color Grade")) {
                ImGui.text("Final creative grade over the composited frame. Neutral = identity.");
                if (ImGui.checkbox("Enable color grade", gradeEnabled)) {
                    DUGradeData.enabled = gradeEnabled.get();
                }
                ImGui.text("Image LUT — creative look transform, composes AFTER the grade above:");
                if (ImGui.checkbox("Enable image LUT", gradeLutOn)) {
                    DUGradeData.lutEnabled = gradeLutOn.get();
                }
                if (ImGui.combo("LUT", gradeLutIndex, GRADE_LUT_NAMES)) {
                    DUGradeData.lutIndex = gradeLutIndex.get();
                }
                if (ImGui.sliderFloat("LUT strength", gradeLutStrength, 0.0f, 1.0f)) {
                    DUGradeData.lutStrength = gradeLutStrength[0];
                }
                ImGui.text("Cinematic FX (P2-9) — all zero = off, run inside this pass:");
                if (ImGui.sliderFloat("Vignette", cineVignette, 0.0f, 1.0f)) {
                    DUGradeData.vignetteStrength = cineVignette[0];
                }
                if (ImGui.sliderFloat("Vignette power", cineVignettePow, 0.5f, 8.0f)) {
                    DUGradeData.vignettePower = cineVignettePow[0];
                }
                if (ImGui.sliderFloat("Film grain", cineGrain, 0.0f, 0.3f, "%.3f")) {
                    DUGradeData.grainStrength = cineGrain[0];
                }
                if (ImGui.sliderFloat("Chromatic aberration", cineCa, 0.0f, 1.0f)) {
                    DUGradeData.caStrength = cineCa[0];
                }
                if (ImGui.checkbox("Depth of field", DUGradeData.dofEnabled)) {
                    DUGradeData.dofEnabled = !DUGradeData.dofEnabled;
                }
                if (ImGui.sliderFloat("DoF focus (blocks, -1 = crosshair)", cineDofFocus, -1.0f, 128.0f)) {
                    DUGradeData.dofFocus = cineDofFocus[0];
                }
                if (ImGui.sliderFloat("DoF range (blocks)", cineDofRange, 1.0f, 64.0f)) {
                    DUGradeData.dofRange = cineDofRange[0];
                }
                if (ImGui.sliderFloat("DoF max blur (px)", cineDofRadius, 0.0f, 16.0f)) {
                    DUGradeData.dofMaxRadius = cineDofRadius[0];
                }
                ImGui.separator();
                if (ImGui.sliderFloat("Contrast", gradeContrast, 0.0f, 2.0f)) {
                    DUGradeData.contrast = gradeContrast[0];
                }
                if (ImGui.sliderFloat("Saturation", gradeSaturation, 0.0f, 2.0f)) {
                    DUGradeData.saturation = gradeSaturation[0];
                }
                if (ImGui.sliderFloat("Temperature (cool<->warm)", gradeTemperature, -1.0f, 1.0f)) {
                    DUGradeData.temperature = gradeTemperature[0];
                }
                if (ImGui.sliderFloat("Tint (green<->magenta)", gradeTint, -1.0f, 1.0f)) {
                    DUGradeData.tint = gradeTint[0];
                }
                ImGui.text("Lift / Gamma / Gain (shadows / mids / highlights), per RGB:");
                if (ImGui.sliderFloat3("Lift", gradeLift, -0.5f, 0.5f)) {
                    DUGradeData.lift.set(gradeLift[0], gradeLift[1], gradeLift[2]);
                }
                if (ImGui.sliderFloat3("Gamma", gradeGamma, 0.2f, 3.0f)) {
                    DUGradeData.gamma.set(gradeGamma[0], gradeGamma[1], gradeGamma[2]);
                }
                if (ImGui.sliderFloat3("Gain", gradeGain, 0.0f, 3.0f)) {
                    DUGradeData.gain.set(gradeGain[0], gradeGain[1], gradeGain[2]);
                }

                ImGui.separator();
                ImGui.text("Directional sky-tint (sun-driven): warm looking toward the sun, cool away,");
                ImGui.text("neutral side-on. Full-frame atmospheric wash; independent of the static grade.");
                if (ImGui.checkbox("Enable sky-tint", gradeSkyEnabled)) {
                    DUGradeData.skyEnabled = gradeSkyEnabled.get();
                }
                if (ImGui.sliderFloat("Sky-tint strength", gradeSkyStrength, 0.0f, 1.0f)) {
                    DUGradeData.skyStrength = gradeSkyStrength[0];
                }
                if (ImGui.colorEdit3("Sky warm (toward sun)", gradeSkyWarm)) {
                    DUGradeData.skyWarm.set(gradeSkyWarm[0], gradeSkyWarm[1], gradeSkyWarm[2]);
                }
                if (ImGui.colorEdit3("Sky cool (away)", gradeSkyCool)) {
                    DUGradeData.skyCool.set(gradeSkyCool[0], gradeSkyCool[1], gradeSkyCool[2]);
                }
                if (ImGui.checkbox("Drive from dimension atmosphere", gradeSkyFromDim)) {
                    DUGradeData.skyFromDimension = gradeSkyFromDim.get();
                }
                if (ImGui.sliderFloat("Atmosphere tint scale", gradeSkyDimScale, 0.0f, 2.0f)) {
                    DUGradeData.skyDimScale = gradeSkyDimScale[0];
                }
                if (DUGradeData.skyFromDimension) {
                    ImGui.text(String.format("auto: strength=%.2f warm=(%.2f,%.2f,%.2f) cool=(%.2f,%.2f,%.2f)",
                            DUGradeData.autoSkyStrength * DUGradeData.skyDimScale,
                            DUGradeData.autoSkyWarm.x, DUGradeData.autoSkyWarm.y, DUGradeData.autoSkyWarm.z,
                            DUGradeData.autoSkyCool.x, DUGradeData.autoSkyCool.y, DUGradeData.autoSkyCool.z));
                    ImGui.text("(overrides the manual sky sliders; Earth-like until a planet surface() maps");
                    ImGui.text("this dimension — that hook is reserved for the dimension-export phase.)");
                }
            }

            if (ImGui.collapsingHeader("Water")) {
                ImGui.text("Depth-aware water injected into Sodium's translucent terrain pass. Alpha/fog from");
                ImGui.text("the through-water depth, shoreline foam from the Y-delta, fresnel glint, octave normals.");
                if (ImGui.checkbox("Enable water", waterEnabled)) {
                    DUWaterData.enabled = waterEnabled.get();
                }
                if (ImGui.checkbox("DEBUG: magenta probe (proves material branch runs)", waterProbe)) {
                    DUWaterData.debugProbe = waterProbe.get();
                }
                if (ImGui.sliderFloat("Alpha falloff", waterAlphaK, 0.02f, 2.0f)) {
                    DUWaterData.alphaK = waterAlphaK[0];
                }
                if (ImGui.sliderFloat("Alpha min (shore)", waterAlphaMin, 0.0f, 1.0f)) {
                    DUWaterData.alphaMin = waterAlphaMin[0];
                }
                if (ImGui.sliderFloat("Alpha max (deep)", waterAlphaMax, 0.0f, 1.0f)) {
                    DUWaterData.alphaMax = waterAlphaMax[0];
                }
                if (ImGui.sliderFloat("Fog density", waterFogDensity, 0.0f, 1.0f)) {
                    DUWaterData.fogDensity = waterFogDensity[0];
                }
                if (ImGui.colorEdit3("Deep color", waterDeep)) {
                    DUWaterData.deepColor.set(waterDeep[0], waterDeep[1], waterDeep[2]);
                }
                if (ImGui.colorEdit3("Shallow tint", waterShallow)) {
                    DUWaterData.shallowColor.set(waterShallow[0], waterShallow[1], waterShallow[2]);
                }
                if (ImGui.sliderFloat("Foam width (blocks)", waterFoamWidth, 0.0f, 3.0f)) {
                    DUWaterData.foamWidth = waterFoamWidth[0];
                }
                if (ImGui.colorEdit3("Foam color", waterFoam)) {
                    DUWaterData.foamColor.set(waterFoam[0], waterFoam[1], waterFoam[2]);
                }
                if (ImGui.sliderFloat("Fresnel F0", waterF0, 0.0f, 0.2f)) {
                    DUWaterData.fresnelF0 = waterF0[0];
                }
                if (ImGui.sliderFloat("Sun glint exponent", waterGlint, 8.0f, 600.0f)) {
                    DUWaterData.glint = waterGlint[0];
                }
                if (ImGui.sliderFloat("Ripple frequency", waterNormalScale, 0.05f, 2.0f)) {
                    DUWaterData.normalScale = waterNormalScale[0];
                }
                if (ImGui.sliderFloat("Ripple strength", waterNormalStrength, 0.0f, 4.0f)) {
                    DUWaterData.normalStrength = waterNormalStrength[0];
                }
                if (ImGui.sliderFloat("Ripple speed", waterNormalSpeed, 0.0f, 3.0f)) {
                    DUWaterData.normalSpeed = waterNormalSpeed[0];
                }
                if (ImGui.sliderFloat("Regional variation (calm lanes / gusty patches)",
                        waterRegionalVar, 0.0f, 1.0f)) {
                    DUWaterData.regionalVariation = waterRegionalVar[0];
                }
                if (ImGui.sliderFloat("Reflectivity (master gloss)", waterReflectivity, 0.0f, 1.0f)) {
                    DUWaterData.reflectivity = waterReflectivity[0];
                }
                if (ImGui.sliderFloat("Biome tint (refraction scatter)", waterBiomeTint, 0.0f, 1.0f)) {
                    DUWaterData.biomeTint = waterBiomeTint[0];
                }
                if (ImGui.sliderFloat("Absorption (lower = clearer)", waterAbsorption, 0.05f, 2.0f)) {
                    DUWaterData.absorptionScale = waterAbsorption[0];
                }
                if (ImGui.sliderFloat("Scatter brightness (deep-water floor)", waterScatterBright, 0.5f, 4.0f)) {
                    DUWaterData.scatterBright = waterScatterBright[0];
                }
                if (ImGui.sliderFloat("Seabed light lift (per block of depth)", waterBehindLift, 0.0f, 0.4f)) {
                    DUWaterData.behindLift = waterBehindLift[0];
                }
                if (ImGui.sliderFloat("Caustic strength (sun through water)", waterCaustic, 0.0f, 1.5f)) {
                    studio.elysium.api.render.core.DUShadowData.causticStrength = waterCaustic[0];
                }
                if (ImGui.sliderFloat("Underwater light shafts", waterShafts, 0.0f, 1.5f)) {
                    DUWaterData.shaftStrength = waterShafts[0];
                }
                ImGui.separator();
                ImGui.text("Ambient waves: Gerstner vertex displacement + analytic normal.");
                if (ImGui.checkbox("Enable waves", waterWaves)) {
                    DUWaterData.wavesEnabled = waterWaves.get();
                }
                if (ImGui.sliderFloat("Wave amplitude (blocks)", waterWaveAmp, 0.0f, 1.0f)) {
                    DUWaterData.waveAmplitude = waterWaveAmp[0];
                }
                if (ImGui.sliderFloat("Wave length (blocks)", waterWaveLen, 1.0f, 24.0f)) {
                    DUWaterData.waveLength = waterWaveLen[0];
                }
                if (ImGui.sliderFloat("Wave speed", waterWaveSpeed, 0.0f, 3.0f)) {
                    DUWaterData.waveSpeed = waterWaveSpeed[0];
                }
                if (ImGui.sliderFloat("Wave steepness", waterWaveSteep, 0.0f, 1.0f)) {
                    DUWaterData.waveSteepness = waterWaveSteep[0];
                }
                ImGui.separator();
                ImGui.text("Underwater: surface-from-below branch + scene volume fog.");
                if (ImGui.colorEdit3("Underside tint (TIR)", waterUnderColor)) {
                    DUWaterData.underColor.set(waterUnderColor[0], waterUnderColor[1], waterUnderColor[2]);
                }
                if (ImGui.sliderFloat("Underside fresnel power", waterUnderFresPow, 0.5f, 8.0f)) {
                    DUWaterData.underFresnelPow = waterUnderFresPow[0];
                }
                if (ImGui.sliderFloat("Underside alpha (up)", waterUnderAlphaMin, 0.0f, 1.0f)) {
                    DUWaterData.underAlphaMin = waterUnderAlphaMin[0];
                }
                if (ImGui.sliderFloat("Underside alpha (grazing)", waterUnderAlphaMax, 0.0f, 1.0f)) {
                    DUWaterData.underAlphaMax = waterUnderAlphaMax[0];
                }
                if (ImGui.sliderFloat("Vanilla fog stretch (1 = vanilla shroud)", waterUnderClarity, 1.0f, 8.0f)) {
                    DUWaterData.underwaterClarity = waterUnderClarity[0];
                }
                if (ImGui.checkbox("Underwater scene fog", waterUnderFog)) {
                    DUWaterData.underwaterFog = waterUnderFog.get();
                }
                if (ImGui.colorEdit3("Underwater fog color", waterUnderFogColor)) {
                    DUWaterData.underwaterFogColor.set(waterUnderFogColor[0], waterUnderFogColor[1], waterUnderFogColor[2]);
                }
                if (ImGui.sliderFloat("Underwater fog density", waterUnderFogDensity, 0.0f, 0.5f)) {
                    DUWaterData.underwaterFogDensity = waterUnderFogDensity[0];
                }
                ImGui.separator();
                ImGui.text("Ripple sim: world-anchored ping-pong height field, layered into the normal.");
                if (ImGui.checkbox("Enable ripple sim", waterRipple)) {
                    DUWaterData.rippleEnabled = waterRipple.get();
                }
                if (ImGui.button("Drop test ripple (at player)")) {
                    DUWaterSim.dropTestRippleAtPlayer();
                }
                if (ImGui.checkbox("Continuous test source (fixed world point)", waterRippleSrc)) {
                    DUWaterData.rippleTestSource = waterRippleSrc.get();
                    if (!DUWaterData.rippleTestSource) {
                        DUWaterSim.resetTestSource();
                    }
                }
                if (ImGui.sliderFloat("Propagation (C, <0.5)", waterRippleProp, 0.0f, 0.49f)) {
                    DUWaterData.ripplePropagation = waterRippleProp[0];
                }
                if (ImGui.sliderFloat("Damping", waterRippleDamping, 0.9f, 1.0f)) {
                    DUWaterData.rippleDamping = waterRippleDamping[0];
                }
                if (ImGui.sliderFloat("Height decay", waterRippleDecay, 0.99f, 1.0f)) {
                    DUWaterData.rippleHeightDecay = waterRippleDecay[0];
                }
                if (ImGui.sliderFloat("Ripple normal strength", waterRippleNStr, 0.0f, 24.0f)) {
                    DUWaterData.rippleNormalStrength = waterRippleNStr[0];
                }
                if (ImGui.sliderFloat("Ripple displace scale (surface)", waterRippleDisp, 0.0f, 1.0f)) {
                    DUWaterData.rippleDisplaceScale = waterRippleDisp[0];
                }
                if (ImGui.sliderFloat("Inject strength", waterRippleInjStr, 0.0f, 2.0f)) {
                    DUWaterData.rippleInjectStrength = waterRippleInjStr[0];
                }
                if (ImGui.sliderFloat("Inject radius (blocks)", waterRippleInjRad, 0.2f, 6.0f)) {
                    DUWaterData.rippleInjectRadius = waterRippleInjRad[0];
                }
                ImGui.separator();
                ImGui.text("Real sources: entity wakes + player charge-ripples.");
                if (ImGui.checkbox("Entity wakes", waterWakes)) {
                    DUWaterData.wakesEnabled = waterWakes.get();
                }
                if (ImGui.sliderFloat("Wake strength", waterWakeStr, 0.0f, 16.0f)) {
                    DUWaterData.wakeStrength = waterWakeStr[0];
                }
                if (ImGui.sliderFloat("Wake radius (blocks)", waterWakeRad, 0.2f, 4.0f)) {
                    DUWaterData.wakeRadius = waterWakeRad[0];
                }
                if (ImGui.sliderFloat("Wake speed threshold", waterWakeThresh, 0.0f, 0.2f)) {
                    DUWaterData.wakeSpeedThreshold = waterWakeThresh[0];
                }
                if (ImGui.checkbox("Player charge-ripples", waterCharge)) {
                    DUWaterData.chargeEnabled = waterCharge.get();
                }
                if (ImGui.checkbox("Force charge (debug)", waterDebugCharge)) {
                    DUWaterData.debugCharge = waterDebugCharge.get();
                }
                if (ImGui.sliderFloat("Charge strength", waterChargeStr, 0.0f, 2.0f)) {
                    DUWaterData.chargeStrength = waterChargeStr[0];
                }
                if (ImGui.sliderFloat("Charge radius (blocks)", waterChargeRad, 0.2f, 6.0f)) {
                    DUWaterData.chargeRadius = waterChargeRad[0];
                }
                if (!DUWater.shaderReady()) {
                    ImGui.text("(inject inactive: needs Sodium + the terrain shader inject to load)");
                }
            }

            if (ImGui.collapsingHeader("SSR — water reflections")) {
                ImGui.text("Screen-space reflections off water: refined raymarch + sky fallback, fresnel-blended");
                ImGui.text("into the surface (wet look) + roughness + temporal accum. Off when eye underwater.");
                if (ImGui.checkbox("Enable SSR", ssrEnabled)) {
                    DUSsrData.enabled = ssrEnabled.get();
                }
                if (ImGui.sliderInt("Max steps", ssrMaxSteps, 8, 256)) {
                    DUSsrData.maxSteps = ssrMaxSteps[0];
                }
                if (ImGui.sliderFloat("Max distance (blocks)", ssrMaxDist, 1.0f, 256.0f)) {
                    DUSsrData.maxDistance = ssrMaxDist[0];
                }
                if (ImGui.sliderFloat("Step stride (blocks)", ssrStride, 0.05f, 4.0f)) {
                    DUSsrData.stride = ssrStride[0];
                }
                if (ImGui.sliderFloat("Thickness (blocks)", ssrThickness, 0.05f, 8.0f)) {
                    DUSsrData.thickness = ssrThickness[0];
                }
                if (ImGui.sliderInt("Refine steps (binary search)", ssrRefine, 0, 12)) {
                    DUSsrData.refineSteps = ssrRefine[0];
                }
                if (ImGui.sliderFloat("Edge fade", ssrEdgeFade, 0.0f, 0.5f)) {
                    DUSsrData.edgeFade = ssrEdgeFade[0];
                }
                if (ImGui.sliderFloat("Fresnel strength (wet look)", ssrFresnelStr, 0.0f, 3.0f)) {
                    DUSsrData.fresnelStrength = ssrFresnelStr[0];
                }
                if (ImGui.sliderFloat("Ghost clamp (history radius)", ssrGhostClamp, 0.05f, 2.0f)) {
                    DUSsrData.ghostClamp = ssrGhostClamp[0];
                }
                if (ImGui.sliderFloat("Roughness (reflection blur)", ssrRoughness, 0.0f, 1.0f)) {
                    DUSsrData.roughness = ssrRoughness[0];
                }
                ImGui.text("Sky fallback (rays that miss / leave the screen):");
                if (ImGui.checkbox("Enable sky fallback", ssrFallback)) {
                    DUSsrData.fallbackEnabled = ssrFallback.get();
                }
                if (ImGui.colorEdit3("Sky zenith", ssrZenith)) {
                    DUSsrData.skyZenith.set(ssrZenith[0], ssrZenith[1], ssrZenith[2]);
                }
                if (ImGui.colorEdit3("Sky horizon", ssrHorizon)) {
                    DUSsrData.skyHorizon.set(ssrHorizon[0], ssrHorizon[1], ssrHorizon[2]);
                }
                if (ImGui.sliderFloat("Reflected sun strength", ssrSunStr, 0.0f, 16.0f)) {
                    DUSsrData.sunStrength = ssrSunStr[0];
                }
                if (ImGui.sliderFloat("Reflected sun sharpness", ssrSunSharp, 16.0f, 2000.0f)) {
                    DUSsrData.sunSharpness = ssrSunSharp[0];
                }
                ImGui.text("Temporal accumulation (P2-2 Stage C: reprojected — valid under motion):");
                if (ImGui.checkbox("Enable temporal", ssrTemporal)) {
                    DUSsrData.temporalEnabled = ssrTemporal.get();
                }
                if (ImGui.sliderFloat("History feedback", ssrMaxFeedback, 0.0f, 0.97f)) {
                    DUSsrData.maxFeedback = ssrMaxFeedback[0];
                }
                if (!DUWaterData.enabled || !DUWater.shaderReady()) {
                    ImGui.text("(needs water enabled + the terrain inject active to produce reflections)");
                }
            }

            if (ImGui.collapsingHeader("Shadows (Stages A+B)")) {
                ImGui.text("Producer (Stage A): re-renders Sodium terrain (opaque + foliage) from the sun's");
                ImGui.text("POV into a depth map. Inspect the raw map in the Target Inspector.");
                if (ImGui.checkbox("Enable shadow pass (producer)", shadowEnabled)) {
                    DUShadowPass.enabled = shadowEnabled.get();
                }
                if (ImGui.sliderInt("Shadow map resolution", shadowResolution, 512, 8192)) {
                    DUShadowPass.resolution = shadowResolution[0];
                }
                if (ImGui.checkbox("Match render distance (shadow distance = render distance, capped)", shadowMatchRender)) {
                    DUShadowPass.matchRenderDistance = shadowMatchRender.get();
                }
                // When matching is on, coverage is driven each frame from render distance — reflect that in the
                // slider (read-only feel) and let the slider drive only when matching is off.
                shadowCoverage[0] = DUShadowPass.coverageBlocks;
                if (ImGui.sliderFloat("Coverage half-extent (blocks)", shadowCoverage, 8.0f, 384.0f)
                        && !DUShadowPass.matchRenderDistance) {
                    DUShadowPass.coverageBlocks = shadowCoverage[0];
                }
                if (ImGui.sliderFloat("Shadow depth height (vertical slab)", shadowDepthHeight, 8.0f, 320.0f)) {
                    DUShadowPass.depthHeight = shadowDepthHeight[0];
                }
                ImGui.text("(smaller = more depth contrast / short casters resolve; raise if shadows clip vertically)");
                if (ImGui.checkbox("Eye toward sun (flip if map looks lit from the wrong side)", shadowEyeTowardSun)) {
                    DUShadowPass.eyeTowardSun = shadowEyeTowardSun.get();
                }
                ImGui.text("(sun-path tilt is global now — Skybox > Sun path rotation moves disc AND shadows together)");
                if (ImGui.checkbox("Lock shadow azimuth (direction never rotates; detaches shadows from the sun disc)",
                        shadowLockAzimuth)) {
                    DUShadowPass.lockShadowAzimuth = shadowLockAzimuth.get();
                }
                if (ImGui.sliderFloat("Shadow azimuth (deg)", shadowAzimuth, 0.0f, 360.0f)) {
                    DUShadowPass.shadowAzimuthDeg = shadowAzimuth[0];
                }
                if (ImGui.checkbox("Own visible set (cast from all dirs, not just camera view)", shadowOwnVisibleSet)) {
                    DUShadowPass.ownVisibleSet = shadowOwnVisibleSet.get();
                }
                ImGui.text("(off = old camera-frustum cull: occluders behind/beside you stop casting)");
                ImGui.text("Leaf/cast bias (polygon offset): pushes occluders back; foliage self-shadows badly.");
                if (ImGui.sliderFloat("Cast bias units", shadowLeafUnits, 0.0f, 8.0f)) {
                    DUShadowPass.leafBiasUnits = shadowLeafUnits[0];
                }
                if (ImGui.sliderFloat("Cast bias slope factor", shadowLeafFactor, 0.0f, 8.0f)) {
                    DUShadowPass.leafBiasFactor = shadowLeafFactor[0];
                }

                ImGui.separator();
                ImGui.text("Receiver (Stage B): hard shadows multiplied onto sun-facing terrain. Tune bias to");
                ImGui.text("kill acne (sparkle) without peter-panning (shadows detaching from contact).");
                if (ImGui.checkbox("Apply hard shadows (receiver)", shadowApply)) {
                    DUShadowData.enabled = shadowApply.get();
                }
                if (ImGui.sliderFloat("Shadow strength", shadowStrength, 0.0f, 1.0f)) {
                    DUShadowData.strength = shadowStrength[0];
                }
                if (ImGui.sliderFloat("Ice shadow strength x", iceShadowStr, 0.5f, 3.0f)) {
                    DUShadowData.iceShadowStrength = iceShadowStr[0];
                }
                if (ImGui.checkbox("DEBUG: water shadow probe (blue = covered region owned by "
                        + "draw-time water/ice shadows)",
                        DUShadowData.waterShadowProbe)) {
                    DUShadowData.waterShadowProbe = !DUShadowData.waterShadowProbe;
                }
                if (ImGui.sliderFloat("Normal offset — base (texels)", shadowNormalOffset, 0.0f, 8.0f)) {
                    DUShadowData.normalOffset = shadowNormalOffset[0];
                }
                if (ImGui.sliderFloat("Normal offset — slope (texels/graze)", shadowSlopeBias, 0.0f, 8.0f)) {
                    DUShadowData.slopeBias = shadowSlopeBias[0];
                }
                if (ImGui.sliderFloat("Depth nudge (normalized; keep ~0)", shadowDepthBias, 0.0f, 0.002f, "%.5f")) {
                    DUShadowData.depthBias = shadowDepthBias[0];
                }
                if (ImGui.colorEdit3("Shadow tint", shadowTint)) {
                    DUShadowData.tint.set(shadowTint[0], shadowTint[1], shadowTint[2]);
                }
                ImGui.separator();
                ImGui.text("PCF softening (Stage C): Vogel-spiral filter, per-pixel IGN-rotated (TAA-stable).");
                if (ImGui.sliderFloat("PCF radius (texels)", shadowPcfRadius, 0.0f, 16.0f)) {
                    DUShadowData.pcfRadius = shadowPcfRadius[0];
                }
                if (ImGui.sliderFloat("Draw-time soften x (ice/water)", shadowDrawSoft, 1.0f, 6.0f)) {
                    DUShadowData.drawSoftScale = shadowDrawSoft[0];
                }
                if (ImGui.sliderInt("PCF taps", shadowPcfTaps, 1, 64)) {
                    DUShadowData.pcfTaps = shadowPcfTaps[0];
                }
                if (ImGui.sliderFloat("Penumbra (0 = constant; >0 = softer farther from contact)", shadowPcfPenumbra, 0.0f, 512.0f)) {
                    DUShadowData.pcfPenumbra = shadowPcfPenumbra[0];
                }
                ImGui.separator();
                ImGui.text("Distortion warp (P2-3): near-packing fisheye — reallocates map texels toward");
                ImGui.text("the camera, so close shadows sharpen at large coverage. Auto-scales with coverage.");
                if (ImGui.checkbox("Distortion warp", DUShadowData.warpEnabled)) {
                    DUShadowData.warpEnabled = !DUShadowData.warpEnabled;
                }
                ImGui.text(String.format("effective bias = %.3f  vsh inject: %s",
                        DUShadowData.runtimeWarpBias, DUShadowData.warpShaderReady ? "ready" : "not ready"));
                ImGui.separator();
                ImGui.text("Entity shadows (P2-4): re-flush the frame's collected entity/BE nodes");
                ImGui.text("sun's-eye into an own unwarped map. One extra entity draw per frame.");
                if (ImGui.checkbox("Entity shadows", DUShadowData.entityShadows)) {
                    DUShadowData.entityShadows = !DUShadowData.entityShadows;
                }
                if (ImGui.checkbox("Player shadow", DUShadowData.playerShadow)) {
                    DUShadowData.playerShadow = !DUShadowData.playerShadow;
                }
                ImGui.separator();
                ImGui.text("Colored shadows (Stage D): translucent occluders (stained glass, water) tint the");
                ImGui.text("sun instead of darkening. Adds a 3rd sun's-eye re-invoke (translucent) when on.");
                if (ImGui.checkbox("Enable colored shadows", shadowColored)) {
                    DUShadowData.coloredEnabled = shadowColored.get();
                    if (DUShadowData.coloredEnabled) {
                        DUShadowPass.resetColoredFailed();   // retry after a transient failure
                    }
                }
                if (ImGui.checkbox("Tint: all-faces batch rebuild (tier 2)", shadowTintRebuild)) {
                    DUShadowPass.tintAllFacesRebuild = shadowTintRebuild.get();
                }
                ImGui.text("(off = reuse camera batches: partial corner tint, for A/B bisecting)");
                if (ImGui.checkbox("Water casts colored shadows", shadowColoredWater)) {
                    DUShadowData.waterColoredShadows = shadowColoredWater.get();
                }
                if (ImGui.sliderFloat("Colored strength", shadowColoredStrength, 0.0f, 1.0f)) {
                    DUShadowData.coloredStrength = shadowColoredStrength[0];
                }
                if (ImGui.sliderFloat("Water tint opacity", shadowColoredWaterOpacity, 0.0f, 1.0f)) {
                    DUShadowData.coloredWaterOpacity = shadowColoredWaterOpacity[0];
                }
                if (ImGui.sliderInt("Colored PCF taps", shadowColoredTaps, 1, 32)) {
                    DUShadowData.coloredFilterTaps = shadowColoredTaps[0];
                }
                if (ImGui.sliderFloat("Colored PCF radius (texels)", shadowColoredRadius, 0.0f, 16.0f)) {
                    DUShadowData.coloredFilterRadius = shadowColoredRadius[0];
                }
                if (!DUShadowPass.isEnabled() && shadowEnabled.get()) {
                    ImGui.text("(shadow pass disabled itself — see the log; needs Sodium + the render hook)");
                }
                if (DUShadowData.enabled && !DUShadowPass.isEnabled()) {
                    ImGui.text("(receiver needs the producer enabled to have a map to sample)");
                }
            }

            DUTargetViewPanel.render();

            if (ImGui.collapsingHeader("Per-Frame UBO")) {
                ImGui.text(String.format("time = %.2f", currentTime()));
                ImGui.text(String.format("sunDir = (%.2f, %.2f, %.2f)",
                        DUFrameData.sunDir.x, DUFrameData.sunDir.y, DUFrameData.sunDir.z));
                if (ImGui.checkbox("Lock sun dir", lockSun)) {
                    DUFrameData.lockSunDir = lockSun.get();
                }

                if (ImGui.sliderFloat("Fog density", fog, 0f, 1f)) {
                    DUFrameData.fogDensity = fog[0];
                }
                if (ImGui.sliderFloat("Bloom intensity", bloom, 0f, 4f)) {
                    DUFrameData.bloomIntensity = bloom[0];
                }
                if (ImGui.colorEdit3("Sky tint", sky)) {
                    DUFrameData.skyTint.set(sky[0], sky[1], sky[2]);
                }
            }

            if (ImGui.collapsingHeader("VFX Test")) {
                ImGui.colorEdit3("Trail color", testColor);
                ImGui.sliderFloat("Trail width", testWidth, 0.02f, 1.0f);

                if (ImGui.button("Spawn test trail in front of camera")) {
                    spawnTestTrail();
                }
                ImGui.sameLine();
                if (ImGui.button("Clear trails")) {
                    DUWorldRenderer.clearTrails();
                }
                ImGui.text("Active trails: " + DUWorldRenderer.getTrails().size());
            }

            if (ImGui.collapsingHeader("Emissive Demo")) {
                if (ImGui.checkbox("Base (lit)", emBase)) {
                    DUEmissiveDemo.showBase = emBase.get();
                }
                ImGui.sameLine();
                if (ImGui.checkbox("Emissive", emEmissive)) {
                    DUEmissiveDemo.showEmissive = emEmissive.get();
                }
                ImGui.sameLine();
                if (ImGui.checkbox("Glow halo", emGlow)) {
                    DUEmissiveDemo.showGlow = emGlow.get();
                }

                ImGui.colorEdit3("Emissive color", emColor);
                if (ImGui.sliderFloat("Cube size", emSize, 0.1f, 2.0f)) {
                    // Live-resize already-spawned cubes (not just future spawns).
                    for (DUEmissiveDemo.DemoCube cube : DUEmissiveDemo.getCubes()) {
                        cube.size = emSize[0];
                    }
                }
                if (ImGui.sliderFloat("Emissive strength", emStrength, 0f, 4f)) {
                    DUEmissiveDemo.emissiveStrength = emStrength[0];
                }
                if (ImGui.sliderFloat("Pulse speed", emPulseSpeed, 0f, 1.0f)) {
                    DUEmissiveDemo.pulseSpeed = emPulseSpeed[0];
                }

                if (ImGui.button("Spawn cube in front of camera")) {
                    spawnDemoCube();
                }
                ImGui.sameLine();
                if (ImGui.button("Clear cubes")) {
                    DUEmissiveDemo.clearCubes();
                }
                ImGui.text("Active cubes: " + DUEmissiveDemo.getCubes().size());
            }

            if (ImGui.collapsingHeader("VFX / Screenshake")) {
                ImGui.sliderInt("Particle count", vfxCount, 1, 100);
                if (ImGui.button("Sparks")) spawnVfx(0);
                ImGui.sameLine();
                if (ImGui.button("Ichor splash")) spawnVfx(1);
                if (ImGui.button("Space dust")) spawnVfx(2);
                ImGui.sameLine();
                if (ImGui.button("Star twinkle")) spawnVfx(3);

                ImGui.separator();
                ImGui.sliderFloat("Shake intensity", shakeAmount, 0f, 5f);
                ImGui.sliderInt("Shake duration (ticks)", shakeDuration, 1, 60);
                if (ImGui.button("Screenshake")) {
                    DUScreenShake.shake(shakeAmount[0], shakeDuration[0]);
                }

                ImGui.separator();
                ImGui.text("Vortex");
                ImGui.sliderInt("Vortex count", vortexCount, 1, 300);
                ImGui.sliderFloat("Vortex radius", vortexRadius, 0.5f, 8f);
                ImGui.sliderFloat("Orbit speed", vortexOrbitSpeed, 0f, 0.8f);
                ImGui.sliderFloat("Burst speed", vortexBurstSpeed, 0f, 1.0f);
                if (ImGui.button("Implode vortex in front of camera")) {
                    spawnVortex();
                }
            }

            if (ImGui.collapsingHeader("Bolts")) {
                ImGui.sliderInt("Subdivisions", boltSegments, 1, 7);
                ImGui.sliderFloat("Displacement", boltDisp, 0f, 4f);
                ImGui.sliderFloat("Fork probability", boltFork, 0f, 1f);
                ImGui.sliderInt("Max fork depth", boltForkDepth, 0, 5);
                ImGui.sliderFloat("Base width", boltWidth, 0.02f, 0.4f);
                ImGui.colorEdit3("Bolt color", boltColor);
                ImGui.sliderInt("Lifetime (ticks)", boltLifetime, 2, 40);

                if (ImGui.button("Strike in front of camera")) {
                    spawnBolt();
                }
                ImGui.sameLine();
                if (ImGui.button("Clear bolts")) {
                    DUBolts.clear();
                }
                ImGui.text("Active bolts: " + DUBolts.count());
            }

            if (ImGui.collapsingHeader("Beams")) {
                ImGui.combo("Path", beamType, BEAM_TYPES);
                ImGui.sliderFloat("Beam width", beamWidth, 0.02f, 0.6f);
                ImGui.colorEdit3("Beam color", beamColor);
                ImGui.sliderFloat("Beam intensity", beamAlpha, 0.05f, 1.0f);
                ImGui.sliderInt("Beam lifetime", beamLifetime, 2, 200);
                ImGui.sliderFloat("Beam length", beamLength, 2f, 48f);

                int ty = beamType.get();
                if (ty == 1) {
                    ImGui.sliderFloat("Spiral radius", beamRadius, 0f, 2f);
                    ImGui.sliderFloat("Spiral turns", beamTurns, 0f, 16f);
                    ImGui.sliderFloat("Anim speed", beamAnim, 0f, 2f);
                } else if (ty == 2) {
                    ImGui.sliderFloat("Sine amplitude", beamAmplitude, 0f, 3f);
                    ImGui.sliderFloat("Sine frequency", beamFrequency, 0f, 12f);
                    ImGui.sliderFloat("Anim speed", beamAnim, 0f, 2f);
                } else if (ty == 3) {
                    ImGui.sliderFloat("Wobble amplitude", beamAmplitude, 0f, 3f);
                    ImGui.sliderFloat("Wobble frequency", beamFrequency, 0f, 12f);
                }

                if (ImGui.button("Fire beam from camera")) {
                    spawnBeam();
                }
                ImGui.sameLine();
                if (ImGui.button("Clear beams")) {
                    DUBeams.clear();
                }
                ImGui.text("Active beams: " + DUBeams.count());
            }

            if (ImGui.collapsingHeader("Skybox")) {
                if (ImGui.checkbox("Enable skybox", skyEnabled)) {
                    DUSkyRenderer.setEnabled(skyEnabled.get());
                }
                if (ImGui.sliderFloat("Sun path rotation (deg)", sunPathRotation, -60.0f, 60.0f)) {
                    DUFrameData.sunPathRotationDeg = sunPathRotation[0];
                }
                ImGui.text("Custom sun (P2-10): round disc + halo, suppresses the vanilla square");
                ImGui.text("sprite while on. Works with the skybox off. Same allowed-dimension gate.");
                if (ImGui.checkbox("Custom sun (round disc)", DUSkyRenderer.customSunEnabled)) {
                    DUSkyRenderer.customSunEnabled = !DUSkyRenderer.customSunEnabled;
                }
                if (ImGui.colorEdit3("Sun color", sunDiscColor)) {
                    DUSkyRenderer.sunColor.set(sunDiscColor[0], sunDiscColor[1], sunDiscColor[2]);
                }
                if (ImGui.sliderFloat("Sun radius (deg)", sunDiscRadius, 0.5f, 12.0f)) {
                    DUSkyRenderer.sunRadiusDeg = sunDiscRadius[0];
                }
                if (ImGui.sliderFloat("Sun edge softness", sunDiscSoft, 0.0f, 1.0f)) {
                    DUSkyRenderer.sunEdgeSoftness = sunDiscSoft[0];
                }
                if (ImGui.sliderFloat("Sun halo", sunDiscGlow, 0.0f, 2.0f)) {
                    DUSkyRenderer.sunGlow = sunDiscGlow[0];
                }
                if (ImGui.checkbox("Custom moon (round disc + phase)", DUSkyRenderer.customMoonEnabled)) {
                    DUSkyRenderer.customMoonEnabled = !DUSkyRenderer.customMoonEnabled;
                }
                if (ImGui.colorEdit3("Moon color", moonDiscColor)) {
                    DUSkyRenderer.moonColor.set(moonDiscColor[0], moonDiscColor[1], moonDiscColor[2]);
                }
                if (ImGui.sliderFloat("Moon radius (deg)", moonDiscRadius, 0.5f, 8.0f)) {
                    DUSkyRenderer.moonRadiusDeg = moonDiscRadius[0];
                }
                if (ImGui.sliderFloat("Moon edge softness", moonDiscSoft, 0.0f, 1.0f)) {
                    DUSkyRenderer.moonEdgeSoftness = moonDiscSoft[0];
                }
                if (ImGui.sliderFloat("Moon halo", moonDiscGlow, 0.0f, 1.0f)) {
                    DUSkyRenderer.moonGlow = moonDiscGlow[0];
                }
                ImGui.separator();
                ImGui.text("Aurora (volumetric): raymarched sine-wave curtain in a tilted world slab.");
                ImGui.text("Night-only, fades in rain. Steps = the quality/perf dial.");
                if (ImGui.checkbox("Aurora", DUSkyRenderer.auroraEnabled)) {
                    DUSkyRenderer.auroraEnabled = !DUSkyRenderer.auroraEnabled;
                }
                ImGui.text(String.format("effective strength = %.2f (night/weather/biome gated)  night seed = %.0f",
                        DUSkyRenderer.auroraRuntime, DUSkyRenderer.auroraSeed));
                if (ImGui.sliderFloat("Aurora strength", auroraStrength, 0.0f, 3.0f)) {
                    DUSkyRenderer.auroraStrength = auroraStrength[0];
                }
                if (ImGui.sliderInt("Raymarch steps", auroraSteps, 4, 64)) {
                    DUSkyRenderer.auroraSteps = auroraSteps[0];
                }
                if (ImGui.sliderFloat("Altitude above sea level", auroraHeight, 40.0f, 800.0f)) {
                    DUSkyRenderer.auroraHeight = auroraHeight[0];
                }
                if (ImGui.sliderFloat("Thickness", auroraThickness, 10.0f, 300.0f)) {
                    DUSkyRenderer.auroraThickness = auroraThickness[0];
                }
                if (ImGui.sliderFloat("Bottom fade", auroraBottomFade, 0.01f, 0.6f)) {
                    DUSkyRenderer.auroraBottomFade = auroraBottomFade[0];
                }
                if (ImGui.sliderFloat("Tilt (deg)", auroraTilt, -60.0f, 60.0f)) {
                    DUSkyRenderer.auroraTilt = auroraTilt[0];
                }
                if (ImGui.sliderFloat("Tilt axis yaw (deg)", auroraAxisYaw, 0.0f, 180.0f)) {
                    DUSkyRenderer.auroraAxisYaw = auroraAxisYaw[0];
                }
                if (ImGui.sliderInt("Bands", auroraBands, 1, 5)) {
                    DUSkyRenderer.auroraBands = auroraBands[0];
                }
                if (ImGui.sliderFloat("Band spacing", auroraBandSpacing, 100.0f, 1500.0f)) {
                    DUSkyRenderer.auroraBandSpacing = auroraBandSpacing[0];
                }
                if (ImGui.sliderFloat("Wave amplitude", auroraWaveAmp, 0.0f, 800.0f)) {
                    DUSkyRenderer.auroraWaveAmp = auroraWaveAmp[0];
                }
                if (ImGui.sliderFloat("Wave length", auroraWaveLen, 100.0f, 3000.0f)) {
                    DUSkyRenderer.auroraWaveLen = auroraWaveLen[0];
                }
                if (ImGui.sliderFloat("Curtain width", auroraWidth, 5.0f, 150.0f)) {
                    DUSkyRenderer.auroraWidth = auroraWidth[0];
                }
                if (ImGui.sliderFloat("Pattern scale", auroraScale, 0.2f, 4.0f)) {
                    DUSkyRenderer.auroraScale = auroraScale[0];
                }
                if (ImGui.sliderFloat("Aurora speed", auroraSpeed, 0.0f, 4.0f)) {
                    DUSkyRenderer.auroraSpeed = auroraSpeed[0];
                }
                if (ImGui.colorEdit3("Color bottom", auroraColA)) {
                    DUSkyRenderer.auroraColorA.set(auroraColA[0], auroraColA[1], auroraColA[2]);
                }
                if (ImGui.colorEdit3("Color mid", auroraColB)) {
                    DUSkyRenderer.auroraColorB.set(auroraColB[0], auroraColB[1], auroraColB[2]);
                }
                if (ImGui.checkbox("3-color gradient", DUSkyRenderer.auroraUse3)) {
                    DUSkyRenderer.auroraUse3 = !DUSkyRenderer.auroraUse3;
                }
                if (ImGui.colorEdit3("Color top", auroraColC)) {
                    DUSkyRenderer.auroraColorC.set(auroraColC[0], auroraColC[1], auroraColC[2]);
                }
                if (ImGui.sliderFloat("Gradient stop 1", auroraStop1, 0.02f, 0.95f)) {
                    DUSkyRenderer.auroraStop1 = auroraStop1[0];
                }
                if (ImGui.sliderFloat("Gradient stop 2", auroraStop2, 0.05f, 1.0f)) {
                    DUSkyRenderer.auroraStop2 = auroraStop2[0];
                }
                if (ImGui.checkbox("Cold biomes only", DUSkyRenderer.auroraColdBiomesOnly)) {
                    DUSkyRenderer.auroraColdBiomesOnly = !DUSkyRenderer.auroraColdBiomesOnly;
                }
                ImGui.separator();
                if (Minecraft.getInstance().level != null) {
                    var dim = Minecraft.getInstance().level.dimension().identifier();
                    ImGui.text("Dimension: " + dim);
                    ImBoolean allow = new ImBoolean(DUSkyRenderer.isDimensionAllowed(dim));
                    if (ImGui.checkbox("Render in this dimension", allow)) {
                        DUSkyRenderer.setDimensionAllowed(dim, allow.get());
                    }
                }
                if (ImGui.combo("Preset", skyPreset, SKY_PRESETS)) {
                    DUSkyRenderer.setActive(switch (skyPreset.get()) {
                        case 1 -> DUSkybox.thickAtmosphere();
                        case 2 -> DUSkybox.texturedNebula();
                        case 3 -> DUSkybox.cubemapSky();
                        default -> DUSkybox.airlessStarfield();
                    });
                }
                ImGui.text("Layers (composited top-down):");

                List<DUSkyLayer> layers = DUSkyRenderer.active().layers();
                for (int i = 0; i < layers.size(); i++) {
                    DUSkyLayer layer = layers.get(i);
                    ImGui.pushID(i);
                    ImBoolean en = new ImBoolean(layer.enabled);
                    if (ImGui.checkbox(layer.type.name(), en)) {
                        layer.enabled = en.get();
                    }
                    skyTmpFloat[0] = layer.opacity;
                    if (ImGui.sliderFloat("opacity", skyTmpFloat, 0f, 1f)) {
                        layer.opacity = skyTmpFloat[0];
                    }
                    skyTmp3[0] = layer.r;
                    skyTmp3[1] = layer.g;
                    skyTmp3[2] = layer.b;
                    if (ImGui.colorEdit3("color", skyTmp3)) {
                        layer.r = skyTmp3[0];
                        layer.g = skyTmp3[1];
                        layer.b = skyTmp3[2];
                    }
                    ImGui.popID();
                }
            }

            if (ImGui.collapsingHeader("Planets")) {
                if (ImGui.checkbox("Enable orbital planets", planetsEnabled)) {
                    DUPlanetRenderer.setEnabled(planetsEnabled.get());
                }
                ImGui.text("Ray-marched at AfterSky (shares the skybox view UBO).");
                ImGui.text("Note: planets render in the skybox's allowed dimension(s).");
                ImGui.text("Loaded planets: " + PlanetRegistry.size());

                if (ImGui.button("Spawn test planet in front of camera")) {
                    spawnTestPlanet();
                }
                ImGui.sameLine();
                if (ImGui.button("Reload from disk")) {
                    PlanetRegistry.loadAll();
                }
                ImGui.text("(Full multi-planet editor lands in Task 3.)");
            }
        }
        ImGui.end();
    }

    /** Verification helper — spawns a planet ~300 blocks ahead and persists it. */
    private static void spawnTestPlanet() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        var cam = mc.gameRenderer.getMainCamera();
        Vector3f fwd = new Vector3f(cam.forwardVector());
        Vector3f pos = new Vector3f(
                (float) cam.position().x, (float) cam.position().y, (float) cam.position().z)
                .add(new Vector3f(fwd).mul(300f));

        // Unique id so repeated clicks don't overwrite the same body.
        Identifier id = Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "test_planet_" + (PlanetRegistry.size() + 1));
        while (PlanetRegistry.contains(id)) {
            id = Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, id.getPath() + "_b");
        }
        PlanetRegistry.save(PlanetDef.createDefault(id, pos)
                .withTexture(Identifier.fromNamespaceAndPath(ElysiumAPI.MODID, "textures/planet/terra.png")));
    }

    private static void spawnBeam() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        var cam = mc.gameRenderer.getMainCamera();
        Vector3f fwd = new Vector3f(cam.forwardVector());

        Vector3f from = new Vector3f(
                (float) cam.position().x, (float) cam.position().y, (float) cam.position().z)
                .add(new Vector3f(fwd).mul(1.0f));
        Vector3f to = new Vector3f(
                (float) cam.position().x, (float) cam.position().y, (float) cam.position().z)
                .add(new Vector3f(fwd).mul(beamLength[0]));

        BeamPath path = switch (beamType.get()) {
            case 1 -> new SpiralBeam(beamRadius[0], beamTurns[0], beamAnim[0]);
            case 2 -> new SineBeam(beamAmplitude[0], beamFrequency[0], beamAnim[0]);
            case 3 -> new WobbleBeam(beamAmplitude[0], beamFrequency[0]);
            default -> StraightBeam.INSTANCE;
        };
        BeamConfig cfg = BeamConfig.builder()
                .segments(48)
                .baseWidth(beamWidth[0])
                .color(beamColor[0], beamColor[1], beamColor[2])
                .alpha(beamAlpha[0], beamAlpha[0])
                .lifetime(beamLifetime[0])
                .build();
        DUBeams.spawn(from, to, path, cfg);
    }

    private static void spawnBolt() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        var cam = mc.gameRenderer.getMainCamera();
        Vector3f fwd = new Vector3f(cam.forwardVector());
        fwd.y = 0f;
        if (fwd.lengthSquared() < 1.0e-4f) {
            fwd.set(0f, 0f, 1f);
        }
        fwd.normalize();

        float bx = (float) cam.position().x + fwd.x * 8f;
        float by = (float) cam.position().y;
        float bz = (float) cam.position().z + fwd.z * 8f;

        Vector3f end = new Vector3f(bx, by, bz);
        Vector3f start = new Vector3f(bx, by + 12f, bz);

        BoltConfig cfg = BoltConfig.builder()
                .segments(boltSegments[0])
                .displacement(boltDisp[0])
                .forkProbability(boltFork[0])
                .maxForkDepth(boltForkDepth[0])
                .baseWidth(boltWidth[0])
                .color(boltColor[0], boltColor[1], boltColor[2])
                .lifetime(boltLifetime[0])
                .build();
        DUBolts.spawn(start, end, cfg);
    }

    private static void spawnVfx(int kind) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        var cam = mc.gameRenderer.getMainCamera();
        Vector3f fwd = new Vector3f(cam.forwardVector());
        double x = cam.position().x + fwd.x * 3.0;
        double y = cam.position().y + fwd.y * 3.0;
        double z = cam.position().z + fwd.z * 3.0;
        int n = vfxCount[0];
        switch (kind) {
            case 0 -> DUVFX.sparks(mc.level, x, y, z, n);
            case 1 -> DUVFX.ichorSplash(mc.level, x, y, z, n);
            case 2 -> DUVFX.spaceDust(mc.level, x, y, z, n);
            case 3 -> DUVFX.pocketStarTwinkle(mc.level, x, y, z, n);
            default -> { }
        }
    }

    private static void spawnVortex() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        var cam = mc.gameRenderer.getMainCamera();
        Vector3f fwd = new Vector3f(cam.forwardVector());
        double cx = cam.position().x + fwd.x * 5.0;
        double cy = cam.position().y + fwd.y * 5.0;
        double cz = cam.position().z + fwd.z * 5.0;
        DUVFX.implodeVortex(mc.level, cx, cy, cz, vortexCount[0], vortexRadius[0],
                vortexOrbitSpeed[0], vortexBurstSpeed[0]);
    }

    private static void spawnDemoCube() {
        var cam = Minecraft.getInstance().gameRenderer.getMainCamera();
        Vector3f fwd = new Vector3f(cam.forwardVector());
        Vector3f center = new Vector3f(
                (float) cam.position().x,
                (float) cam.position().y,
                (float) cam.position().z).add(fwd.mul(4.0f));
        DUEmissiveDemo.addCube(new DUEmissiveDemo.DemoCube(
                center, emSize[0], emColor[0], emColor[1], emColor[2]));
    }

    /** helper: point the (locked) sun straight down the camera's view so god rays are visible. */
    private static void aimSunAtCamera() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        Vector3f fwd = new Vector3f(mc.gameRenderer.getMainCamera().forwardVector()).normalize();
        DUFrameData.sunDir.set(fwd);
        DUFrameData.lockSunDir = true;
        lockSun.set(true);
    }

    private static float currentTime() {
        var mc = Minecraft.getInstance();
        return mc.level == null ? 0f : mc.level.getGameTime();
    }

    private static void spawnTestTrail() {
        var cam = Minecraft.getInstance().gameRenderer.getMainCamera();
        Vector3f base = new Vector3f(
                (float) cam.position().x,
                (float) cam.position().y,
                (float) cam.position().z);
        Vector3f fwd = new Vector3f(cam.forwardVector());

        List<Vector3f> pts = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            float d = 2.0f + i * 0.4f;
            // gentle sine wiggle so the ribbon shape is visible
            Vector3f p = new Vector3f(base).add(new Vector3f(fwd).mul(d));
            p.y += (float) Math.sin(i * 0.6f) * 0.3f;
            pts.add(p);
        }
        DUWorldRenderer.addTrail(new DUWorldRenderer.ActiveTrail(
                pts, testWidth[0], testColor[0], testColor[1], testColor[2],
                1.0f, 0.0f));
    }
}

