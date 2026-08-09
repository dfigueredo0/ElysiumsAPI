package studio.elysium.api.render.debug;

import foundry.imgui.api.ImGuiMCEvents;
import net.neoforged.fml.ModList;
import studio.elysium.api.ElysiumAPI;

public final class DUImGui {
    private static boolean ENABLED = false;
    private static boolean INITIALIZED = false;

    private DUImGui() { }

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
