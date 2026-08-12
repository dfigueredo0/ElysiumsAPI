package studio.elysium.api.mixin.sodium;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.LoadingModList;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Gates the Sodium mixins on Sodium actually being installed, with an EXPLICIT class-to-mod map.
 * Deliberately not positional: Veil's plugin parses a package segment index as the mod id, and
 * moving a class one package level silently disables the gate with no diagnostic. Here an
 * unmapped class in this config is a loud error (and still applies, preserving the
 * {@code require = 0} fail-soft contract).
 *
 * <p>Runs in the loading layer — must not touch Minecraft, Sodium, or ElysiumAPI game classes;
 * mod presence comes from {@link LoadingModList}, logging from a local slf4j logger.</p>
 */
public final class SodiumMixinPlugin implements IMixinConfigPlugin {

    private static final Logger LOGGER = LoggerFactory.getLogger("ElysiumAPI/SodiumMixinPlugin");

    private static final String PKG = "studio.elysium.api.mixin.sodium.";
    private static final Map<String, String> REQUIRED_MOD = Map.of(
            PKG + "SodiumShaderLoaderMixin", "sodium",
            PKG + "SodiumShaderChunkRendererMixin", "sodium",
            PKG + "DefaultChunkRendererMixin", "sodium");

    private boolean sodiumPresent;


    @Override
    public void onLoad(String mixinPackage) {
        boolean present;
        try {
            present = FMLLoader.getCurrent().getLoadingModList().getModFileById("sodium") != null;
        } catch (Throwable t) {
            // Loading-list not queryable this early on some setup: fall back to applying
            // everything — require = 0 still makes a missing target a silent no-op.
            LOGGER.warn("Could not query LoadingModList ({}); applying Sodium mixins unconditionally.",
                    t.toString());
            present = true;
        }
        sodiumPresent = present;
        LOGGER.info("Sodium {} — Sodium terrain mixins {}.",
                present ? "detected" : "not detected", present ? "enabled" : "skipped");
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        String requiredMod = REQUIRED_MOD.get(mixinClassName);
        if (requiredMod == null) {
            LOGGER.error("Mixin {} is in the Sodium config but not in SodiumMixinPlugin's map;"
                    + " applying unconditionally. Add it to REQUIRED_MOD.", mixinClassName);
            return true;
        }
        return sodiumPresent;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
