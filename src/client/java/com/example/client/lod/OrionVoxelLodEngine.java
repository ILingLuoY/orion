package com.example.client.lod;

import com.example.client.compat.VoxyCompat;
import com.example.client.compat.dh.DhBridge;
import com.example.client.config.RTXSettingsConfig;
import com.example.vulkan.NativeVulkan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tier 1 内置 3D 光追纹理体素 LOD 引擎。
 * <p>在原版视距外围至 ~450–512 格范围内，直接向 Orion Vulkan TLAS 注入带真实资源包方块纹理、
 * 全 3D 面剔除与 2D 贪心合并的 LOD0（1×1×1）与 LOD1（2×2×2）体素网格，与近场共享
 * 100% 物理太阳阴影、GI 弹射、水波反射、玻璃透射与镂空立体结构；更远景由 Tier 2 硬件光栅接力。</p>
 */
public final class OrionVoxelLodEngine {

    private static final int MAX_LIVE_CAPTURE_PER_FRAME = 1;
    private static final long MAX_LIVE_CAPTURE_NS = 180_000L;
    private static final int MAX_UPLOADS_PER_FRAME = 8;
    private static final int RETIRE_DELAY_TICKS = 4;
    private static final int MAX_PENDING_TASKS = 3072;
    private static final int MAX_LIVE_CHUNKS = 1024;
    private static final int MAX_MCA_CHUNKS = 2048;
    private static final int WORKER_THREADS = 3;

    private static final AtomicLong EPOCH = new AtomicLong(1L);
    private static volatile boolean workersStarted = false;
    private static volatile boolean activePreviously = false;

    private static final ConcurrentHashMap<Long, OrionVoxelLodMesher.Chunk3DData> LIVE_CHUNKS = new ConcurrentHashMap<>(512);
    private static final ConcurrentHashMap<Long, OrionVoxelLodMesher.Chunk3DData> MCA_CHUNKS = new ConcurrentHashMap<>(1024);

    private static final ConcurrentLinkedQueue<Long> CAPTURE_QUEUE = new ConcurrentLinkedQueue<>();
    private static final Set<Long> CAPTURE_SET = ConcurrentHashMap.newKeySet();

    private static final PriorityBlockingQueue<MeshTask> TASK_QUEUE = new PriorityBlockingQueue<>();
    private static final Set<Long> SCHEDULED_KEYS = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<Long, ReadyUpload> READY_UPLOADS = new ConcurrentHashMap<>(256);

    private static final Map<Long, Integer> UPLOADED_KEYS = new HashMap<>(1024); // sourceKey -> meshWidth
    private static final Map<Long, Long> VANILLA_RETIRE_AT_TICK = new HashMap<>(256); // lod0Key -> tick

    private static final AtomicLong VERSION_GEN = new AtomicLong(1L);
    private static long tickCounter = 0L;
    private static long lastPlanTick = 0L;
    private static boolean planIncomplete = false;
    private static int lastPlanCx = Integer.MIN_VALUE;
    private static int lastPlanCz = Integer.MIN_VALUE;
    private static String lastWorldKey = "";

    private static volatile ChunkMap activeChunkMap = null;
    private static volatile int activeDimKind = 0;
    private static volatile boolean activeIsFlat = false;
    private static volatile int activeFlatTopY = -32768;
    private static volatile int activeFlatRgb = 0x72B44E;
    private static volatile int activeFlatMatId = 0;

    private record ReadyUpload(
            long epoch,
            long sourceKey,
            long version,
            OrionVoxelLodMesher.BuiltMesh mesh
    ) {
    }

    private static final class MeshTask implements Comparable<MeshTask> {
        final long epoch;
        final int lod; // 0 or 1
        final int gx;  // chunkX (lod=0) or groupX (lod=1)
        final int gz;  // chunkZ (lod=0) or groupZ (lod=1)
        final double distSq;

        MeshTask(long epoch, int lod, int gx, int gz, double distSq) {
            this.epoch = epoch;
            this.lod = lod;
            this.gx = gx;
            this.gz = gz;
            this.distSq = distSq;
        }

        @Override
        public int compareTo(MeshTask o) {
            int c = Double.compare(this.distSq, o.distSq);
            if (c != 0) return c;
            return Integer.compare(this.lod, o.lod);
        }
    }

