package studio.elysium.api.render.backend;

import net.neoforged.fml.ModList;
import studio.elysium.api.ElysiumAPI;

/** Backend selection: once, at client setup, by mod presence. */
public final class TerrainBackends {

    /** Pre-init placeholder only — {@link #select()} always installs a real backend. */
    public static final TerrainBackend NONE = new TerrainBackend() {
        @Override
        public String id() {
            return "none";
        }

        @Override
        public boolean available() {
            return false;
        }

        @Override
        public boolean shaderReady() {
            return false;
        }

        @Override
        public String statusSummary() {
            return "terrain backend: none (select() has not run)";
        }
    };

    private static TerrainBackend active = NONE;

    private TerrainBackends() {}

    /** Called once from client setup, before any terrain feature is consulted. */
    public static void select() {
        active = ModList.get().isLoaded("sodium") ? new SodiumTerrainBackend() : new VanillaTerrainBackend();
        ElysiumAPI.LOGGER.info("Terrain backend selected: {}", active.id());
    }

    public static TerrainBackend active() {
        return active;
    }
}
