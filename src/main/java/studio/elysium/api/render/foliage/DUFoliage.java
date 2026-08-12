package studio.elysium.api.render.foliage;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryUtil;
import studio.elysium.api.ElysiumAPI;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * P2-8 wavy foliage: vertex sway for plants/leaves in Sodium's terrain shader, driven by an
 * atlas-space <b>sway-weight mask</b>. The injected VSH (see {@code SodiumShaderLoaderMixin}) does a
 * single texture fetch at the vertex's atlas UV — no per-vertex sprite loops, no block IDs.
 *
 * <p>The mask is an R8 texture in block-atlas UV space, built CPU-side from a fixed list of vanilla
 * foliage sprites ({@link #classify}): ground-anchored plants get a vertical gradient (top sways,
 * base pinned), tall-plant {@code _top} halves start at half weight, leaves sway uniformly, vines
 * hang-sway uniformly. Each sprite's rect is filled expanded by one mask texel so quad-corner UVs
 * always land on a filled texel under NEAREST sampling.</p>
 *
 * <p>ponytail ceilings: fixed vanilla sprite list (modded plants don't sway — extend the list);
 * the 1-texel rect expansion can graze an atlas-adjacent sprite's edge (invisible at default
 * amplitude); rebuild detection fingerprints one sprite's UV rect (repacks that keep it identical
 * are assumed to keep everything — the debug button forces a rebuild).</p>
 */
public final class DUFoliage {
    /** Texture unit for the mask on Sodium's program (water uses 6/7 — stay clear). */
    // Unit 15: OUTSIDE GlStateManager's tracked range (0-11) and shared by nothing else (shadow
    // maps sit on 12-14). The old unit 8 collided with DUWater's noise pack AND sat inside the
    // tracked range, where one raw (cache-bypassing) bind of another texture desyncs the cache and
    // every later cached mask rebind silently no-ops — sway dead, no error (found 2026-08-11 via
    // the bind probe: real unit 8 held a foreign texture while the cache believed the mask was
    // bound). Untracked unit + raw binds = the same proven idiom as the shadow-map units.
    private static final int MASK_UNIT = 15;
    private static final int MASK_SIZE = 1024;

    public static boolean enabled = true;
    /** Sway amplitude in blocks (at weight 1). */
    public static float strength = 0.045F;
    public static float speed = 1.0F;
    /** Extra sway multiplier at full rain (storm gusts). */
    public static float rainBoost = 1.5F;

    private static int maskGlId = 0;
    private static float[] fingerprint = null;   // short_grass UV rect at last build
    private static boolean warnedBuild = false;

    private enum Cls { GRAD, GRAD_TOP, LEAF, HANG }

    private DUFoliage() {}

    /** Force a mask rebuild (debug button / after resource reload weirdness). */
    public static void invalidateMask() {
        fingerprint = null;
    }

    private static Map<Identifier, Cls> classify() {
        Map<Identifier, Cls> m = new LinkedHashMap<>();
        // Ground-anchored: gradient (top of sprite sways, base pinned).
        String[] grad = {
                "short_grass", "grass", "fern", "dandelion", "poppy", "blue_orchid", "allium",
                "azure_bluet", "red_tulip", "orange_tulip", "white_tulip", "pink_tulip",
                "oxeye_daisy", "cornflower", "lily_of_the_valley", "wither_rose", "torchflower",
                "sugar_cane", "tall_grass_bottom", "large_fern_bottom", "sunflower_bottom",
                "lilac_bottom", "rose_bush_bottom", "peony_bottom", "pitcher_plant_bottom",
                "oak_sapling", "spruce_sapling", "birch_sapling", "jungle_sapling", "acacia_sapling",
                "dark_oak_sapling", "cherry_sapling", "pale_oak_sapling", "mangrove_propagule",
                "crimson_fungus", "warped_fungus", "crimson_roots", "warped_roots", "nether_sprouts",
                "wheat_stage0", "wheat_stage1", "wheat_stage2", "wheat_stage3", "wheat_stage4",
                "wheat_stage5", "wheat_stage6", "wheat_stage7",
                "carrots_stage0", "carrots_stage1", "carrots_stage2", "carrots_stage3",
                "potatoes_stage0", "potatoes_stage1", "potatoes_stage2", "potatoes_stage3",
                "beetroots_stage0", "beetroots_stage1", "beetroots_stage2", "beetroots_stage3",
                "sweet_berry_bush_stage0", "sweet_berry_bush_stage1", "sweet_berry_bush_stage2",
                "sweet_berry_bush_stage3",
                "nether_wart_stage0", "nether_wart_stage1", "nether_wart_stage2",
        };
        // Upper halves of two-block plants: start at half weight.
        String[] gradTop = {
                "tall_grass_top", "large_fern_top", "sunflower_front", "sunflower_back",
                "sunflower_top", "lilac_top", "rose_bush_top", "peony_top", "pitcher_plant_top",
        };
        String[] leaf = {
                "oak_leaves", "spruce_leaves", "birch_leaves", "jungle_leaves", "acacia_leaves",
                "dark_oak_leaves", "cherry_leaves", "pale_oak_leaves", "mangrove_leaves",
                "azalea_leaves", "flowering_azalea_leaves",
        };
        String[] hang = {
                "vine", "weeping_vines", "weeping_vines_plant", "twisting_vines",
                "twisting_vines_plant", "cave_vines", "cave_vines_plant", "cave_vines_lit",
                "cave_vines_plant_lit", "hanging_roots", "spore_blossom",
                "pale_hanging_moss", "pale_hanging_moss_tip", "mangrove_propagule_hanging",
        };
        for (String s : grad) m.put(Identifier.withDefaultNamespace("block/" + s), Cls.GRAD);
        for (String s : gradTop) m.put(Identifier.withDefaultNamespace("block/" + s), Cls.GRAD_TOP);
        for (String s : leaf) m.put(Identifier.withDefaultNamespace("block/" + s), Cls.LEAF);
        for (String s : hang) m.put(Identifier.withDefaultNamespace("block/" + s), Cls.HANG);
        return m;
    }

