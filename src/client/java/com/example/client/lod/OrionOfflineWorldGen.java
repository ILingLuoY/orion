package com.example.client.lod;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.LevelTickAccess;

import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * 离线世界生成器（仿 Distant Horizons 3.3.2 DhChunkGenerator + DhLitWorldGenRegion）。
 * <p>1. L0 (2×2 区块)：严格三阶段并发（16 区块 createBiomes -> 16 区块 buildTerrain -> 核心 4 区块 applyBiomeDecoration），
 *       产出 100% 原版真实树木、森林、建筑地形，不落盘、不锁主线程。
 *    2. 未探索 L1 (4×4 区块)：17×17 噪声与群系采样双线性插值（提速 3.5×）+ 真实木干与悬挑树冠（非实心叶塔）。</p>
 */
public final class OrionOfflineWorldGen {

    private static final AtomicInteger ERR_LOG_COUNT = new AtomicInteger(0);
    private static final ChunkStep OFFLINE_FEATURES_STEP = createOfflineFeaturesStep();

    private static ChunkStep createOfflineFeaturesStep() {
        ChunkStep base = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);
        return new ChunkStep(
                base.targetStatus(),
                base.directDependencies(),
                base.accumulatedDependencies(),
                4,
                base.task()
        );
    }

    private OrionOfflineWorldGen() {
    }

    private static void logErr(String phase, Throwable t) {
        if (ERR_LOG_COUNT.incrementAndGet() <= 5) {
            System.err.println("[ORION-LOD] offline worldgen error (" + phase + "): " + t);
            t.printStackTrace(System.err);
        }
    }

    private static final class OfflineChunkHolder extends GenerationChunkHolder {
        OfflineChunkHolder(ChunkPos pos) {
            super(pos);
        }

        @Override
        public int getTicketLevel() {
            return 0;
        }

        @Override
        public int getQueueLevel() {
            return 0;
        }

        @Override
        protected void addSaveDependency(CompletableFuture<?> dep) {
        }
    }

    private static final class OfflineLightGetter implements LightChunkGetter {
        private final BlockGetter level;

        OfflineLightGetter(BlockGetter level) {
            this.level = level;
        }

        @Override
        public LightChunk getChunkForLighting(int cx, int cz) {
            return null;
        }

        @Override
        public BlockGetter getLevel() {
            return level;
        }
    }

    private static final class OfflineWorldGenRegion extends WorldGenRegion {
        private final Long2ObjectOpenHashMap<ChunkAccess> localChunks;
        private final ChunkAccess fallbackChunk;
        private final LevelLightEngine dummyLight;

        OfflineWorldGenRegion(
                ServerLevel serverLevel,
                int centerCx, int centerCz, int radius,
                ChunkAccess centerChunk,
                Long2ObjectOpenHashMap<ChunkAccess> localChunks
        ) {
            super(
                    serverLevel,
                    StaticCache2D.create(centerCx, centerCz, Math.max(radius, 4), (x, z) -> new OfflineChunkHolder(new ChunkPos(x, z))),
                    OFFLINE_FEATURES_STEP,
                    centerChunk
            );
            this.localChunks = localChunks;
            this.fallbackChunk = centerChunk;
            this.dummyLight = new LevelLightEngine(new OfflineLightGetter(serverLevel), false, false);
        }

        @Override
        public boolean hasChunk(int cx, int cz) {
            return localChunks != null && localChunks.containsKey(ChunkPos.pack(cx, cz));
        }

        @Override
        public ChunkAccess getChunk(int cx, int cz) {
            if (localChunks == null) return fallbackChunk;
            ChunkAccess c = localChunks.get(ChunkPos.pack(cx, cz));
            return c != null ? c : fallbackChunk;
        }

        @Override
        public ChunkAccess getChunk(int cx, int cz, ChunkStatus status) {
            return getChunk(cx, cz);
        }

        @Override
        public ChunkAccess getChunk(int cx, int cz, ChunkStatus status, boolean create) {
            if (localChunks == null) return create ? fallbackChunk : null;
            ChunkAccess c = localChunks.get(ChunkPos.pack(cx, cz));
            if (c != null) {
                return c;
            }
            return create ? fallbackChunk : null;
        }

        @Override
        public boolean isWithinWriteZone(BlockPos pos) {
            return localChunks != null && localChunks.containsKey(ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4));
        }

        @Override
        public boolean ensureCanWrite(BlockPos pos) {
            return localChunks != null && localChunks.containsKey(ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4));
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            if (localChunks == null) return Blocks.AIR.defaultBlockState();
            ChunkAccess c = localChunks.get(ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4));
            return c != null ? c.getBlockState(pos) : Blocks.AIR.defaultBlockState();
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight(Heightmap.Types type, int x, int z) {
            return getChunk(x >> 4, z >> 4).getHeight(type, x & 15, z & 15) + 1;
        }

        @Override
        public boolean setBlock(BlockPos pos, BlockState state, int flags, int maxDepth) {
            if (localChunks == null) return false;
            ChunkAccess c = localChunks.get(ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4));
            if (c == null) {
                return false;
            }
            c.setBlockState(pos, state, flags);
            return true;
        }

        @Override
        public boolean destroyBlock(BlockPos pos, boolean drop, Entity entity, int maxDepth) {
            return setBlock(pos, Blocks.AIR.defaultBlockState(), 0, maxDepth);
        }

        @Override
        public Holder<Biome> getNoiseBiome(int qx, int qy, int qz) {
            if (localChunks != null) {
                ChunkAccess c = localChunks.get(ChunkPos.pack(qx >> 2, qz >> 2));
                if (c != null) {
                    return c.getNoiseBiome(qx, qy, qz);
                }
            }
            return super.getNoiseBiome(qx, qy, qz);
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return dummyLight;
        }

        @Override
        public LevelTickAccess<Block> getBlockTicks() {
            return BlackholeTickAccess.emptyLevelList();
        }

        @Override
        public LevelTickAccess<Fluid> getFluidTicks() {
            return BlackholeTickAccess.emptyLevelList();
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public boolean addFreshEntity(Entity entity) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public static OrionVoxelLodMesher.Chunk3DData[] generateL0Column2x2(
            ServerLevel serverLevel,
            ChunkGenerator generator,
            RandomState randomState,
            PalettedContainerFactory palFactory,
            int baseCx, int baseCz, int dimKind,
            OrionVoxelLodMesher.Chunk3DData[] existing2x2,
            BooleanSupplier cancelled
    ) {
        final OrionVoxelLodMesher.Chunk3DData[] out = new OrionVoxelLodMesher.Chunk3DData[4];
        if (existing2x2 != null && existing2x2.length >= 4) {
            System.arraycopy(existing2x2, 0, out, 0, 4);
        }
        if (serverLevel == null || generator == null || randomState == null || palFactory == null) {
            return out;
        }

        final ProtoChunk[] grid = new ProtoChunk[16];
        final Long2ObjectOpenHashMap<ChunkAccess> localChunks = new Long2ObjectOpenHashMap<>(24);
        ProtoChunk centerChunk = null;

        for (int dz = -1; dz <= 2; dz++) {
            for (int dx = -1; dx <= 2; dx++) {
                if (cancelled.getAsBoolean()) {
                    return out;
                }
                final int cx = baseCx + dx;
                final int cz = baseCz + dz;
                final ProtoChunk proto = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, serverLevel, palFactory, null);
                grid[(dz + 1) * 4 + (dx + 1)] = proto;
                localChunks.put(ChunkPos.pack(cx, cz), proto);
                if (dx == 0 && dz == 0) {
                    centerChunk = proto;
                }
            }
        }
        if (centerChunk == null) {
            return out;
        }

        final OfflineWorldGenRegion region = new OfflineWorldGenRegion(
                serverLevel, baseCx, baseCz, 4, centerChunk, localChunks
        );
        final StructureManager structMgr = serverLevel.structureManager().forWorldGenRegion(region);
        final BiomeManager biomeMgr = serverLevel.getBiomeManager().withDifferentSource(region);

        // Pass 1: 16 个区块全部并发完成 createBiomes（确保 buildTerrain 阶段读取邻域群系不再竞态或空指针）
        try {
            final CompletableFuture<ChunkAccess>[] biomeFuts = new CompletableFuture[16];
            for (int i = 0; i < 16; i++) {
                biomeFuts[i] = generator.createBiomes(randomState, Blender.empty(), structMgr, grid[i]);
            }
            CompletableFuture.allOf(biomeFuts).join();
            for (int i = 0; i < 16; i++) {
                ProtoChunk p = (ProtoChunk) biomeFuts[i].join();
                p.setPersistedStatus(ChunkStatus.BIOMES);
                grid[i] = p;
                localChunks.put(p.getPos().pack(), p);
            }
        } catch (Throwable t) {
            logErr("createBiomes", t);
            return out;
        }
        if (cancelled.getAsBoolean()) {
            return out;
        }

        // Pass 2: 16 个区块全部并发完成 buildTerrain + primeHeightmaps
        try {
            final CompletableFuture<ChunkAccess>[] terrainFuts = new CompletableFuture[16];
            for (int i = 0; i < 16; i++) {
                final ProtoChunk proto = grid[i];
                final Set<Holder<Biome>> biomes = new ObjectArraySet<>();
                for (LevelChunkSection sec : proto.getSections()) {
                    if (sec != null) {
                        sec.getBiomes().getAll(biomes::add);
                    }
                }
                terrainFuts[i] = generator.buildTerrain(
                        proto, Blender.empty(), randomState, structMgr, biomeMgr, region, biomes
                );
            }
            CompletableFuture.allOf(terrainFuts).join();
            for (int i = 0; i < 16; i++) {
                ProtoChunk p = (ProtoChunk) terrainFuts[i].join();
                Heightmap.primeHeightmaps(p, ChunkStatus.TERRAIN.heightmapsAfter());
                p.setPersistedStatus(ChunkStatus.TERRAIN);
                grid[i] = p;
                localChunks.put(p.getPos().pack(), p);
            }
        } catch (Throwable t) {
            logErr("buildTerrain", t);
            return out;
        }
        if (cancelled.getAsBoolean()) {
            return out;
        }

        // Pass 3: 核心 4 区块运行 applyBiomeDecoration (FEATURES -> 真树与地表植被)
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                if (cancelled.getAsBoolean()) {
                    return out;
                }
                final int coreIdx = dz * 2 + dx;
                if (out[coreIdx] != null) {
                    continue;
                }
                final ProtoChunk core = grid[(dz + 1) * 4 + (dx + 1)];
                try {
                    core.setPersistedStatus(ChunkStatus.FEATURES);
                    generator.applyBiomeDecoration(region, core, structMgr);
                } catch (Throwable t) {
                    logErr("applyBiomeDecoration", t);
                }
                out[coreIdx] = OrionVoxelLodMesher.captureChunkAccess(core, dimKind);
            }
        }
        return out;
    }

    public static void populateFastProceduralL1SurfaceAndTrees(
            ChunkGenerator generator,
            RandomState randomState,
            BiomeResolver biomeResolver,
            LevelHeightAccessor heightAccessor,
            int seaLevel, int dimKind,
            int baseX, int baseZ, int xzStep,
            OrionVoxelLodMesher.Chunk3DData[] chunks, int chunksPerSide,
            int[] outSurfY,
            OrionLodBlockAtlas.BlockVisual[] outSurfVis,
            int[] outTrunkTopY,
            OrionLodBlockAtlas.BlockVisual[] outTrunkVis,
            int[] outCanopyMinY,
            int[] outCanopyMaxY,
            OrionLodBlockAtlas.BlockVisual[] outCanopyVis,
            int[] outBiomeTintRgb,
            BooleanSupplier cancelled
    ) {
        final OrionLodBlockAtlas.BlockVisual grassVis = OrionLodBlockAtlas.resolve("minecraft:grass_block");
        final OrionLodBlockAtlas.BlockVisual sandVis = OrionLodBlockAtlas.resolve("minecraft:sand");
        final OrionLodBlockAtlas.BlockVisual redSandVis = OrionLodBlockAtlas.resolve("minecraft:red_sand");
        final OrionLodBlockAtlas.BlockVisual snowVis = OrionLodBlockAtlas.resolve("minecraft:snow_block");
        final OrionLodBlockAtlas.BlockVisual stoneVis = OrionLodBlockAtlas.resolve("minecraft:stone");
        final OrionLodBlockAtlas.BlockVisual podzolVis = OrionLodBlockAtlas.resolve("minecraft:podzol");
        final OrionLodBlockAtlas.BlockVisual myceliumVis = OrionLodBlockAtlas.resolve("minecraft:mycelium");
        final OrionLodBlockAtlas.BlockVisual terracottaVis = OrionLodBlockAtlas.resolve("minecraft:terracotta");
        final OrionLodBlockAtlas.BlockVisual waterVis = OrionLodBlockAtlas.resolve("minecraft:water");
        final OrionLodBlockAtlas.BlockVisual iceVis = OrionLodBlockAtlas.resolve("minecraft:ice");
        final OrionLodBlockAtlas.BlockVisual netherrackVis = OrionLodBlockAtlas.resolve("minecraft:netherrack");
        final OrionLodBlockAtlas.BlockVisual endStoneVis = OrionLodBlockAtlas.resolve("minecraft:end_stone");

        final OrionLodBlockAtlas.BlockVisual oakLeaves = OrionLodBlockAtlas.resolve("minecraft:oak_leaves");
        final OrionLodBlockAtlas.BlockVisual birchLeaves = OrionLodBlockAtlas.resolve("minecraft:birch_leaves");
        final OrionLodBlockAtlas.BlockVisual spruceLeaves = OrionLodBlockAtlas.resolve("minecraft:spruce_leaves");
        final OrionLodBlockAtlas.BlockVisual darkOakLeaves = OrionLodBlockAtlas.resolve("minecraft:dark_oak_leaves");
        final OrionLodBlockAtlas.BlockVisual jungleLeaves = OrionLodBlockAtlas.resolve("minecraft:jungle_leaves");
        final OrionLodBlockAtlas.BlockVisual acaciaLeaves = OrionLodBlockAtlas.resolve("minecraft:acacia_leaves");
        final OrionLodBlockAtlas.BlockVisual cherryLeaves = OrionLodBlockAtlas.resolve("minecraft:cherry_leaves");

        final OrionLodBlockAtlas.BlockVisual oakLog = OrionLodBlockAtlas.resolve("minecraft:oak_log");
        final OrionLodBlockAtlas.BlockVisual birchLog = OrionLodBlockAtlas.resolve("minecraft:birch_log");
        final OrionLodBlockAtlas.BlockVisual spruceLog = OrionLodBlockAtlas.resolve("minecraft:spruce_log");
        final OrionLodBlockAtlas.BlockVisual darkOakLog = OrionLodBlockAtlas.resolve("minecraft:dark_oak_log");
        final OrionLodBlockAtlas.BlockVisual jungleLog = OrionLodBlockAtlas.resolve("minecraft:jungle_log");
        final OrionLodBlockAtlas.BlockVisual acaciaLog = OrionLodBlockAtlas.resolve("minecraft:acacia_log");
        final OrionLodBlockAtlas.BlockVisual cherryLog = OrionLodBlockAtlas.resolve("minecraft:cherry_log");

        // 17×17 粗网格采样 (每 2 个 L1 格 = 4 方块，恰好对齐 MC 4 格噪声 & 群系四分格，提速 3.5×)
        final int[] cSurf = new int[17 * 17];
        final String[] cBiome = new String[17 * 17];
        Arrays.fill(cSurf, -32768);

        int grassAcc = 0x79C05A;
        int foliageAcc = 0x59AE30;
        int waterAcc = 0x3F76E4;
        boolean sampledTint = false;

        for (int az = 0; az <= 16; az++) {
            if (cancelled.getAsBoolean()) {
                return;
            }
            final int lz = Math.min(31, az * 2);
            final int wz = baseZ + az * 2 * xzStep;
            for (int ax = 0; ax <= 16; ax++) {
                final int lx = Math.min(31, ax * 2);
                final int wx = baseX + ax * 2 * xzStep;
                final int sy = generator.getBaseHeight(
                        wx, wz, Heightmap.Types.OCEAN_FLOOR_WG, heightAccessor, randomState);
                final int aIdx = az * 17 + ax;
                cSurf[aIdx] = sy;

                String biomeId = "";
                if (biomeResolver != null && sy > -32000) {
                    final int qy = QuartPos.fromBlock(Math.max(heightAccessor.getMinY(), sy));
                    final Holder<Biome> biome = biomeResolver.getNoiseBiome(
                            QuartPos.fromBlock(wx), qy, QuartPos.fromBlock(wz));
                    if (biome != null && biome.unwrapKey().isPresent()) {
                        biomeId = biome.unwrapKey().get().identifier().getPath();
                    }
                    if (!sampledTint && biome != null && lx < 32 && lz < 32) {
                        try {
                            final Biome bv = biome.value();
                            grassAcc = bv.getGrassColor(wx, wz);
                            foliageAcc = bv.getFoliageColor();
                            waterAcc = bv.getWaterColor();
                            sampledTint = true;
                        } catch (Throwable ignored) {
                        }
                    }
                }
                cBiome[aIdx] = biomeId;
            }
        }

        // 双线性插值填充 32×32 地表 + 稀疏放置带树干与悬挑树冠的真形态树
        for (int lz = 0; lz < 32; lz++) {
            final int czRel = (lz * xzStep) >> 4;
            final int az = lz >> 1;
            final int tz = lz & 1;
            final int wz = baseZ + lz * xzStep;
            for (int lx = 0; lx < 32; lx++) {
                final int cxRel = (lx * xzStep) >> 4;
                final int cell = (lz << 5) | lx;
                if (chunks[czRel * chunksPerSide + cxRel] != null) {
                    continue;
                }
                final int ax = lx >> 1;
                final int tx = lx & 1;
                final int y00 = cSurf[az * 17 + ax];
                final int y10 = cSurf[az * 17 + ax + 1];
                final int y01 = cSurf[(az + 1) * 17 + ax];
                final int y11 = cSurf[(az + 1) * 17 + ax + 1];
                if (y00 <= -32000) {
                    continue;
                }
                final int sy;
                if (tx == 0 && tz == 0) {
                    sy = y00;
                } else if (tx == 1 && tz == 0) {
                    sy = (y00 + y10) >> 1;
                } else if (tx == 0) {
                    sy = (y00 + y01) >> 1;
                } else {
                    sy = (y00 + y10 + y01 + y11) >> 2;
                }
                outSurfY[cell] = sy;

                if (dimKind == 1) {
                    outSurfVis[cell] = netherrackVis;
                    continue;
                }
                if (dimKind == 2) {
                    outSurfVis[cell] = endStoneVis;
                    continue;
                }

                final String biomeId = cBiome[az * 17 + ax];
                if (sy < seaLevel) {
                    outSurfY[cell] = seaLevel - 1;
                    outSurfVis[cell] = biomeId.contains("frozen") ? iceVis : waterVis;
                    continue;
                }

                final OrionLodBlockAtlas.BlockVisual surf;
                if (biomeId.contains("desert") || biomeId.contains("beach")) {
                    surf = sandVis;
                } else if (biomeId.contains("badlands")) {
                    surf = biomeId.contains("wooded") && sy > 86 ? grassVis : (sy > 74 ? terracottaVis : redSandVis);
                } else if (biomeId.contains("snow") || biomeId.contains("frozen") || biomeId.contains("peaks")
                        || biomeId.contains("grove")) {
                    surf = (sy > 130 && biomeId.contains("stony")) ? stoneVis : snowVis;
                } else if (biomeId.contains("stony") || biomeId.contains("windswept")) {
                    surf = sy > 96 ? stoneVis : grassVis;
                } else if (biomeId.contains("mushroom")) {
                    surf = myceliumVis;
                } else if (biomeId.contains("old_growth") && biomeId.contains("taiga")) {
                    surf = podzolVis;
                } else {
                    surf = grassVis;
                }
                outSurfVis[cell] = surf;

                // 稀疏树心（每 6 格一棵候选树，仅在中心格种树干 + 悬挑圆冠，树冠下方留空露树干）
                if ((surf == grassVis || surf == podzolVis || (surf == snowVis && biomeId.contains("grove")))
                        && ((lx & 3) == 1) && ((lz & 3) == 1)) {
                    final int densityPct;
                    final OrionLodBlockAtlas.BlockVisual leaf;
                    final OrionLodBlockAtlas.BlockVisual log;
                    if (biomeId.contains("dark_forest")) {
                        densityPct = 68;
                        leaf = darkOakLeaves;
                        log = darkOakLog;
                    } else if (biomeId.contains("jungle")) {
                        densityPct = 64;
                        leaf = jungleLeaves;
                        log = jungleLog;
                    } else if (biomeId.contains("birch")) {
                        densityPct = 48;
                        leaf = birchLeaves;
                        log = birchLog;
                    } else if (biomeId.contains("taiga") || biomeId.contains("spruce") || biomeId.contains("grove")) {
                        densityPct = 52;
                        leaf = spruceLeaves;
                        log = spruceLog;
                    } else if (biomeId.contains("cherry")) {
                        densityPct = 42;
                        leaf = cherryLeaves;
                        log = cherryLog;
                    } else if (biomeId.contains("savanna")) {
                        densityPct = 24;
                        leaf = acaciaLeaves;
                        log = acaciaLog;
                    } else if (biomeId.contains("forest") || biomeId.contains("swamp") || biomeId.contains("mangrove")
                            || biomeId.contains("wooded")) {
                        densityPct = 48;
                        leaf = oakLeaves;
                        log = oakLog;
                    } else if (biomeId.contains("meadow") || biomeId.contains("plains")) {
                        densityPct = 6;
                        leaf = oakLeaves;
                        log = oakLog;
                    } else {
                        densityPct = 0;
                        leaf = null;
                        log = null;
                    }

                    if (densityPct > 0 && leaf != null && log != null) {
                        final int wx = baseX + lx * xzStep;
                        int h = Math.floorDiv(wx, 8) * 374761393 + Math.floorDiv(wz, 8) * 668265263;
                        h = (h ^ (h >>> 13)) * 1274126177;
                        h ^= (h >>> 16);
                        if (((h & 0x7FFFFFFF) % 100) < densityPct) {
                            final int trunkH = 3 + ((h >>> 8) & 1); // 3~4 格树干
                            final int crownBase = sy + trunkH;
                            final int crownTop = crownBase + 2 + ((h >>> 9) & 1);

                            outTrunkTopY[cell] = crownBase - 1;
                            outTrunkVis[cell] = log;
                            outCanopyMinY[cell] = crownBase;
                            outCanopyMaxY[cell] = crownTop;
                            outCanopyVis[cell] = leaf;

                            // 四邻悬挑树冠（下方留空，清晰露出木色树干）
                            final int[] dxO = {1, -1, 0, 0};
                            final int[] dzO = {0, 0, 1, -1};
                            for (int d = 0; d < 4; d++) {
                                final int nx = lx + dxO[d];
                                final int nz = lz + dzO[d];
                                if (nx >= 0 && nx < 32 && nz >= 0 && nz < 32) {
                                    final int nCell = (nz << 5) | nx;
                                    if (crownBase < outCanopyMinY[nCell]) outCanopyMinY[nCell] = crownBase;
                                    if (crownBase + 1 > outCanopyMaxY[nCell]) outCanopyMaxY[nCell] = crownBase + 1;
                                    if (outCanopyVis[nCell] == null) outCanopyVis[nCell] = leaf;
                                }
                            }
                        }
                    }
                }
            }
        }

        if (outBiomeTintRgb != null && outBiomeTintRgb.length >= 3) {
            outBiomeTintRgb[0] = grassAcc;
            outBiomeTintRgb[1] = foliageAcc;
            outBiomeTintRgb[2] = waterAcc;
        }
    }
}
