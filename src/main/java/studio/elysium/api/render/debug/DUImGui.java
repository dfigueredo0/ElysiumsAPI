package studio.elysium.api.render.debug;

import com.mojang.blaze3d.platform.InputConstants;
import foundry.imgui.api.ImGuiMCEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import org.lwjgl.glfw.GLFW;
import studio.elysium.api.ElysiumAPI;

@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public final class DUImGui {
    private static boolean ENABLED = false;
    private static boolean INITIALIZED = false;

    private static final KeyMapping TOGGLE_KEY = new KeyMapping(
            "key.elysiumsapi.toggle_debug_overlay", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F6, KeyMapping.Category.DEBUG);
    private static final KeyMapping CURSOR_KEY = new KeyMapping(
            "key.elysiumsapi.debug_cursor", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_LEFT_ALT, KeyMapping.Category.DEBUG);

    private static boolean cursorFree = false;
    private static boolean weReleased = false;

    private DUImGui() { }

    @SubscribeEvent
    static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(TOGGLE_KEY);
        event.register(CURSOR_KEY);
    }

    @SubscribeEvent
    static void onClientTick(ClientTickEvent.Post event) {
        while (TOGGLE_KEY.consumeClick()) {
            if (INITIALIZED) {
                toggle();
                cursorFree = ENABLED;
            } else {
                ElysiumAPI.LOGGER.warn("Debug overlay toggle pressed, but ImGuiMC is not installed.");
            }
        }
        while (CURSOR_KEY.consumeClick()) {
            if (ENABLED) {
                cursorFree = !cursorFree;
            }
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.screen != null) {
            return; // a Screen owns the cursor; don't fight it
        }
        MouseHandler mouse = mc.mouseHandler;
        boolean want = ENABLED && cursorFree;
        if (want && mouse.isMouseGrabbed()) {
            mouse.releaseMouse();
            weReleased = true;
        } else if (!want && weReleased && !mouse.isMouseGrabbed()) {
            mouse.grabMouse();
            weReleased = false;
        }
    }

    public static boolean available() {
        ElysiumAPI.LOGGER.info(ModList.get().isLoaded("imguimc") ? ": ImGuiMC available" : ": ImGuiMC not available");
        return ModList.get().isLoaded("imguimc");
    }
    public static boolean enabled() { return ENABLED; }
    public static void toggle() {
        ENABLED = !ENABLED;
    }
    public static void setEnabled(boolean value) {
        ENABLED = value;
    }

    public static void init() {
        if (INITIALIZED || !available()) return;
        INITIALIZED = true;
        try {
            ImGuiMCEvents.INSTANCE.preRenderImGuiEvent(DUImGui::drawAll);
            ElysiumAPI.LOGGER.info("[Dragon Universe] ImGui debug overlay initialized.");
        } catch (Throwable t) {
            ElysiumAPI.LOGGER.warn("[Dragon Universe] ImGui debug overlay initialization failed.", t);
        }
    }

    public static void drawAll() {
        if (!ENABLED)
            return;
        DUDebugWindows.render();
        DUPlanetEditor.render();
    }
}
