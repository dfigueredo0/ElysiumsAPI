package studio.elysium.api;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import studio.elysium.api.planet.PlanetRegistry;
import studio.elysium.api.render.backend.TerrainBackends;
import studio.elysium.api.render.core.DUPresets;
import studio.elysium.api.render.debug.DUImGui;
import studio.elysium.api.render.post.DUPostChain;

@Mod(value = ElysiumAPI.MODID, dist = Dist.CLIENT)
@EventBusSubscriber(modid = ElysiumAPI.MODID, value = Dist.CLIENT)
public class ElysiumAPIClient {
    public ElysiumAPIClient(ModContainer container) {
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
    }

    @SubscribeEvent
    static void onClientSetup(FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            // Seed compiled-in defaults to disk once, so users have an editable file; load applies
            // any edits on later runs. Then enable the look stack — without this the whole renderer
            // is dark (the only other setter is an unreachable ImGui checkbox).
            if (!DUPresets.exists("default")) {
                DUPresets.save("default");
            }
            String err = DUPresets.load("default");
            if (err != null) {
                ElysiumAPI.LOGGER.warn("Default preset load failed ({}); using compiled-in values.", err);
            }
            DUPostChain.setEnabled(true);
            // Which terrain renderer carries the injected feature GLSL / MRT / re-invoke.
            TerrainBackends.select();
            // Bodies come from config/elysiumapi/planets/*.json; the ImGui editor's "Reload" button
            // is not a load path, it is a re-load path.
            PlanetRegistry.loadAll();
            // Registers the overlay draw callback if ImGuiMC is present. Toggled in-game with the
            // keybind DUImGui owns; without this call the whole debug UI is unreachable.
            DUImGui.init();
            ElysiumAPI.LOGGER.info("Look stack enabled; preset 'default' loaded.");
        });
    }
}
