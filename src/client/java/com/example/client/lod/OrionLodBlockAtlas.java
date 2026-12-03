package com.example.client.lod;

import com.example.client.mixin.SpriteContentsAccessor;
import com.example.vulkan.NativeVulkan;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 为内置 3D 体素光追 LOD 构建 1024×1024（64×64 个 16×16 砖块、5 级 Mipmap）的纹理图集。
 * 直接从当前激活资源包的方块图集（TextureAtlasPBRMixin）采样 frame 0 并生成逐砖块独立 Mip 链，
 * 通过既有 NativeVulkan.uploadVoxyLodAtlas 上传至 Vulkan 绑定 45，实现远景真纹理与平滑 Mip 退化。
 */
public final class OrionLodBlockAtlas {

    public static final int ATLAS_SIZE = 1024;
    public static final int TILE_PIXELS = 16;
    public static final int GRID_TILES = 64;
    public static final int MAX_TILES = GRID_TILES * GRID_TILES;
    public static final int MIP_LEVELS = 5;
    public static final int NO_TILE = -1;

    public static final int MAT_OPAQUE = 0;
    public static final int MAT_LEAVES = 1;
    public static final int MAT_LAVA = 6;
    public static final int MAT_WATER = 12;
    public static final int MAT_AIR = 14;
    public static final int MAT_EMISSIVE = 15;

    public static final int TINT_NONE = 0;
    public static final int TINT_GRASS = 1;
    public static final int TINT_FOLIAGE = 2;
    public static final int TINT_WATER = 3;
    public static final int TINT_SPRUCE = 4;
    public static final int TINT_BIRCH = 5;
    public static final int TINT_CHERRY = 6;

    public record BlockVisual(
            int topTile,
            int bottomTile,
            int sideTile,
            int materialByte,
            int tintMode,
            boolean topTintOnly,
            int alphaByte,
            boolean transparentPass,
            boolean occluder,
            int fallbackRgb
    ) {
        public static final BlockVisual AIR = new BlockVisual(
                NO_TILE, NO_TILE, NO_TILE, MAT_AIR, TINT_NONE, false, 0, false, false, 0
        );

        public int tileForFace(int faceDir) {
            // 0:+Y, 1:-Y, 2:+X, 3:-X, 4:+Z, 5:-Z
            if (faceDir == 0) return topTile;
            if (faceDir == 1) return bottomTile;
            return sideTile;
        }
    }

    private static volatile byte[] atlasBytes = null;
    private static volatile Map<String, Integer> spriteTiles = Map.of();
    private static volatile int atlasGeneration = 0;
    private static int uploadedGeneration = -1;
    private static int uploadCheckTicks = 0;

    private static final ConcurrentHashMap<String, BlockVisual> VISUAL_CACHE = new ConcurrentHashMap<>(512);

    private OrionLodBlockAtlas() {
    }

    public static void onBlockAtlasStitched(Map<?, TextureAtlasSprite> regions) {
        if (regions == null || regions.isEmpty()) {
            return;
        }

        final int[] mipOffsets = new int[MIP_LEVELS];
        int totalBytes = 0;
        for (int mip = 0; mip < MIP_LEVELS; mip++) {
            mipOffsets[mip] = totalBytes;
            int extent = ATLAS_SIZE >> mip;
            totalBytes += extent * extent * 4;
        }

        final byte[] buf = new byte[totalBytes];
        final Map<String, Integer> tileMap = new HashMap<>(regions.size() * 2);
        int nextTile = 0;

        for (Map.Entry<?, TextureAtlasSprite> entry : regions.entrySet()) {
            if (nextTile >= MAX_TILES) {
                break;
            }
            final String fullKey = entry.getKey().toString();
            final TextureAtlasSprite sprite = entry.getValue();
            if (sprite == null || sprite.contents() == null) {
                continue;
            }
            final NativeImage img = ((SpriteContentsAccessor) (Object) sprite.contents()).getOriginalImage();
            if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0 || img.getPointer() == 0L) {
                continue;
            }

            final int tileId = nextTile++;
            final int tx = (tileId % GRID_TILES) * TILE_PIXELS;
            final int ty = (tileId / GRID_TILES) * TILE_PIXELS;

            writeTileMip0(img, buf, mipOffsets[0], tx, ty);
            generateTileMipChain(buf, mipOffsets, tileId);

            tileMap.put(fullKey, tileId);
            final int colon = fullKey.indexOf(':');
            final String path = colon >= 0 ? fullKey.substring(colon + 1) : fullKey;
            tileMap.putIfAbsent(path, tileId);
            if (path.startsWith("block/")) {
                tileMap.putIfAbsent(path.substring("block/".length()), tileId);
            }
        }