    /** Weight (0..255) for a mask texel at relative height {@code relV} (0 = sprite top) of a sprite. */
    private static int weight(Cls cls, float relV) {
        return switch (cls) {
            case GRAD -> Math.round(255.0F * (1.0F - relV));
            case GRAD_TOP -> Math.round(255.0F * (0.5F + 0.5F * (1.0F - relV)));
            case LEAF -> 153;   // 0.6 uniform — the whole canopy breathes
            case HANG -> 178;   // 0.7 uniform
        };
    }

    /** Build (or rebuild) the mask if the atlas changed. Returns the mask GL id, 0 if unavailable. */
    private static int ensureMask() {
        AbstractTexture tex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
        if (!(tex instanceof TextureAtlas atlas)) {
            return 0;
        }
        TextureAtlasSprite probe = atlas.getSprite(Identifier.withDefaultNamespace("block/short_grass"));
        float[] fp = { probe.getU0(), probe.getV0(), probe.getU1(), probe.getV1() };
        if (maskGlId != 0 && fingerprint != null
                && fp[0] == fingerprint[0] && fp[1] == fingerprint[1]
                && fp[2] == fingerprint[2] && fp[3] == fingerprint[3]) {
            return maskGlId;
        }
        try {
            buildMask(atlas);
            fingerprint = fp;
        } catch (Throwable t) {
            if (!warnedBuild) {
                warnedBuild = true;
                ElysiumAPI.LOGGER.warn("[Elysium's API] Foliage mask build failed; wavy foliage disabled.", t);
            }
            enabled = false;
            return 0;
        }
        return maskGlId;
    }

