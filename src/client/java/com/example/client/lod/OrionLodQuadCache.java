package com.example.client.lod;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * 持久化 8-Byte Quad 列缓存（每 8x8 列一个压缩 .olod 区域文件）。
 * 命中缓存时跳过 .mca 解码与贪心合并，直接提交给 GPU Staging 池。
 */
public final class OrionLodQuadCache {

    private static final int MAGIC = 0x4F4C443B; // 'OLD;' (v11)
    private static final int REGION_SHIFT = 3;   // 8x8 columns per region
    private static final int REGION_MASK = (1 << REGION_SHIFT) - 1;
    private static final int MAX_MEM_REGIONS = 128;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(OrionLodQuadCache::flushAll, "Orion-LOD-CacheFlush"));
    }

    private static final Object LOCK = new Object();
    private static Path cacheRoot = null;
    private static final Map<Long, RegionData> REGIONS = new HashMap<>(32);

    private static final class RegionData {
        final OrionVoxelLodMesher.ColumnQuadMesh[] slots = new OrionVoxelLodMesher.ColumnQuadMesh[64];
        boolean dirty = false;
        long lastTouch = 0L;
    }

    private static long touchSeq = 0L;

    private OrionLodQuadCache() {
    }

    public static void setCacheRoot(Path root) {
        synchronized (LOCK) {
            if ((root == null && cacheRoot == null) || (root != null && root.equals(cacheRoot))) {
                return;
            }
            flushAllLocked();
            REGIONS.clear();
            cacheRoot = root;
        }
    }

    public static OrionVoxelLodMesher.ColumnQuadMesh get(int lod, int colX, int colZ) {
        final Path root;
        synchronized (LOCK) {
            root = cacheRoot;
            if (root == null) {
                return null;
            }
            final int rx = colX >> REGION_SHIFT;
            final int rz = colZ >> REGION_SHIFT;
            final long rKey = packRegionKey(lod, rx, rz);
            RegionData reg = REGIONS.get(rKey);
            if (reg == null) {
                reg = loadRegion(root, lod, rx, rz);
                evictIfNeededLocked();
                REGIONS.put(rKey, reg);
            }
            reg.lastTouch = ++touchSeq;
            final int idx = ((colZ & REGION_MASK) << REGION_SHIFT) | (colX & REGION_MASK);
            return reg.slots[idx];
        }
    }

    public static void put(int lod, int colX, int colZ, OrionVoxelLodMesher.ColumnQuadMesh mesh) {
        if (mesh == null) {
            return;
        }
        synchronized (LOCK) {
            if (cacheRoot == null) {
                return;
            }
            final int rx = colX >> REGION_SHIFT;
            final int rz = colZ >> REGION_SHIFT;
            final long rKey = packRegionKey(lod, rx, rz);
            RegionData reg = REGIONS.get(rKey);
            if (reg == null) {
                reg = loadRegion(cacheRoot, lod, rx, rz);
                evictIfNeededLocked();
                REGIONS.put(rKey, reg);
            }
            final int idx = ((colZ & REGION_MASK) << REGION_SHIFT) | (colX & REGION_MASK);
            reg.slots[idx] = mesh;
            reg.dirty = true;
            reg.lastTouch = ++touchSeq;
        }
    }

    public static void flushOneDirty() {
        synchronized (LOCK) {
            if (cacheRoot == null || REGIONS.isEmpty()) {
                return;
            }
            for (Map.Entry<Long, RegionData> e : REGIONS.entrySet()) {
                if (e.getValue().dirty) {
                    writeRegion(cacheRoot, e.getKey(), e.getValue());
                    e.getValue().dirty = false;
                    return;
                }
            }
        }
    }

    public static void flushAll() {
        synchronized (LOCK) {
            flushAllLocked();
        }
    }

    private static void flushAllLocked() {
        if (cacheRoot == null) {
            return;
        }
        for (Map.Entry<Long, RegionData> e : REGIONS.entrySet()) {
            if (e.getValue().dirty) {
                writeRegion(cacheRoot, e.getKey(), e.getValue());
                e.getValue().dirty = false;
            }
        }
    }

    private static void evictIfNeededLocked() {
        if (REGIONS.size() < MAX_MEM_REGIONS) {
            return;
        }
        long oldestKey = 0L;
        long oldestTick = Long.MAX_VALUE;
        for (Map.Entry<Long, RegionData> e : REGIONS.entrySet()) {
            if (e.getValue().lastTouch < oldestTick) {
                oldestTick = e.getValue().lastTouch;
                oldestKey = e.getKey();
            }
        }
        RegionData old = REGIONS.remove(oldestKey);
        if (old != null && old.dirty && cacheRoot != null) {
            writeRegion(cacheRoot, oldestKey, old);
        }
    }

    private static RegionData loadRegion(Path root, int lod, int rx, int rz) {
        RegionData reg = new RegionData();
        Path file = regionFile(root, lod, rx, rz);
        if (!Files.isRegularFile(file)) {
            return reg;
        }
        try {
            byte[] compressed = Files.readAllBytes(file);
            try (DataInputStream in = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(compressed)))) {
                if (in.readInt() != MAGIC) {
                    return reg;
                }
                for (int i = 0; i < 64; i++) {
                    int sc = in.readUnsignedByte();
                    if (sc == 255) {
                        continue;
                    }
                    int[] tys = new int[sc];
                    int[] opa = new int[sc];
                    int[] wat = new int[sc];
                    for (int s = 0; s < sc; s++) {
                        tys[s] = in.readShort();
                        opa[s] = in.readInt();
                        wat[s] = in.readInt();
                    }
                    int bLen = in.readInt();
                    byte[] qb = new byte[bLen];
                    in.readFully(qb);
                    reg.slots[i] = new OrionVoxelLodMesher.ColumnQuadMesh(tys, opa, wat, qb);
                }
            }
        } catch (Throwable ignored) {
        }
        return reg;
    }

    private static void writeRegion(Path root, long rKey, RegionData reg) {
        int lod = (int) ((rKey >>> 56) & 0xFL);
        int rx = ((int) ((rKey >>> 28) << 4)) >> 4;
        int rz = ((int) (rKey << 4)) >> 4;
        Path file = regionFile(root, lod, rx, rz);
        try {
            Files.createDirectories(file.getParent());
            ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
            try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(baos))) {
                out.writeInt(MAGIC);
                for (int i = 0; i < 64; i++) {
                    OrionVoxelLodMesher.ColumnQuadMesh m = reg.slots[i];
                    if (m == null || m.sliceTys().length >= 255) {
                        out.writeByte(255);
                        continue;
                    }
                    int sc = m.sliceTys().length;
                    out.writeByte(sc);
                    for (int s = 0; s < sc; s++) {
                        out.writeShort(m.sliceTys()[s]);
                        out.writeInt(m.opaqueCounts()[s]);
                        out.writeInt(m.waterCounts()[s]);
                    }
                    out.writeInt(m.quadBytes().length);
                    out.write(m.quadBytes());
                }
            }
            Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
            Files.write(tmp, baos.toByteArray());
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
        }
    }

    private static Path regionFile(Path root, int lod, int rx, int rz) {
        return root.resolve("q_v11").resolve("lod" + lod + "_r." + rx + "." + rz + ".olod");
    }

    private static long packRegionKey(int lod, int rx, int rz) {
        long xBits = ((long) rx & 0xFFFFFFFL) << 28;
        long zBits = ((long) rz & 0xFFFFFFFL);
        return ((long) (lod & 0xF) << 56) | xBits | zBits;
    }
}