        atlasBytes = buf;
        spriteTiles = Map.copyOf(tileMap);
        VISUAL_CACHE.clear();
        atlasGeneration++;
    }

    public static boolean isReady() {
        return atlasBytes != null && !spriteTiles.isEmpty();
    }

    public static boolean ensureUploadedToNative() {
        final byte[] bytes = atlasBytes;
        final int gen = atlasGeneration;
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        uploadCheckTicks++;
        if (uploadedGeneration == gen && (uploadCheckTicks % 600) != 0) {
            return true;
        }
        if (NativeVulkan.uploadVoxyLodAtlas(bytes, ATLAS_SIZE, MIP_LEVELS)) {
            uploadedGeneration = gen;
            return true;
        }
        return false;
    }

    public static void invalidateUploadedFlag() {
        uploadedGeneration = -1;
    }

    public static BlockVisual resolve(String blockName) {
        return resolve(blockName, false);
    }

    public static BlockVisual resolve(String blockName, boolean unlitOverride) {
        if (blockName == null || blockName.isEmpty()) {
            return BlockVisual.AIR;
        }
        final String cacheKey = unlitOverride ? (blockName + "#unlit") : blockName;
        BlockVisual cached = VISUAL_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        BlockVisual computed = computeVisual(blockName, unlitOverride);
        if (VISUAL_CACHE.size() < 4096) {
            VISUAL_CACHE.putIfAbsent(cacheKey, computed);
        }
        return computed;
    }

    private static BlockVisual computeVisual(String fullName, boolean unlitOverride) {
        final int colon = fullName.indexOf(':');
        final String shortName = colon >= 0 ? fullName.substring(colon + 1) : fullName;

        if ("air".equals(shortName) || "cave_air".equals(shortName) || "void_air".equals(shortName)
                || "barrier".equals(shortName) || "light".equals(shortName) || "structure_void".equals(shortName)) {
            return BlockVisual.AIR;
        }
        // 非完整矮植物/火把/草丛在远景体素中跳过，避免放大成实心大块
        if ("short_grass".equals(shortName) || "tall_grass".equals(shortName) || "fern".equals(shortName)
                || "large_fern".equals(shortName) || "dead_bush".equals(shortName)
                || "dandelion".equals(shortName) || "poppy".equals(shortName)
                || "torch".equals(shortName) || "wall_torch".equals(shortName)
                || "soul_torch".equals(shortName) || "soul_wall_torch".equals(shortName)
                || "redstone_torch".equals(shortName) || "redstone_wall_torch".equals(shortName)
                || "snow".equals(shortName) || "vine".equals(shortName) || "lily_pad".equals(shortName)
                || shortName.endsWith("_carpet") || shortName.endsWith("_sapling")
                || shortName.endsWith("_tulip") || shortName.endsWith("_button")
                || shortName.endsWith("_pressure_plate") || shortName.contains("rail")) {
            return BlockVisual.AIR;
        }

        if ("water".equals(shortName) || "bubble_column".equals(shortName)) {
            int t = findTile("water_still");
            return new BlockVisual(t, t, t, MAT_WATER, TINT_WATER, false, 185, true, false, 0x3F76E4);
        }
        if ("lava".equals(shortName)) {
            int t = findTile("lava_still");
            return new BlockVisual(t, t, t, MAT_LAVA, TINT_NONE, false, 255, false, true, 0xEA6416);
        }

        if ("grass_block".equals(shortName)) {
            int top = findTile("grass_block_top");
            int bot = findTile("dirt");
            int side = findTile("grass_block_side");
            return new BlockVisual(top, bot, side, MAT_OPAQUE, TINT_GRASS, true, 255, false, true, 0x72B44E);
        }

        if (shortName.endsWith("_leaves")) {
            int t = findTile(shortName);
            int tint = TINT_FOLIAGE;
            if (shortName.contains("spruce")) tint = TINT_SPRUCE;
            else if (shortName.contains("birch")) tint = TINT_BIRCH;
            else if (shortName.contains("cherry")) tint = TINT_CHERRY;
            return new BlockVisual(t, t, t, MAT_LEAVES, tint, false, 255, true, false, 0x58A632);
        }

        if ("ice".equals(shortName) || "frosted_ice".equals(shortName)) {
            int t = findTile("ice");
            return new BlockVisual(t, t, t, MAT_OPAQUE, TINT_NONE, false, 175, true, false, 0x92BFF5);
        }
        if ("glass".equals(shortName) || "tinted_glass".equals(shortName) || shortName.endsWith("_stained_glass")
                || "glass_pane".equals(shortName) || shortName.endsWith("_stained_glass_pane")) {
            String texName = shortName.replace("_pane", "");
            int t = findTile(texName);
            return new BlockVisual(t, t, t, MAT_OPAQUE, TINT_NONE, false, 128, true, false, 0xC8DCE8);
        }

        final boolean emissive = !unlitOverride && ("glowstone".equals(shortName) || "sea_lantern".equals(shortName)
                || "shroomlight".equals(shortName) || "magma_block".equals(shortName)
                || "jack_o_lantern".equals(shortName) || "lantern".equals(shortName) || "soul_lantern".equals(shortName)
                || "beacon".equals(shortName) || "end_rod".equals(shortName)
                || shortName.endsWith("_froglight") || "redstone_lamp".equals(shortName)
                || "copper_bulb".equals(shortName) || "campfire".equals(shortName) || "soul_campfire".equals(shortName)
                || "crying_obsidian".equals(shortName));

        String base = stripShapeSuffix(shortName);
        int top = NO_TILE;
        int bot = NO_TILE;
        int side = NO_TILE;

        if ("snow_block".equals(base) || "powder_snow".equals(base)) {
            top = bot = side = findTile("snow");
        } else if ("podzol".equals(base)) {
            top = findTile("podzol_top");
            bot = findTile("dirt");
            side = findTile("podzol_side");
        } else if ("mycelium".equals(base)) {
            top = findTile("mycelium_top");
            bot = findTile("dirt");
            side = findTile("mycelium_side");
        } else if ("crimson_nylium".equals(base) || "warped_nylium".equals(base)) {
            top = findTile(base);
            bot = findTile("netherrack");
            side = findTile(base + "_side");
        } else if ("sandstone".equals(base) || "red_sandstone".equals(base)) {
            top = findTile(base + "_top");
            bot = findTile(base + "_bottom");
            side = findTile(base);
        } else if ("smooth_sandstone".equals(base) || "smooth_red_sandstone".equals(base)) {
            String src = base.replace("smooth_", "");
            top = bot = side = findTile(src + "_top");
        } else if ("quartz_block".equals(base)) {
            top = findTile("quartz_block_top");
            bot = findTile("quartz_block_bottom");
            side = findTile("quartz_block_side");
        } else if ("smooth_quartz".equals(base)) {
            top = bot = side = findTile("quartz_block_bottom");
        } else if ("smooth_stone".equals(base)) {
            top = bot = side = findTile("smooth_stone");
        } else if (base.endsWith("_log") || base.endsWith("_stem")) {
            top = bot = findTile(base + "_top");
            side = findTile(base);
        } else if (base.endsWith("_wood")) {
            String log = base.substring(0, base.length() - 5) + "_log";
            top = bot = side = findTile(log);
        } else if (base.endsWith("_hyphae")) {
            String stem = base.substring(0, base.length() - 7) + "_stem";
            top = bot = side = findTile(stem);
        } else if ("magma_block".equals(base)) {
            top = bot = side = findTile("magma");
        } else if ("dried_kelp_block".equals(base)) {
            top = findTile("dried_kelp_top");
            bot = findTile("dried_kelp_bottom");
            side = findTile("dried_kelp_side");
        } else {
            int exact = findTile(base);
            int topCand = findTile(base + "_top");
            int botCand = findTile(base + "_bottom");
            int sideCand = findTile(base + "_side");
            if (sideCand == NO_TILE) sideCand = findTile(base + "_front");
            if (topCand == NO_TILE) topCand = findTile(base + "_end");
            if (botCand == NO_TILE) botCand = topCand;

            top = topCand != NO_TILE ? topCand : exact;
            side = sideCand != NO_TILE ? sideCand : (exact != NO_TILE ? exact : top);
            bot = botCand != NO_TILE ? botCand : (exact != NO_TILE ? exact : top);
        }

        if (top == NO_TILE) top = side != NO_TILE ? side : bot;
        if (side == NO_TILE) side = top != NO_TILE ? top : bot;
        if (bot == NO_TILE) bot = side != NO_TILE ? side : top;

        final int fallbackRgb = OrionMcaChunkDecoder.fallbackRgbForBlock(fullName);
        final int matByte = emissive ? MAT_EMISSIVE : MAT_OPAQUE;
        return new BlockVisual(top, bot, side, matByte, TINT_NONE, false, 255, false, true, fallbackRgb);
    }

    private static String stripShapeSuffix(String name) {
        if (name.endsWith("_stairs")) {
            String b = name.substring(0, name.length() - 7);
            return b.endsWith("_brick") ? b + "s" : b;
        }
        if (name.endsWith("_slab")) {
            String b = name.substring(0, name.length() - 5);
            if ("smooth_stone".equals(b)) return "smooth_stone_slab_side";
            return b.endsWith("_brick") ? b + "s" : b;
        }
        if (name.endsWith("_wall")) {
            String b = name.substring(0, name.length() - 5);
            return b.endsWith("_brick") ? b + "s" : b;
        }
        if (name.endsWith("_fence") && !name.equals("nether_brick_fence")) {
            return name.substring(0, name.length() - 6) + "_planks";
        }
        if ("nether_brick_fence".equals(name)) {
            return "nether_bricks";
        }
        return name;
    }

    private static int findTile(String name) {
        if (name == null || name.isEmpty()) {
            return NO_TILE;
        }
        Integer id = spriteTiles.get(name);
        if (id != null) return id;
        id = spriteTiles.get("block/" + name);
        if (id != null) return id;
        id = spriteTiles.get("minecraft:block/" + name);
        return id != null ? id : NO_TILE;
    }

    private static void writeTileMip0(NativeImage src, byte[] dst, int mip0Offset, int tileX, int tileY) {
        final int srcW = src.getWidth();
        final int srcH = src.getHeight();
        // 动画纹理竖向多帧，只采样第 0 帧
        final int frameH = (srcH > srcW && (srcH % srcW) == 0) ? srcW : srcH;
        final long ptr = src.getPointer();
        final int stride = srcW;

        long opaqueSumR = 0L;
        long opaqueSumG = 0L;
        long opaqueSumB = 0L;
        int opaqueCount = 0;

        final int[] tileRgba = new int[TILE_PIXELS * TILE_PIXELS * 4];
        for (int py = 0; py < TILE_PIXELS; py++) {
            final int y0 = py * frameH / TILE_PIXELS;
            final int y1 = Math.max(y0 + 1, (py + 1) * frameH / TILE_PIXELS);
            for (int px = 0; px < TILE_PIXELS; px++) {
                final int x0 = px * srcW / TILE_PIXELS;
                final int x1 = Math.max(x0 + 1, (px + 1) * srcW / TILE_PIXELS);
                long sr = 0L, sg = 0L, sb = 0L, sa = 0L;
                int cnt = 0;
                for (int sy = y0; sy < y1; sy++) {
                    for (int sx = x0; sx < x1; sx++) {
                        final long p = ptr + ((long) sy * stride + sx) * 4L;
                        final int r = MemoryUtil.memGetByte(p) & 0xFF;
                        final int g = MemoryUtil.memGetByte(p + 1L) & 0xFF;
                        final int b = MemoryUtil.memGetByte(p + 2L) & 0xFF;
                        final int a = MemoryUtil.memGetByte(p + 3L) & 0xFF;
                        sr += r;
                        sg += g;
                        sb += b;
                        sa += a;
                        cnt++;
                    }
                }
                final int r = cnt > 0 ? (int) ((sr + cnt / 2L) / cnt) : 0;
                final int g = cnt > 0 ? (int) ((sg + cnt / 2L) / cnt) : 0;
                final int b = cnt > 0 ? (int) ((sb + cnt / 2L) / cnt) : 0;
                final int a = cnt > 0 ? (int) ((sa + cnt / 2L) / cnt) : 0;
                final int idx = (py * TILE_PIXELS + px) * 4;
                tileRgba[idx] = r;
                tileRgba[idx + 1] = g;
                tileRgba[idx + 2] = b;
                tileRgba[idx + 3] = a;
                if (a >= 16) {
                    opaqueSumR += r;
                    opaqueSumG += g;
                    opaqueSumB += b;
                    opaqueCount++;
                }
            }
        }

        final int meanR = opaqueCount > 0 ? (int) (opaqueSumR / opaqueCount) : 128;
        final int meanG = opaqueCount > 0 ? (int) (opaqueSumG / opaqueCount) : 128;
        final int meanB = opaqueCount > 0 ? (int) (opaqueSumB / opaqueCount) : 128;

        for (int py = 0; py < TILE_PIXELS; py++) {
            final int dstRow = mip0Offset + ((tileY + py) * ATLAS_SIZE + tileX) * 4;
            for (int px = 0; px < TILE_PIXELS; px++) {
                final int idx = (py * TILE_PIXELS + px) * 4;
                final int a = tileRgba[idx + 3];
                final int outOff = dstRow + px * 4;
                dst[outOff] = (byte) (a < 16 ? meanR : tileRgba[idx]);
                dst[outOff + 1] = (byte) (a < 16 ? meanG : tileRgba[idx + 1]);
                dst[outOff + 2] = (byte) (a < 16 ? meanB : tileRgba[idx + 2]);
                dst[outOff + 3] = (byte) (a < 16 ? 255 : a);
            }
        }
    }

    private static void generateTileMipChain(byte[] buf, int[] mipOffsets, int tileId) {
        final int tileCol = tileId % GRID_TILES;
        final int tileRow = tileId / GRID_TILES;
        for (int mip = 1; mip < MIP_LEVELS; mip++) {
            final int prevSize = ATLAS_SIZE >> (mip - 1);
            final int curSize = ATLAS_SIZE >> mip;
            final int prevTileDim = TILE_PIXELS >> (mip - 1);
            final int curTileDim = TILE_PIXELS >> mip;
            final int prevOriginX = tileCol * prevTileDim;
            final int prevOriginY = tileRow * prevTileDim;
            final int curOriginX = tileCol * curTileDim;
            final int curOriginY = tileRow * curTileDim;
            final int prevOff = mipOffsets[mip - 1];
            final int curOff = mipOffsets[mip];

            for (int py = 0; py < curTileDim; py++) {
                for (int px = 0; px < curTileDim; px++) {
                    final int sx = prevOriginX + px * 2;
                    final int sy = prevOriginY + py * 2;
                    final int p00 = prevOff + (sy * prevSize + sx) * 4;
                    final int p10 = p00 + 4;
                    final int p01 = p00 + prevSize * 4;
                    final int p11 = p01 + 4;
                    final int dst = curOff + ((curOriginY + py) * curSize + (curOriginX + px)) * 4;
                    for (int c = 0; c < 4; c++) {
                        final int sum = (buf[p00 + c] & 0xFF) + (buf[p10 + c] & 0xFF)
                                + (buf[p01 + c] & 0xFF) + (buf[p11 + c] & 0xFF);
                        buf[dst + c] = (byte) ((sum + 2) >> 2);
                    }
                }
            }
        }
    }
}
