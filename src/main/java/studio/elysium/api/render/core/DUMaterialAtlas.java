package studio.elysium.api.render.core;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.Tags;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryUtil;
import studio.elysium.api.ElysiumAPI;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Path B material system: a per-fragment <b>material-class ID</b> delivered through an R8 texture in
 * block-atlas UV space (the {@code DUFoliage} mask pattern), replacing atlas-UV-bounds sprite guessing.
 * One NEAREST fetch at {@code v_TexCoord} in the injected terrain fsh classifies the fragment.
 *
 * <p>Built data-driven at first use (and on atlas repack): walk the block registry, resolve every
 * block state's baked model quads ({@link BlockStateModelSet} → {@link BlockStateModel#collectParts}
 * → {@link BlockStateModelPart#getQuads}), classify the <i>block state</i> by tags/registry data, and
 * paint each quad sprite's atlas rect with the class ID. Modded blocks participate automatically via
 * the same tags. Fluids don't go through block models — water keeps its existing sprite-UV path.</p>
 *
 * <p><b>Emissive rule:</b> a sprite is emissive iff every state that uses it emits light
 * (min-light &gt; 0 across all users), or a quad's own model {@code lightEmission} is set. This kills
 * the shared-sprite false positive (e.g. {@code campfire_log} appears on the unlit campfire too, so
 * it never tags) while catching lit-only sprites ({@code campfire_fire}, {@code redstone_lamp_on}).</p>
 *
 * <p>Rects are painted exact (no 1-texel expansion): the consumer samples at the <i>fragment</i>'s
 * interpolated UV, which stays interior to the sprite — unlike the foliage mask's vertex-corner
 * fetches. Sprite-collision ceiling: two blocks sharing one sprite share a class; resolve by giving
 * one block its own texture copy, or escalate to a per-vertex channel (Path A) if ever systemic.</p>
 *
 * <p>Fail-soft: any build failure disables the system ({@code du_MatEnabled = 0}); the terrain
 * renderer and every other pass are untouched.</p>
 */
public final class DUMaterialAtlas {
    // Unit 20 in the DU raw-GL block (12-14 shadow, 15 foliage, 16-19 water, 21 sun map): outside
    // GlStateManager's tracked 0-11 range, bound raw. The old unit 9 collided with DUWater's
    // refraction color copy — toggling the atlas visibly changed water transparency because
    // whichever bound last owned the unit for BOTH samplers.
    private static final int ATLAS_UNIT = 20;

    // Material class IDs (stored as byte/255 in the R8 texture; shader compares round(r*255)).
    public static final int MAT_DEFAULT = 0;
    public static final int MAT_WATER = 1;      // reserved — water keeps its sprite-UV path for now
    public static final int MAT_ICE = 2;
    public static final int MAT_GLASS = 3;
    public static final int MAT_METAL = 4;
    public static final int MAT_FOLIAGE = 5;
    public static final int MAT_EMISSIVE = 6;
    public static final int MAT_SNOW = 7;

    /** Shared-sprite conflict resolution: higher paints over lower. */
    private static final int[] PRIORITY = {0, 1, 6, 5, 3, 2, 7, 4};   // indexed by MAT_*

    public static boolean enabled = true;

    // Ice absorption knobs (consumed by the injected translucent ice branch; ImGui-tunable).
    public static float iceFogDensity = 0.35F;
    public static float iceAlphaMin = 0.45F;
    public static float iceAlphaMax = 0.95F;
    public static float[] iceDeepColor = {0.33F, 0.45F, 0.62F};
    /** Scales the Fresnel ice stores into the SSR G-buffer (0 = no ice reflections). */
    public static float iceReflectivity = 1.0F;

    /** Metal blocks with no common tag (copper family is huge — id heuristic below covers it). */
    private static final Set<Block> EXTRA_METAL = Set.of(
            Blocks.ANVIL, Blocks.CHIPPED_ANVIL, Blocks.DAMAGED_ANVIL,
            Blocks.IRON_BARS, Blocks.IRON_DOOR, Blocks.IRON_TRAPDOOR, Blocks.IRON_CHAIN,
            Blocks.CAULDRON, Blocks.WATER_CAULDRON, Blocks.LAVA_CAULDRON, Blocks.POWDER_SNOW_CAULDRON,
            Blocks.HEAVY_WEIGHTED_PRESSURE_PLATE, Blocks.LIGHT_WEIGHTED_PRESSURE_PLATE);

    private static int atlasGlId = 0;
    private static float[] fingerprint = null;   // stone UV rect at last build
    private static boolean warnedBuild = false;

    private DUMaterialAtlas() {}

    /** Force a rebuild (debug button / resource-reload weirdness). */
    public static void invalidate() {
        fingerprint = null;
    }

    /** Class for a block state, ignoring the emissive rule (that's per-sprite, applied in build). */
    private static int classify(BlockState state) {
        if (state.is(BlockTags.ICE)) {
            return MAT_ICE;
        }
        if (state.is(Tags.Blocks.GLASS_BLOCKS) || state.is(Tags.Blocks.GLASS_PANES)) {
            return MAT_GLASS;
        }
        if (state.is(BlockTags.SNOW)) {
            return MAT_SNOW;
        }
        if (state.is(Tags.Blocks.STORAGE_BLOCKS_IRON) || state.is(Tags.Blocks.STORAGE_BLOCKS_GOLD)
                || state.is(Tags.Blocks.STORAGE_BLOCKS_COPPER) || state.is(Tags.Blocks.STORAGE_BLOCKS_NETHERITE)
                || state.is(Tags.Blocks.STORAGE_BLOCKS_RAW_IRON) || state.is(Tags.Blocks.STORAGE_BLOCKS_RAW_GOLD)
                || state.is(Tags.Blocks.STORAGE_BLOCKS_RAW_COPPER)
                || EXTRA_METAL.contains(state.getBlock())
                // ponytail: id heuristic for the ~50-block copper family (no tag covers it); revisit
                // if a modded "copper-plant" ever misclassifies.
                || BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().contains("copper")) {
            return MAT_METAL;
        }
        if (state.is(BlockTags.LEAVES) || state.is(BlockTags.SWORD_EFFICIENT)) {
            return MAT_FOLIAGE;
        }
        return MAT_DEFAULT;
    }

    /** Build (or rebuild) if the atlas changed. Returns the GL id, 0 if unavailable. */
    private static int ensureAtlas() {
        AbstractTexture tex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
        if (!(tex instanceof TextureAtlas atlas)) {
            return 0;
        }
        TextureAtlasSprite probe = atlas.getSprite(Identifier.withDefaultNamespace("block/stone"));
        float[] fp = {probe.getU0(), probe.getV0(), probe.getU1(), probe.getV1()};
        if (atlasGlId != 0 && fingerprint != null
                && fp[0] == fingerprint[0] && fp[1] == fingerprint[1]
                && fp[2] == fingerprint[2] && fp[3] == fingerprint[3]) {
            return atlasGlId;
        }
        BlockStateModelSet models;
        try {
            models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        } catch (Throwable t) {
            models = null;
        }
        if (models == null) {
            return 0;   // models not loaded yet — retry next frame, don't disable
        }
        try {
            build(atlas, probe, models);
            fingerprint = fp;
        } catch (Throwable t) {
            if (!warnedBuild) {
                warnedBuild = true;
                ElysiumAPI.LOGGER.warn("[Elysium's API] Material atlas build failed; material system disabled.", t);
            }
            enabled = false;
            return 0;
        }
        return atlasGlId;
    }

    private static void build(TextureAtlas atlas, TextureAtlasSprite probe, BlockStateModelSet models) {
        TextureAtlasSprite missing = atlas.missingSprite();

        // Per-sprite merge across every state of every block:
        //   cls      = best non-emissive class (PRIORITY-resolved)
        //   minLight = min light emission across all states using the sprite (emissive rule)
        Map<TextureAtlasSprite, int[]> merged = new HashMap<>();   // sprite -> {cls, minLight, quadEmissive}
        RandomSource rand = RandomSource.create(42L);
        List<BlockStateModelPart> parts = new ArrayList<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                BlockStateModel model;
                try {
                    model = models.get(state);
                } catch (Throwable t) {
                    continue;   // no model for this state — air/fluids/etc.
                }
                if (model == models.missingModel()) {
                    continue;
                }
                int cls = classify(state);
                int light = state.getLightEmission();
                parts.clear();
                model.collectParts(rand, parts);
                for (BlockStateModelPart part : parts) {
                    for (Direction dir : Direction.values()) {
                        mergeQuads(merged, part.getQuads(dir), missing, cls, light);
                    }
                    mergeQuads(merged, part.getQuads(null), missing, cls, light);
                }
            }
        }

        // Atlas dims derived from the probe sprite (getWidth/getHeight are package-private).
        int aw = Math.round(probe.contents().width() / Math.max(1.0e-6F, probe.getU1() - probe.getU0()));
        int ah = Math.round(probe.contents().height() / Math.max(1.0e-6F, probe.getV1() - probe.getV0()));
        if (aw <= 0 || ah <= 0 || (long) aw * ah > 64L * 1024 * 1024) {
            throw new IllegalStateException("implausible atlas dims " + aw + "x" + ah);
        }

        ByteBuffer buf = MemoryUtil.memCalloc(aw * ah);
        try {
            for (Map.Entry<TextureAtlasSprite, int[]> e : merged.entrySet()) {
                TextureAtlasSprite sprite = e.getKey();
                int[] v = e.getValue();
                int cls = (v[1] > 0 || v[2] != 0) ? MAT_EMISSIVE : v[0];
                if (cls == MAT_DEFAULT) {
                    continue;
                }
                // Exact rect, no expansion — fragment-interpolated UVs stay interior (see class doc).
                int x0 = Math.clamp((int) Math.floor(sprite.getU0() * aw), 0, aw - 1);
                int x1 = Math.clamp((int) Math.ceil(sprite.getU1() * aw) - 1, 0, aw - 1);
                int y0 = Math.clamp((int) Math.floor(sprite.getV0() * ah), 0, ah - 1);
                int y1 = Math.clamp((int) Math.ceil(sprite.getV1() * ah) - 1, 0, ah - 1);
                for (int y = y0; y <= y1; y++) {
                    for (int x = x0; x <= x1; x++) {
                        int idx = y * aw + x;
                        int prev = buf.get(idx) & 0xFF;
                        if (PRIORITY[cls] > PRIORITY[prev]) {
                            buf.put(idx, (byte) cls);
                        }
                    }
                }
            }
            if (atlasGlId == 0) {
                atlasGlId = GL11C.glGenTextures();
            }
            // Build on our own unit; reset unpack state (animated-sprite uploads leave row-length set —
            // the same mid-session-rebuild stride bug DUFoliage hit). RAW GL: GlStateManager only
            // tracks units 0-11 — unit 20 through it throws AIOOBE.
            org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0 + ATLAS_UNIT);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, atlasGlId);
            GL11C.glPixelStorei(GL11C.GL_UNPACK_ROW_LENGTH, 0);
            GL11C.glPixelStorei(GL11C.GL_UNPACK_SKIP_ROWS, 0);
            GL11C.glPixelStorei(GL11C.GL_UNPACK_SKIP_PIXELS, 0);
            GL11C.glPixelStorei(GL11C.GL_UNPACK_ALIGNMENT, 1);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_R8, aw, ah, 0,
                    GL11C.GL_RED, GL11C.GL_UNSIGNED_BYTE, buf);
            org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0);
            ElysiumAPI.LOGGER.info("[Elysium's API] Material atlas built: {}x{}, {} classified sprites.",
                    aw, ah, merged.size());
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    private static void mergeQuads(Map<TextureAtlasSprite, int[]> merged, List<BakedQuad> quads,
                                   TextureAtlasSprite missing, int cls, int light) {
        for (BakedQuad quad : quads) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            if (sprite == missing) {
                continue;
            }
            int[] v = merged.computeIfAbsent(sprite, s -> new int[]{MAT_DEFAULT, Integer.MAX_VALUE, 0});
            if (PRIORITY[cls] > PRIORITY[v[0]]) {
                v[0] = cls;
            }
            v[1] = Math.min(v[1], light);
            if (quad.materialInfo().lightEmission() > 0) {
                v[2] = 1;
            }
        }
    }

    /**
     * Bind the material atlas + knobs onto Sodium's currently-bound terrain program (every pass's
     * {@code begin} TAIL — the shared program serves opaque, cutout and translucent). Missing
     * uniforms (inject absent) are silent no-ops via the location check.
     */
    public static void bindUniforms() {
        int prog = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        if (prog == 0) {
            return;
        }
        int id = enabled ? ensureAtlas() : 0;
        boolean on = enabled && id != 0;
        u1f(prog, "du_MatEnabled", on ? 1.0F : 0.0F);
        if (!on) {
            return;
        }
        // RAW GL on the untracked unit; sampler-object slot cleared so a leftover GpuSampler never
        // overrides the atlas's NEAREST params.
        org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0 + ATLAS_UNIT);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id);
        org.lwjgl.opengl.GL13C.glActiveTexture(GL13_TEXTURE0);
        org.lwjgl.opengl.GL33C.glBindSampler(ATLAS_UNIT, 0);
        u1i(prog, "du_MaterialAtlas", ATLAS_UNIT);
        u1f(prog, "du_IceFogDensity", iceFogDensity);
        u1f(prog, "du_IceAlphaMin", iceAlphaMin);
        u1f(prog, "du_IceAlphaMax", iceAlphaMax);
        u1f(prog, "du_IceReflectivity", iceReflectivity);
        int loc = GL20C.glGetUniformLocation(prog, "du_IceDeepColor");
        if (loc >= 0) {
            GL20C.glUniform3f(loc, iceDeepColor[0], iceDeepColor[1], iceDeepColor[2]);
        }
    }

    private static final int GL13_TEXTURE0 = 0x84C0; // GL13C.GL_TEXTURE0

    public static void close() {
        if (atlasGlId != 0) {
            GL11C.glDeleteTextures(atlasGlId);
            atlasGlId = 0;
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
}
