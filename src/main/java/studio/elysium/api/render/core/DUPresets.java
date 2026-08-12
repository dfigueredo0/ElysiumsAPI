package studio.elysium.api.render.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.neoforged.fml.loading.FMLPaths;
import studio.elysium.api.ElysiumAPI;
import studio.elysium.api.render.foliage.DUFoliage;
import studio.elysium.api.render.post.DUPostChain;
import studio.elysium.api.render.post.DUShadowPass;
import studio.elysium.api.render.sky.DUAtmosphereLuts;
import studio.elysium.api.render.sky.DUSkyRenderer;
import studio.elysium.api.render.water.DUWater;
import studio.elysium.api.render.water.DUWaterSim;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * ENB-style preset system (roadmap item F): every look-stack tunable is a <b>public static
 * non-final</b> {@code float}/{@code int}/{@code boolean}/{@code float[]} field on one of the
 * {@link #CLASSES} below — the same fields ImGui writes and the per-frame UBO uploads read. A
 * preset is just those fields serialized to JSON: {@code {"DUSsaoData": {"radius": 1.2, ...}}} in
 * {@code config/elysiumapi/presets/<name>.json}. Sharing a look = sharing the file.
 *
 * <p>Hot-reload is free: {@link #load} writes the fields, the next frame's UBO push picks them up.
 * No restart, no re-init. Unknown classes/fields in a loaded file are skipped (forward/backward
 * compatible); fields absent from the file keep their current value.</p>
 *
 * <p>ponytail: runtime-state fields (smoothed wetness, frame counters) ride along in the JSON —
 * harmless, they're recomputed next frame; not worth an annotation system to exclude. ImGui slider
 * holders are init-once, so after a Load the debug sliders can show stale values until moved —
 * the real settings Screen (later polish) reads fields directly and won't have this.</p>
 */
public final class DUPresets {
    /** Every class whose public static mutable primitives are look tunables. */
    private static final Class<?>[] CLASSES = {
            DULookData.class, DUSsaoData.class, DUGodrayData.class, DUGradeData.class,
            DUFogData.class, DUFrameData.class, DUShadowData.class, DUSsrData.class,
            DUTaaData.class, DUWaterData.class, DUWetData.class,
            DUFoliage.class, DUMaterialAtlas.class, DUPostChain.class,
            DUWater.class, DUWaterSim.class, DUShadowPass.class, DUSkyRenderer.class,
            DUAtmosphereLuts.class,
    };

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private DUPresets() {}

    private static Path dir() {
        return FMLPaths.CONFIGDIR.get().resolve(ElysiumAPI.MODID).resolve("presets");
    }

    private static boolean tunable(Field f) {
        int m = f.getModifiers();
        if (!Modifier.isStatic(m) || !Modifier.isPublic(m) || Modifier.isFinal(m)) {
            return false;
        }
        Class<?> t = f.getType();
        return t == float.class || t == int.class || t == boolean.class || t == float[].class;
    }

    /** Save the current look to {@code <name>.json}. Returns null on success, else an error string. */
    public static String save(String name) {
        try {
            Map<String, Map<String, Object>> out = new LinkedHashMap<>();
            for (Class<?> cls : CLASSES) {
                Map<String, Object> vals = new LinkedHashMap<>();
                for (Field f : cls.getDeclaredFields()) {
                    if (tunable(f)) {
                        vals.put(f.getName(), f.get(null));
                    }
                }
                if (!vals.isEmpty()) {
                    out.put(cls.getSimpleName(), vals);
                }
            }
            Files.createDirectories(dir());
            Files.writeString(dir().resolve(sanitize(name) + ".json"), GSON.toJson(out));
            return null;
        } catch (Throwable t) {
            ElysiumAPI.LOGGER.warn("[Elysium's API] Preset save failed.", t);
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    /** Load {@code <name>.json} onto the live fields (next frame's UBO push applies it). */
    public static String load(String name) {
        try {
            Path file = dir().resolve(sanitize(name) + ".json");
            JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            for (Class<?> cls : CLASSES) {
                JsonElement section = root.get(cls.getSimpleName());
                if (section == null || !section.isJsonObject()) {
                    continue;
                }
                JsonObject vals = section.getAsJsonObject();
                for (Field f : cls.getDeclaredFields()) {
                    JsonElement v = vals.get(f.getName());
                    if (v == null || !tunable(f)) {
                        continue;
                    }
                    Class<?> t = f.getType();
                    if (t == float.class) {
                        f.setFloat(null, v.getAsFloat());
                    } else if (t == int.class) {
                        f.setInt(null, v.getAsInt());
                    } else if (t == boolean.class) {
                        f.setBoolean(null, v.getAsBoolean());
                    } else {
                        // float[]: write in place when lengths match (other code holds the reference).
                        JsonArray arr = v.getAsJsonArray();
                        float[] cur = (float[]) f.get(null);
                        if (cur != null && cur.length == arr.size()) {
                            for (int i = 0; i < cur.length; i++) {
                                cur[i] = arr.get(i).getAsFloat();
                            }
                        }
                    }
                }
            }
            return null;
        } catch (Throwable t) {
            ElysiumAPI.LOGGER.warn("[Elysium's API] Preset load failed.", t);
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    /** Preset names on disk (no extension), sorted. */
    public static List<String> list() {
        List<String> names = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir())) {
            files.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .forEach(p -> {
                        String n = p.getFileName().toString();
                        names.add(n.substring(0, n.length() - 5));
                    });
        } catch (IOException ignored) {
            // dir absent = no presets yet
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    public static boolean exists(String name) {
        return Files.exists(dir().resolve(sanitize(name) + ".json"));
    }

    public static void delete(String name) {
        try {
            Files.deleteIfExists(dir().resolve(sanitize(name) + ".json"));
        } catch (IOException t) {
            ElysiumAPI.LOGGER.warn("[Elysium's API] Preset delete failed.", t);
        }
    }

    /** Filename safety: keep [a-zA-Z0-9 _-], collapse everything else to '_'. */
    private static String sanitize(String name) {
        String s = name.strip().replaceAll("[^a-zA-Z0-9 _-]", "_");
        return s.isEmpty() ? "preset" : s;
    }
}
