package studio.elysium.api.render.core;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Tiny std140 UBO for the underwater scene-fog pass ({@code du_underwater}): two {@code vec4}s
 * = {@code uFog (color.rgb, unused)} + {@code uSigma (per-channel extinction, unused)}. Sibling to
 * {@link DUSsaoData}; the pass also reads {@link DUViewData} for the inverse projection (to
 * linearise depth into a view-space distance).
 */
public final class DUWaterFogData {
    public static final int STD140_SIZE = 48; // three vec4

    private static GpuBuffer buffer;
    private static ByteBuffer cpu;

    private DUWaterFogData() {}

    private static void ensure() {
        if (buffer != null) {
            return;
        }
        cpu = MemoryUtil.memAlloc(STD140_SIZE);
        buffer = RenderSystem.getDevice().createBuffer(
                () -> "Elysium DUWaterFog UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                STD140_SIZE
        );
    }

    public static void upload() {
        ensure();
        cpu.clear();
        // Fog target = base colour blended toward the LIVE sky (same environment-attribute
        // source the SSR/planar sky fallbacks use): daylight = bright milky column, sunset
        // bleeds pink into the haze, night goes dark — instead of one dark constant that
        // read as black depths.
        float fr = DUWaterData.underwaterFogColor.x;
        float fg = DUWaterData.underwaterFogColor.y;
        float fb = DUWaterData.underwaterFogColor.z;
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.level != null) {
            int sky = mc.level.environmentAttributes().getValue(
                    net.minecraft.world.attribute.EnvironmentAttributes.SKY_COLOR,
                    mc.gameRenderer.getMainCamera().position(), null);
            float m = DUWaterData.underwaterSkyMix;
            fr += (net.minecraft.util.ARGB.red(sky) / 255.0F - fr) * m;
            fg += (net.minecraft.util.ARGB.green(sky) / 255.0F - fg) * m;
            fb += (net.minecraft.util.ARGB.blue(sky) / 255.0F - fb) * m;
        }
        cpu.putFloat(fr).putFloat(fg).putFloat(fb)
                .putFloat(DUWaterData.underwaterFog ? 1.0F : 0.0F);
        cpu.putFloat(DUWaterData.underwaterSigma.x * DUWaterData.underwaterFogDensity)
                .putFloat(DUWaterData.underwaterSigma.y * DUWaterData.underwaterFogDensity)
                .putFloat(DUWaterData.underwaterSigma.z * DUWaterData.underwaterFogDensity)
                .putFloat(0.0F);
        // uShaft: strength zeroed when the sun's-eye map isn't live this frame (sampler is inert;
        // mirrors the pass gate in DUPostChain so the shader never marches a stale light matrix).
        float shaft = (studio.elysium.api.render.post.DUShadowPass.isEnabled()
                && studio.elysium.api.render.post.DUShadowPass.hasMap()
                && studio.elysium.api.render.post.DUShadowPass.depthView() != null)
                ? DUWaterData.shaftStrength : 0.0F;
        cpu.putFloat(shaft).putFloat(48.0F).putFloat(0.0F).putFloat(0.0F);
        cpu.flip();
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(0, STD140_SIZE), cpu);
    }

    public static GpuBufferSlice slice() {
        ensure();
        return buffer.slice(0, STD140_SIZE);
    }

    public static void close() {
        if (buffer != null) {
            buffer.close();
            buffer = null;
        }
        if (cpu != null) {
            MemoryUtil.memFree(cpu);
            cpu = null;
        }
    }
}