    private OrionVoxelLodEngine() {
    }

    public static void onChunkLoaded(int chunkX, int chunkZ) {
        if (!RTXSettingsConfig.isBuiltinLodEnabled() || DhBridge.active() || VoxyCompat.available()) {
            return;
        }
        final long cKey = ChunkPos.pack(chunkX, chunkZ);
        if (CAPTURE_SET.size() < 1536 && CAPTURE_SET.add(cKey)) {
            CAPTURE_QUEUE.offer(cKey);
        }
    }

    public static void reset() {
        EPOCH.incrementAndGet();
        clearState(true);
    }

    public static void onFlatHeightCalibrated() {
        EPOCH.incrementAndGet();
        TASK_QUEUE.clear();
        SCHEDULED_KEYS.clear();
        READY_UPLOADS.clear();
        lastPlanCx = Integer.MIN_VALUE;
        lastPlanCz = Integer.MIN_VALUE;
        planIncomplete = false;
        if (!UPLOADED_KEYS.isEmpty() && NativeVulkan.isLoaded()) {
            NativeVulkan.clearVoxyLodMeshes();
            UPLOADED_KEYS.clear();
        }
        VANILLA_RETIRE_AT_TICK.clear();
    }

    private static void clearState(boolean clearNative) {
        lastPlanCx = Integer.MIN_VALUE;
        lastPlanCz = Integer.MIN_VALUE;
        planIncomplete = false;
        CAPTURE_QUEUE.clear();
        CAPTURE_SET.clear();
        TASK_QUEUE.clear();
        SCHEDULED_KEYS.clear();
        READY_UPLOADS.clear();
        LIVE_CHUNKS.clear();
        MCA_CHUNKS.clear();
        VANILLA_RETIRE_AT_TICK.clear();
        if (clearNative && !UPLOADED_KEYS.isEmpty() && NativeVulkan.isLoaded()) {
            NativeVulkan.clearVoxyLodMeshes();
        }
        UPLOADED_KEYS.clear();
        activePreviously = false;
    }

    public static void tick(
            Minecraft mc,
            ClientLevel level,
            Vec3 cam,
            int vanillaRd,
            int maxDistChunks,
            int dimKind,
            String worldKey,
            ChunkMap chunkMap,
            boolean isFlat,
            int flatTopY,
            int flatTopRgb,
            int flatMatId
    ) {
        if (!NativeVulkan.isLoaded()) {
            return;
        }
        final boolean shouldRun = RTXSettingsConfig.isBuiltinLodEnabled()
                && !DhBridge.active()
                && !VoxyCompat.available();
        if (!shouldRun) {
            if (activePreviously) {
                EPOCH.incrementAndGet();
                clearState(true);
            }
            return;
        }

        if (!worldKey.equals(lastWorldKey)) {
            lastWorldKey = worldKey;
            EPOCH.incrementAndGet();
            clearState(true);
        }

        activePreviously = true;
        tickCounter++;

        activeChunkMap = chunkMap;
        activeDimKind = dimKind;
        activeIsFlat = isFlat;
        activeFlatTopY = flatTopY;
        activeFlatRgb = flatTopRgb;
        activeFlatMatId = flatMatId;

        if (!OrionLodBlockAtlas.ensureUploadedToNative()) {
            return;
        }

        ensureWorkersStarted();

        // 1. 极轻量捕获刚加载的实时区块 3D 快照（<= 180 us）
        captureLiveChunks(level, dimKind, cam, vanillaRd);

        // 2. 排程 LOD0（16x16）与 LOD1（32x32）背景构建任务
        final int lod0Radius = Math.min(maxDistChunks, vanillaRd + 10);
        final int lod1Radius = Math.min(maxDistChunks, Math.max(24, vanillaRd + 18));
        scheduleTasks(level, cam, lod0Radius, lod1Radius);

        // 3. 每帧上传最多 8 个就绪网格（按距相机从近到远），零卡顿写入 Vulkan TLAS
        uploadReadyMeshes(cam);

        // 4. 延迟撤除已进入原版视距的 LOD 块 + 清理超距网格
        reconcileOverlapAndPrune(level, cam, lod1Radius);
    }

