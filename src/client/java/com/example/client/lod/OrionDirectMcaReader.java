package com.example.client.lod;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * 无状态只读 FileChannel .mca 直读器。
 * <p>1. 彻底绕开 MC 单线程 ChunkMap.IOWorker，不锁主线程、切世界零阻塞；
 *    2. 不缓存 RegionFile 句柄，每次读取都读最新扇区头并校验长度，避免服务端并发写入
 *       .mca 时因旧头缓存报 "stream is truncated" / "Declared size is negative"。</p>
 */
public final class OrionDirectMcaReader implements Closeable {

    private final Path regionDir;
    private final ConcurrentHashMap<Long, Boolean> existingRegionFiles = new ConcurrentHashMap<>(128);
    private volatile boolean closed = false;

    public OrionDirectMcaReader(ServerLevel serverLevel) {
        if (serverLevel == null || serverLevel.getServer() == null) {
            this.regionDir = null;
            return;
        }
        Path worldRoot = serverLevel.getServer().getWorldPath(LevelResource.ROOT);
        Path dimDir = DimensionType.getStorageFolder(serverLevel.dimension(), worldRoot);
        Path dir = dimDir.resolve("region");
        if (!Files.isDirectory(dir) && serverLevel.dimension() == Level.OVERWORLD
                && Files.isDirectory(worldRoot.resolve("region"))) {
            dir = worldRoot.resolve("region");
        }
        this.regionDir = dir;
    }

    public CompoundTag readChunkNbt(int cx, int cz) {
        if (closed || regionDir == null) {
            return null;
        }
        final int rx = cx >> 5;
        final int rz = cz >> 5;
        final long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);

        Boolean exists = existingRegionFiles.get(rKey);
        if (Boolean.FALSE.equals(exists)) {
            return null;
        }
        final Path file = regionDir.resolve("r." + rx + "." + rz + ".mca");
        if (exists == null) {
            boolean present = Files.isRegularFile(file);
            existingRegionFiles.putIfAbsent(rKey, present);
            if (!present) {
                return null;
            }
        }

        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            final long fileSize = ch.size();
            if (fileSize < 8192L) {
                return null;
            }

            final long locOff = (long) ((cx & 31) + ((cz & 31) << 5)) * 4L;
            final ByteBuffer locBuf = ByteBuffer.allocate(4);
            if (readFully(ch, locBuf, locOff) < 4) {
                return null;
            }
            locBuf.flip();
            final int loc = locBuf.getInt();
            final int sectorOffset = (loc >>> 8) & 0xFFFFFF;
            final int sectorCount = loc & 0xFF;
            if (sectorOffset < 2 || sectorCount <= 0) {
                return null;
            }

            final long chunkPos = (long) sectorOffset * 4096L;
            final long maxBytes = (long) sectorCount * 4096L;
            if (chunkPos + 5L > fileSize) {
                return null;
            }

            final ByteBuffer hdrBuf = ByteBuffer.allocate(5);
            if (readFully(ch, hdrBuf, chunkPos) < 5) {
                return null;
            }
            hdrBuf.flip();
            final int len = hdrBuf.getInt();
            final int compType = hdrBuf.get() & 0xFF;

            // (compType & 0x80) != 0 表示外部 .mcc 流，跳过避免误读
            if (len < 2 || len > maxBytes || (compType & 0x80) != 0 || chunkPos + 4L + len > fileSize) {
                return null;
            }

            final byte[] payload = new byte[len - 1];
            final ByteBuffer payBuf = ByteBuffer.wrap(payload);
            if (readFully(ch, payBuf, chunkPos + 5L) < payload.length) {
                return null;
            }

            final InputStream rawIn = new ByteArrayInputStream(payload);
            final InputStream decomp = switch (compType) {
                case 1 -> new GZIPInputStream(rawIn);
                case 2 -> new InflaterInputStream(rawIn);
                case 3 -> rawIn;
                default -> null;
            };
            if (decomp == null) {
                return null;
            }
            try (DataInputStream dis = new DataInputStream(new BufferedInputStream(decomp))) {
                return NbtIo.read(dis, NbtAccounter.unlimitedHeap());
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int readFully(FileChannel ch, ByteBuffer dst, long position) throws Exception {
        int total = 0;
        long pos = position;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, pos);
            if (n <= 0) {
                break;
            }
            total += n;
            pos += n;
        }
        return total;
    }

    public void invalidateMissingRegions() {
        existingRegionFiles.entrySet().removeIf(e -> Boolean.FALSE.equals(e.getValue()));
    }

    @Override
    public void close() {
        closed = true;
        existingRegionFiles.clear();
    }
}