    private static void buildMask(TextureAtlas atlas) {
        TextureAtlasSprite missing = atlas.missingSprite();
        ByteBuffer buf = MemoryUtil.memCalloc(MASK_SIZE * MASK_SIZE);
        try {
            for (Map.Entry<Identifier, Cls> e : classify().entrySet()) {
                TextureAtlasSprite sprite = atlas.getSprite(e.getKey());
                if (sprite == missing) {
                    continue;   // sprite absent in this MC version/pack — fine
                }
                // Rect in mask texels, expanded by 1 so corner UVs land inside under NEAREST.
                int x0 = Math.max(0, (int) Math.floor(sprite.getU0() * MASK_SIZE) - 1);
                int x1 = Math.min(MASK_SIZE - 1, (int) Math.ceil(sprite.getU1() * MASK_SIZE));
                int y0 = Math.max(0, (int) Math.floor(sprite.getV0() * MASK_SIZE) - 1);
                int y1 = Math.min(MASK_SIZE - 1, (int) Math.ceil(sprite.getV1() * MASK_SIZE));
                float vSpan = Math.max(1.0e-6F, sprite.getV1() - sprite.getV0());
                for (int y = y0; y <= y1; y++) {
                    float relV = Math.clamp(((y + 0.5F) / MASK_SIZE - sprite.getV0()) / vSpan, 0.0F, 1.0F);
                    int w = weight(e.getValue(), relV);
                    for (int x = x0; x <= x1; x++) {
                        int idx = y * MASK_SIZE + x;
                        if ((buf.get(idx) & 0xFF) < w) {   // max wins where expansions overlap
                            buf.put(idx, (byte) w);
                        }
                    }
                }
            }
            if (maskGlId == 0) {
                maskGlId = GL11C.glGenTextures();
            }
            // Build on the mask's own unit so no Sodium sampler binding on the active unit is
            // clobbered. RAW GL: GlStateManager.TEXTURES only tracks units 0-11 — unit 15 through
            // it throws AIOOBE, and raw calls on an untracked unit can't desync its cache as long
            // as the active unit is restored to the value it believes (0).
            org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0 + MASK_UNIT);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, maskGlId);
            // Reset unpack state: mid-session rebuilds run after animated-sprite uploads which leave
            // GL_UNPACK_ROW_LENGTH/SKIP_* set for sub-image copies — with them nonzero our tightly
            // packed 1024x1024 upload reads with the wrong stride and the weights land on the wrong
            // atlas regions (the "ground sways after rebuild" bug). First build at world load only
            // worked because the state was still default.
            GL11C.glPixelStorei(GL11C.GL_UNPACK_ROW_LENGTH, 0);
            GL11C.glPixelStorei(GL11C.GL_UNPACK_SKIP_ROWS, 0);
            GL11C.glPixelStorei(GL11C.GL_UNPACK_SKIP_PIXELS, 0);
            GL11C.glPixelStorei(GL11C.GL_UNPACK_ALIGNMENT, 1);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_R8, MASK_SIZE, MASK_SIZE, 0,
                    GL11C.GL_RED, GL11C.GL_UNSIGNED_BYTE, buf);
            org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0);
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    /**
     * Bind the foliage uniforms + mask onto the currently-bound terrain program — Sodium's (every
     * pass {@code begin} TAIL; cutout plants draw in the non-translucent passes; the shadow re-invoke
     * shares the program, so the shadow map sways identically) or the vanilla backend's
     * ({@code trySetup} RETURN via {@code DUEntityNormals.onDrawSetup}). Missing uniforms (inject
     * absent) are silent no-ops via the location check.
     */
    public static void bindUniforms() {
        int prog = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        if (prog == 0) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        int mask = enabled ? ensureMask() : 0;
        boolean on = enabled && mask != 0 && mc.level != null;
        u1f(prog, "du_FoliageEnabled", on ? 1.0F : 0.0F);
        if (!on) {
            return;
        }
        // RAW GL on the untracked unit (see MASK_UNIT). The sampler-object slot is cleared too:
        // a leftover GpuSampler bound on the unit would override the mask's NEAREST/clamp params.
        org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0 + MASK_UNIT);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, mask);
        org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0);
        org.lwjgl.opengl.GL33C.glBindSampler(MASK_UNIT, 0);
        u1i(prog, "du_FoliageMask", MASK_UNIT);
        u1f(prog, "du_FolTime", currentTime());
        var cam = mc.gameRenderer.getMainCamera().position();
        u2f(prog, "du_FolCam", (float) (cam.x % 4096.0), (float) (cam.z % 4096.0));
        float gust = 1.0F + rainBoost * mc.level.getRainLevel(1.0F);
        u1f(prog, "du_FolStrength", strength * gust);
        u1f(prog, "du_FolSpeed", speed);
    }

    /** The sway clock bound as {@code du_FolTime} (~seconds). Single formula — the P3-1
     *  velocity pass stashes this each frame as the "previous" phase. 0 without a level. */
    public static float currentTime() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return 0.0F;
        }
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        return (mc.level.getGameTime() + partial) * 0.05F;
    }

    private static final int GL13_TEXTURE0 = 0x84C0; // GL13C.GL_TEXTURE0

    public static void close() {
        if (maskGlId != 0) {
            GL11C.glDeleteTextures(maskGlId);
            maskGlId = 0;
        }
        fingerprint = null;
    }

    private static void u1i(int prog, String name, int v) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform1i(loc, v);
        }
    }

    private static void u1f(int prog, String name, float v) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform1f(loc, v);
        }
    }

    private static void u2f(int prog, String name, float x, float y) {
        int loc = GL20C.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20C.glUniform2f(loc, x, y);
        }
    }
}