    private static void captureLiveChunks(ClientLevel level, int dimKind, Vec3 cam, int vanillaRd) {
        if (LIVE_CHUNKS.size() > MAX_LIVE_CHUNKS) {
            final int camCx = ((int) Math.floor(cam.x)) >> 4;
            final int camCz = ((int) Math.floor(cam.z)) >> 4;
            final int keepR = vanillaRd + 14;
            LIVE_CHUNKS.keySet().removeIf(k ->
                    Math.max(Math.abs(ChunkPos.getX(k) - camCx), Math.abs(ChunkPos.getZ(k) - camCz)) > keepR);
        }

        final ClientChunkCache cache = level.getChunkSource();
        final long startNs = System.nanoTime();
        int done = 0;
        while (done < MAX_LIVE_CAPTURE_PER_FRAME) {
            if (done > 0 && (System.nanoTime() - startNs) >= MAX_LIVE_CAPTURE_NS) {
                break;
            }
            final Long boxed = CAPTURE_QUEUE.poll();
            if (boxed == null) {
                break;
            }
            final long cKey = boxed;
            CAPTURE_SET.remove(cKey);
            final int cx = ChunkPos.getX(cKey);
            final int cz = ChunkPos.getZ(cKey);
            final LevelChunk lc = cache.getChunk(cx, cz, ChunkStatus.FULL, false);
            if (lc == null) {
                continue;
            }
            final OrionVoxelLodMesher.Chunk3DData data = OrionVoxelLodMesher.captureLiveChunk(lc, dimKind);
            if (data != null) {
                LIVE_CHUNKS.put(cKey, data);
                MCA_CHUNKS.remove(cKey);
            }
            done++;
        }
    }

    private static void scheduleTasks(ClientLevel level, Vec3 cam, int lod0Radius, int lod1Radius) {
        final int camCx = ((int) Math.floor(cam.x)) >> 4;
        final int camCz = ((int) Math.floor(cam.z)) >> 4;
        final boolean moved = Math.abs(camCx - lastPlanCx) >= 2 || Math.abs(camCz - lastPlanCz) >= 2;
        final boolean refillNeeded = planIncomplete && TASK_QUEUE.size() < (MAX_PENDING_TASKS / 2);
        final boolean idleRetry = TASK_QUEUE.isEmpty() && READY_UPLOADS.isEmpty() && (tickCounter - lastPlanTick) >= 10L;
        if (!moved && !refillNeeded && !idleRetry) {
            return;
        }
        lastPlanCx = camCx;
        lastPlanCz = camCz;
        lastPlanTick = tickCounter;

        final long epoch = EPOCH.get();
        final ClientChunkCache cache = level.getChunkSource();

        if (SCHEDULED_KEYS.size() > 6144) {
            final int pruneR = lod1Radius + 6;
            SCHEDULED_KEYS.removeIf(k -> {
                final int lod = unpackLod(k);
                final int gx = unpackGx(k);
                final int gz = unpackGz(k);
                final int cx = lod == 0 ? gx : (gx * 2);
                final int cz = lod == 0 ? gz : (gz * 2);
                return Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) > pruneR;
            });
        }

        planIncomplete = false;

        // LOD0: 1x1x1 精确体素区块（紧贴原版视距外围）
        for (int dz = -lod0Radius; dz <= lod0Radius; dz++) {
            for (int dx = -lod0Radius; dx <= lod0Radius; dx++) {
                if (TASK_QUEUE.size() >= MAX_PENDING_TASKS) {
                    planIncomplete = true;
                    return;
                }
                if (dx * dx + dz * dz > lod0Radius * lod0Radius) {
                    continue;
                }
                final int cx = camCx + dx;
                final int cz = camCz + dz;
                if (cache.getChunk(cx, cz, ChunkStatus.FULL, false) != null) {
                    continue;
                }
                final long sk = packSourceKey(0, cx, cz);
                if (!UPLOADED_KEYS.containsKey(sk) && SCHEDULED_KEYS.add(sk)) {
                    TASK_QUEUE.offer(new MeshTask(epoch, 0, cx, cz, (double) (dx * dx + dz * dz)));
                }
            }
        }

        // LOD1: 2x2x2 体素组（32x32 格，接力 LOD0 到 ~450-512 格）
        final int gMinX = Math.floorDiv(camCx - lod1Radius, 2);
        final int gMaxX = Math.floorDiv(camCx + lod1Radius, 2);
        final int gMinZ = Math.floorDiv(camCz - lod1Radius, 2);
        final int gMaxZ = Math.floorDiv(camCz + lod1Radius, 2);
        final int lod0Inner = Math.max(0, lod0Radius - 2);

        for (int gz = gMinZ; gz <= gMaxZ; gz++) {
            for (int gx = gMinX; gx <= gMaxX; gx++) {
                if (TASK_QUEUE.size() >= MAX_PENDING_TASKS) {
                    planIncomplete = true;
                    return;
                }
                final int cx0 = gx * 2;
                final int cz0 = gz * 2;
                final double dcx = (cx0 + 1.0) - camCx;
                final double dcz = (cz0 + 1.0) - camCz;
                final double dSq = dcx * dcx + dcz * dcz;
                if (dSq > (double) lod1Radius * lod1Radius || dSq < (double) lod0Inner * lod0Inner) {
                    continue;
                }
                boolean anyVanilla = cache.getChunk(cx0, cz0, ChunkStatus.FULL, false) != null
                        || cache.getChunk(cx0 + 1, cz0, ChunkStatus.FULL, false) != null
                        || cache.getChunk(cx0, cz0 + 1, ChunkStatus.FULL, false) != null
                        || cache.getChunk(cx0 + 1, cz0 + 1, ChunkStatus.FULL, false) != null;
                if (anyVanilla) {
                    continue;
                }
                final long sk = packSourceKey(1, gx, gz);
                if (!UPLOADED_KEYS.containsKey(sk) && SCHEDULED_KEYS.add(sk)) {
                    TASK_QUEUE.offer(new MeshTask(epoch, 1, gx, gz, dSq));
                }
            }
        }
    }

    private static void uploadReadyMeshes(Vec3 cam) {
        if (READY_UPLOADS.isEmpty()) {
            return;
        }
        final long epoch = EPOCH.get();
        final int camCx = ((int) Math.floor(cam.x)) >> 4;
        final int camCz = ((int) Math.floor(cam.z)) >> 4;
        final java.util.List<ReadyUpload> candidates = new java.util.ArrayList<>(READY_UPLOADS.size());
        for (ReadyUpload item : READY_UPLOADS.values()) {
            if (item.epoch() != epoch) {
                READY_UPLOADS.remove(item.sourceKey(), item);
                continue;
            }
            candidates.add(item);
        }
        candidates.sort((a, b) -> {
            final double da = uploadDistSq(a.sourceKey(), camCx, camCz);
            final double db = uploadDistSq(b.sourceKey(), camCx, camCz);
            return Double.compare(da, db);
        });

        int uploaded = 0;
        for (int i = 0; i < candidates.size() && uploaded < MAX_UPLOADS_PER_FRAME; i++) {
            final ReadyUpload item = candidates.get(i);
            if (!READY_UPLOADS.remove(item.sourceKey(), item)) {
                continue;
            }
            final OrionVoxelLodMesher.BuiltMesh m = item.mesh();
            if (m == null || m.isEmpty()) {
                continue;
            }
            NativeVulkan.uploadVoxyLodMesh(
                    item.sourceKey(),
                    item.version(),
                    m.originX(),
                    m.originY(),
                    m.originZ(),
                    m.width(),
                    m.dataPointWidth(),
                    m.opaqueBytes(),
                    m.transparentBytes()
            );
            UPLOADED_KEYS.put(item.sourceKey(), m.width());
            uploaded++;
        }
    }

    private static double uploadDistSq(long sk, int camCx, int camCz) {
        final int lod = unpackLod(sk);
        final int gx = unpackGx(sk);
        final int gz = unpackGz(sk);
        final double cx = (lod == 0 ? gx : (gx * 2.0 + 1.0)) - camCx;
        final double cz = (lod == 0 ? gz : (gz * 2.0 + 1.0)) - camCz;
        return cx * cx + cz * cz;
    }

    private static void reconcileOverlapAndPrune(ClientLevel level, Vec3 cam, int lod1Radius) {
        if (UPLOADED_KEYS.isEmpty()) {
            return;
        }
        final ClientChunkCache cache = level.getChunkSource();
        final int camCx = ((int) Math.floor(cam.x)) >> 4;
        final int camCz = ((int) Math.floor(cam.z)) >> 4;
        final int maxKeep = lod1Radius + 4;

        final Iterator<Map.Entry<Long, Integer>> it = UPLOADED_KEYS.entrySet().iterator();
        while (it.hasNext()) {
            final Map.Entry<Long, Integer> entry = it.next();
            final long sk = entry.getKey();
            final int lod = unpackLod(sk);
            final int gx = unpackGx(sk);
            final int gz = unpackGz(sk);
            final int cx = lod == 0 ? gx : (gx * 2);
            final int cz = lod == 0 ? gz : (gz * 2);

            if (Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) > maxKeep) {
                NativeVulkan.removeVoxyLodMesh(sk);
                it.remove();
                SCHEDULED_KEYS.remove(sk);
                VANILLA_RETIRE_AT_TICK.remove(sk);
                continue;
            }

            if (lod == 0) {
                final boolean vanillaLoaded = cache.getChunk(cx, cz, ChunkStatus.FULL, false) != null;
                if (vanillaLoaded) {
                    final Long retireAt = VANILLA_RETIRE_AT_TICK.get(sk);
                    if (retireAt == null) {
                        VANILLA_RETIRE_AT_TICK.put(sk, tickCounter + RETIRE_DELAY_TICKS);
                    } else if (tickCounter >= retireAt) {
                        NativeVulkan.removeVoxyLodMesh(sk);
                        it.remove();
                        SCHEDULED_KEYS.remove(sk);
                        VANILLA_RETIRE_AT_TICK.remove(sk);
                    }
                } else {
                    VANILLA_RETIRE_AT_TICK.remove(sk);
                }
            } else {
                // LOD1：若 2x2 子块全被 LOD0 覆盖或已有原版区块加载，则撤除 LOD1
                boolean allChildrenCovered = true;
                boolean anyVanilla = false;
                for (int dz = 0; dz < 2; dz++) {
                    for (int dx = 0; dx < 2; dx++) {
                        final int ccx = cx + dx;
                        final int ccz = cz + dz;
                        if (cache.getChunk(ccx, ccz, ChunkStatus.FULL, false) != null) {
                            anyVanilla = true;
                        } else if (!UPLOADED_KEYS.containsKey(packSourceKey(0, ccx, ccz))) {
                            allChildrenCovered = false;
                        }
                    }
                }
                if (allChildrenCovered || anyVanilla) {
                    final Long retireAt = VANILLA_RETIRE_AT_TICK.get(sk);
                    if (retireAt == null) {
                        VANILLA_RETIRE_AT_TICK.put(sk, tickCounter + (anyVanilla ? RETIRE_DELAY_TICKS : 2));
                    } else if (tickCounter >= retireAt) {
                        NativeVulkan.removeVoxyLodMesh(sk);
                        it.remove();
                        SCHEDULED_KEYS.remove(sk);
                        VANILLA_RETIRE_AT_TICK.remove(sk);
                    }
                } else {
                    VANILLA_RETIRE_AT_TICK.remove(sk);
                }
            }
        }
    }

    private static void ensureWorkersStarted() {
        if (workersStarted) {
            return;
        }
        synchronized (OrionVoxelLodEngine.class) {
            if (workersStarted) {
                return;
            }
            workersStarted = true;
            for (int i = 0; i < WORKER_THREADS; i++) {
                Thread t = new Thread(OrionVoxelLodEngine::workerLoop, "Orion-VoxelLOD-" + i);
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY + 1);
                t.start();
            }
        }
    }

    private static void workerLoop() {
        while (true) {
            try {
                final MeshTask task = TASK_QUEUE.take();
                if (task.epoch != EPOCH.get() || !RTXSettingsConfig.isBuiltinLodEnabled()
                        || DhBridge.active() || VoxyCompat.available()) {
                    continue;
                }
                final ChunkMap cm = activeChunkMap;
                final int dimKind = activeDimKind;

                if (MCA_CHUNKS.size() > MAX_MCA_CHUNKS) {
                    MCA_CHUNKS.clear();
                }

                OrionVoxelLodMesher.BuiltMesh built = null;
                if (task.lod == 0) {
                    final OrionVoxelLodMesher.Chunk3DData c = getOrDecodeChunk(cm, task.gx, task.gz, dimKind);
                    if (c != null) {
                        final OrionVoxelLodMesher.Chunk3DData nx = getCachedChunk(task.gx - 1, task.gz);
                        final OrionVoxelLodMesher.Chunk3DData px = getCachedChunk(task.gx + 1, task.gz);
                        final OrionVoxelLodMesher.Chunk3DData nz = getCachedChunk(task.gx, task.gz - 1);
                        final OrionVoxelLodMesher.Chunk3DData pz = getCachedChunk(task.gx, task.gz + 1);
                        built = OrionVoxelLodMesher.meshLod0Chunk(c, nx, px, nz, pz);
                    } else if (activeIsFlat && activeFlatTopY > -32000) {
                        built = OrionVoxelLodMesher.meshFlatChunk(
                                task.gx, task.gz, activeFlatTopY, activeFlatRgb, activeFlatMatId);
                    }
                } else {
                    final int cx0 = task.gx * 2;
                    final int cz0 = task.gz * 2;
                    final OrionVoxelLodMesher.Chunk3DData c00 = getOrDecodeChunk(cm, cx0, cz0, dimKind);
                    final OrionVoxelLodMesher.Chunk3DData c10 = getOrDecodeChunk(cm, cx0 + 1, cz0, dimKind);
                    final OrionVoxelLodMesher.Chunk3DData c01 = getOrDecodeChunk(cm, cx0, cz0 + 1, dimKind);
                    final OrionVoxelLodMesher.Chunk3DData c11 = getOrDecodeChunk(cm, cx0 + 1, cz0 + 1, dimKind);
                    built = OrionVoxelLodMesher.meshLod1Group(
                            task.gx, task.gz, c00, c10, c01, c11,
                            activeIsFlat, activeFlatTopY, activeFlatRgb, activeFlatMatId);
                }

                if (built != null && !built.isEmpty() && task.epoch == EPOCH.get()) {
                    final long sk = packSourceKey(task.lod, task.gx, task.gz);
                    READY_UPLOADS.put(sk, new ReadyUpload(task.epoch, sk, VERSION_GEN.incrementAndGet(), built));
                } else if (cm == null || (activeIsFlat && activeFlatTopY <= -32000)) {
                    SCHEDULED_KEYS.remove(packSourceKey(task.lod, task.gx, task.gz));
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    private static OrionVoxelLodMesher.Chunk3DData getCachedChunk(int cx, int cz) {
        final long key = ChunkPos.pack(cx, cz);
        OrionVoxelLodMesher.Chunk3DData c = LIVE_CHUNKS.get(key);
        if (c != null) return c;
        return MCA_CHUNKS.get(key);
    }

    private static OrionVoxelLodMesher.Chunk3DData getOrDecodeChunk(ChunkMap cm, int cx, int cz, int dimKind) {
        final long key = ChunkPos.pack(cx, cz);
        OrionVoxelLodMesher.Chunk3DData c = LIVE_CHUNKS.get(key);
        if (c != null) return c;
        c = MCA_CHUNKS.get(key);
        if (c != null) return c;
        if (cm == null) return null;
        c = OrionVoxelLodMesher.readChunkFromMca(cm, cx, cz, dimKind);
        if (c != null) {
            MCA_CHUNKS.put(key, c);
        }
        return c;
    }

    private static long packSourceKey(int lod, int gx, int gz) {
        final long xBits = ((long) gx & 0xFFFFFFFL) << 28;
        final long zBits = ((long) gz & 0xFFFFFFFL);
        return ((long) (lod & 0xF) << 56) | xBits | zBits;
    }

    private static int unpackLod(long key) {
        return (int) ((key >>> 56) & 0xFL);
    }

    private static int unpackGx(long key) {
        return ((int) ((key >>> 28) << 4)) >> 4;
    }

    private static int unpackGz(long key) {
        return ((int) (key << 4)) >> 4;
    }
}
