package com.example.client.mixin;

import com.example.vulkan.NativeVulkan;
import com.example.vulkan.RustBridge;
import com.example.client.access.PBRAtlasStorage;
import com.example.client.access.OmmCutoutClassifier;
import com.example.client.access.SectionUploadDedup;
import com.example.client.access.RtStateCache;
import com.example.client.compat.FarFieldGate;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.core.SectionPos;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.util.BitStorage;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Mixin(SectionCompiler.class)
public class SectionCompilerMixin {


    private static final int SECTION_EDGE = 16;
    private static final int SECTION_VOXEL_COUNT =
            SECTION_EDGE * SECTION_EDGE * SECTION_EDGE;

    // ===== Rust VPT 反照率（orion_farfield，-Dorion.rustVpt=true 启用；见 HANDOFF-2026-11-17 §9）=====
    private static final boolean RUST_VPT = Boolean.getBoolean("orion.rustVpt");
    private static int VPT_DIAG;
    private static final int VPT_PLAN_QUAD_CAP = 32768;
    // VPT 中间缓冲必须 ThreadLocal：section 编译跑在多个 worker 线程上，static 共享
    // 会跨线程互覆（plan 被别的线程覆盖 → 探针读到垃圾坐标 → getBlockState 拖死 worker
    // → 渲染线程 VK 信号量 5s 超时崩溃）。与 SectionScratch 同一模式。
    private static final ThreadLocal<ByteBuffer> VPT_PARAMS_BUF = ThreadLocal.withInitial(
            () -> ByteBuffer.allocateDirect(48).order(ByteOrder.nativeOrder()));
    private static final ThreadLocal<ByteBuffer> VPT_PLAN_BUF = ThreadLocal.withInitial(
            () -> ByteBuffer.allocateDirect(VPT_PLAN_QUAD_CAP * 48).order(ByteOrder.nativeOrder()));
    private static final ThreadLocal<ByteBuffer> VPT_BITS_BUF = ThreadLocal.withInitial(
            () -> ByteBuffer.allocateDirect(VPT_PLAN_QUAD_CAP * 6).order(ByteOrder.nativeOrder()));
    private static final int SECTION_VOXEL_BYTES =
            SECTION_VOXEL_COUNT * Integer.BYTES;

    private static final int VLI_VOXEL_EMPTY = 0;
    private static final int VLI_VOXEL_OPAQUE = 1;
    private static final int VLI_VOXEL_TRANSLUCENT = 2;
    private static final int VLI_VOXEL_PARTIAL = 3;

    // 体素字 32 bit 布局（2026-10-31 重排，给 typeCode 腾出 5 bit）：
    //   bits  0..1   voxelClass
    //   bits  2..5   emission（原版光级 0..15）
    //   bits  6..10  光源档案 id（0..31，见 local_light_profile.glsl）
    //   bits 11..15  r5
    //   bits 16..20  g5
    //   bits 21..25  b5
    //   bit  26      染色玻璃标记
    //   bits 27..31  partialTransmission（5 bit，31 = 全透）
    // ⚠ 改这里必须同步：glass_tint_common.glsl、rt_test.rgen、rt_vpt_irradiance.comp、
    //   VulkanCore.cpp 的 (word >> 6) / partial 解包点。
    private static final int VLI_STAINED_GLASS_BIT = 1 << 26;
    private static final int VLI_PARTIAL_SHIFT = 27;
    private static final int VLI_PARTIAL_MAX = 31;
    private static final boolean DEBUG = Boolean.getBoolean("rtx.debug");

    private static final int TERRAIN_LAYER_MASK =
            (1 << ChunkSectionLayer.values().length) - 1;


    private static final int RT_STATE_GLASS_SHIFT = 0;
    private static final int RT_STATE_GLASS_MASK = 0x1F;
    private static final int RT_STATE_FILL_SHIFT = 5;
    private static final int RT_STATE_FILL_MASK = 0x3FF;
    private static final int RT_STATE_TRANSLUCENT_SHIFT = 15;
    private static final int RT_STATE_TRANSLUCENT_MASK = 0x1F;
    private static final int RT_STATE_VALID_BIT = 1 << 20;

    private static int rtStateCache(BlockState state) {
        final RtStateCache duck = (RtStateCache) (Object) state;
        final int cached = duck.rt$getStateCache();
        if ((cached & RT_STATE_VALID_BIT) != 0) {
            return cached;
        }

        final Block block = state.getBlock();
        final int glassMarker = resolveTrackedGlassMarker(block) & RT_STATE_GLASS_MASK;

        int fillPermille = 1000;
        if (state.canOcclude() && !state.isSolidRender()) {
            double[] volume = {0.0};
            state.getOcclusionShape().forAllBoxes(
                    (minX, minY, minZ, maxX, maxY, maxZ) ->
                            volume[0] += (maxX - minX) * (maxY - minY) * (maxZ - minZ)
            );
            fillPermille = Math.max(
                    0,
                    Math.min(1000, (int) Math.round(volume[0] * 1000.0))
            );
        }

        final int translucentMarker =
                resolveTranslucentMarker(block) & RT_STATE_TRANSLUCENT_MASK;

        final int computed = (glassMarker << RT_STATE_GLASS_SHIFT)
                | (fillPermille << RT_STATE_FILL_SHIFT)
                | (translucentMarker << RT_STATE_TRANSLUCENT_SHIFT)
                | RT_STATE_VALID_BIT;
        duck.rt$setStateCache(computed);
        return computed;
    }

    private static int occlusionFillPermille(BlockState state) {
        return (rtStateCache(state) >> RT_STATE_FILL_SHIFT) & RT_STATE_FILL_MASK;
    }

    private static final ThreadLocal<SectionScratch> SECTION_SCRATCH =
            ThreadLocal.withInitial(SectionScratch::new);

    private static final IdentityHashMap<Block, Integer> STAINED_PANE_MARKERS =
            createStainedPaneMarkers();

    /** Block → 光源档案 id。方块种类有限，查表后不必每次再走注册名匹配。 */
    private static final Map<Block, Integer> LIGHT_PROFILE_CACHE =
            new ConcurrentHashMap<>();



    private static final int RT_MARKER_GENERIC_TRANSLUCENT = 2;
    private static final int RT_MARKER_TINTED_GLASS = 19;
    private static final int RT_MARKER_ICE = 20;
    private static final int RT_MARKER_SLIME = 21;
    private static final int RT_MARKER_HONEY = 22;
    private static final int RT_MARKER_NETHER_PORTAL = 24;
    private static final int RT_MARKER_FOLIAGE = 25;
    private static final int RT_MARKER_LEAVES = 26;

    private static final int GLASS_CONNECT_MASK_SHIFT = 8;
    private static final int GLASS_CONNECT_MASK_BITS = 0x0F;
    private static final int GLASS_FLAT_CUBE_BIT = 0x10;
    private static final int GLASS_PAD_BITS =
            GLASS_CONNECT_MASK_BITS | GLASS_FLAT_CUBE_BIT;
    private static final int GLASS_PAD_CLEAR =
            ~(GLASS_PAD_BITS << GLASS_CONNECT_MASK_SHIFT);



    private static final int SC_REPORT_WINDOW = 256;

    private static volatile Object SC_DEDUP_LEVEL = null;

    private static final AtomicLong SC_COUNT = new AtomicLong();

    // 2026-11-04：报告的时间兜底。只按"每 256 段"触发时，小场景（一局只编译
    // 两三百段）可能刚好错过边界，整局拿不到任何分相数据。
    private static volatile long SC_LAST_REPORT_NANOS = System.nanoTime();
    private static final long SC_REPORT_INTERVAL_NANOS = 10_000_000_000L;
    private static final AtomicLong SC_TOTAL_NANOS = new AtomicLong();
    private static final AtomicLong SC_MAX_NANOS = new AtomicLong();
    private static final AtomicLong SC_TAG_NANOS = new AtomicLong();
    private static final AtomicLong SC_FUSED_NANOS = new AtomicLong();
    private static final AtomicLong SC_JNI_NANOS = new AtomicLong();
    private static final AtomicLong SC_OMM_NANOS = new AtomicLong();
    private static final AtomicLong SC_CLEAR_NANOS = new AtomicLong();
    private static final AtomicLong SC_VOXEL_NANOS = new AtomicLong();
    private static final AtomicLong SC_VOXEL_LOOP_NANOS = new AtomicLong();
    private static final AtomicLong SC_VOXEL_JNI_NANOS = new AtomicLong();

    private static final boolean SECTION_FAST_FILL =
            Boolean.getBoolean("rtx.sectionFastFill");

    // 2026-11-04：体素填充的两条快路径（默认开，环境变量可关，不需要重编）。
    //   ORION_VOXEL_DIRECT_SECTION=0 -> 退回 region.getBlockState(pos)
    //   ORION_VOXEL_SINGLE_FILL=0    -> 退回逐体素的三重循环
    private static boolean rtx$envFlag(String name, boolean fallback) {
        final String raw = System.getenv(name);
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        return !(raw.charAt(0) == '0'
                || raw.charAt(0) == 'f'
                || raw.charAt(0) == 'F');
    }

    private static final boolean VOXEL_DIRECT_SECTION =
            rtx$envFlag("ORION_VOXEL_DIRECT_SECTION", true);
    private static final boolean VOXEL_SINGLE_FILL =
            rtx$envFlag("ORION_VOXEL_SINGLE_FILL", true);
    private static final boolean VOXEL_PALETTE_WORDS =
            rtx$envFlag("ORION_VOXEL_PALETTE_WORDS", true);
    private static final boolean PALETTE_DIAG =
            Boolean.getBoolean("rtx.diag.sectionPalette");

    private static final AtomicLong PD_SECTIONS = new AtomicLong();
    private static final AtomicLong PD_NO_SNAPSHOT = new AtomicLong();
    private static final AtomicLong PD_NO_PALETTE = new AtomicLong();
    private static final AtomicLong PD_AIR_ONLY = new AtomicLong();
    private static final AtomicLong PD_SINGLE_NONAIR = new AtomicLong();
    private static final AtomicLong PD_SINGLE_NONAIR_CLEAN = new AtomicLong();
    private static final AtomicLong PD_VPT_ANY = new AtomicLong();
    private static final AtomicLong PD_HAS_GLASS = new AtomicLong();
    private static final AtomicLong PD_HAS_EMISSIVE = new AtomicLong();
    private static final AtomicLong PD_HAS_PARTIAL = new AtomicLong();
    private static final AtomicLong PD_PALETTE_ENTRIES = new AtomicLong();
    private static final AtomicLong PD_PALETTE_MAX = new AtomicLong();

    // 零分配地遍历 palette：SectionScratch 每 worker 一份，避免 lambda/数组逃逸。
    private static final class PaletteProbe implements java.util.function.Consumer<BlockState> {
        int count;
        BlockState first;

        void reset() {
            count = 0;
            first = null;
        }

        @Override
        public void accept(BlockState state) {
            if (count == 0) {
                first = state;
            }
            ++count;
        }
    }

    private static SectionCopy sectionCopyAt(
            SectionPos sectionPos,
            net.minecraft.client.renderer.chunk.RenderSectionRegion region
    ) {
        if (!(region instanceof RenderSectionRegionAccessor accessor)) {
            return null;
        }
        return accessor.invokeGetSection(
                sectionPos.x(),
                sectionPos.y(),
                sectionPos.z()
        );
    }

    private static void paletteDiagReport() {
        final long n = PD_SECTIONS.getAndSet(0L);
        if (n <= 0L) {
            return;
        }
        final long noSnapshot = PD_NO_SNAPSHOT.getAndSet(0L);
        final long noPalette = PD_NO_PALETTE.getAndSet(0L);
        final long airOnly = PD_AIR_ONLY.getAndSet(0L);
        final long singleNonAir = PD_SINGLE_NONAIR.getAndSet(0L);
        final long singleNonAirClean = PD_SINGLE_NONAIR_CLEAN.getAndSet(0L);
        final long vptAny = PD_VPT_ANY.getAndSet(0L);
        final long hasGlass = PD_HAS_GLASS.getAndSet(0L);
        final long hasEmissive = PD_HAS_EMISSIVE.getAndSet(0L);
        final long hasPartial = PD_HAS_PARTIAL.getAndSet(0L);
        final long entries = PD_PALETTE_ENTRIES.getAndSet(0L);
        final long paletteMax = PD_PALETTE_MAX.getAndSet(0L);

        System.out.println(
                "[SECTION PALETTE]"
                        + " n=" + n
                        + " noSnapshot=" + noSnapshot
                        + " emptyChunk=" + noPalette
                        + " airOnly=" + airOnly
                        + " singleNonAir=" + singleNonAir
                        + " singleNonAirClean=" + singleNonAirClean
                        + " vptAny=" + vptAny
                        + " hasGlass=" + hasGlass
                        + " hasEmissive=" + hasEmissive
                        + " hasPartial=" + hasPartial
                        + " avgPalette=" + scRound((double) entries / n)
                        + " maxPalette=" + paletteMax
                        + "  (每段 palette 条目数/特征，诊断用)"
        );
    }

    private static void scReport() {
        final long n = SC_COUNT.getAndSet(0L);
        if (n <= 0L) {
            return;
        }

        final double totalMs =
                SC_TOTAL_NANOS.getAndSet(0L) / 1_000_000.0;
        final double maxMs =
                SC_MAX_NANOS.getAndSet(0L) / 1_000_000.0;
        final double tagMs =
                SC_TAG_NANOS.getAndSet(0L) / 1_000_000.0;
        final double fusedMs =
                SC_FUSED_NANOS.getAndSet(0L) / 1_000_000.0;
        final double jniMs =
                SC_JNI_NANOS.getAndSet(0L) / 1_000_000.0;
        final double ommMs =
                SC_OMM_NANOS.getAndSet(0L) / 1_000_000.0;
        final double clearMs =
                SC_CLEAR_NANOS.getAndSet(0L) / 1_000_000.0;
        final double voxelMs =
                SC_VOXEL_NANOS.getAndSet(0L) / 1_000_000.0;
        final double voxelLoopMs =
                SC_VOXEL_LOOP_NANOS.getAndSet(0L) / 1_000_000.0;
        final double voxelJniMs =
                SC_VOXEL_JNI_NANOS.getAndSet(0L) / 1_000_000.0;

        System.out.println(
                "[SECTION COMPILE]"
                        + " n=" + n
                        + " avgMs=" + scRound(totalMs / n)
                        + " maxMs=" + scRound(maxMs)
                        + " tagMs=" + scRound(tagMs / n)
                        + " fusedMs=" + scRound(fusedMs / n)
                        + " jniMs=" + scRound(jniMs / n)
                        + " ommMs=" + scRound(ommMs / n)
                        + " clearMs=" + scRound(clearMs / n)
                        + " voxelMs=" + scRound(voxelMs / n)
                        + " vxLoopMs=" + scRound(voxelLoopMs / n)
                        + " vxJniMs=" + scRound(voxelJniMs / n)
                        + "  (= worker 侧每个 section 的 RT 上传路径分相，"
                        + SC_REPORT_WINDOW + " 个一报)"
        );

        if (PALETTE_DIAG) {
            paletteDiagReport();
        }
    }

    private static double scRound(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static IdentityHashMap<Block, Integer> createStainedPaneMarkers() {
        IdentityHashMap<Block, Integer> markers =
                new IdentityHashMap<>(32);

        for (net.minecraft.world.item.DyeColor dye :
                net.minecraft.world.item.DyeColor.values()) {
            markers.put(
                    Blocks.STAINED_GLASS_PANE.pick(
                            dye
                    ),
                    3 + dye.getId()
            );
        }

        return markers;
    }


    @Inject(method = "compile", at = @At("HEAD"))
    private void onCompileHead(SectionPos sectionPos, net.minecraft.client.renderer.chunk.RenderSectionRegion region, com.mojang.blaze3d.vertex.VertexSorting vertexSorting, net.minecraft.client.renderer.SectionBufferBuilderPack builders, CallbackInfoReturnable<SectionCompiler.Results> cir) {
        com.example.client.latency.InteractionLatencyProbe.noteCompileStart(sectionPos);
    }

    @Inject(method = "compile", at = @At("RETURN"))
    private void onCompileReturn(SectionPos sectionPos, net.minecraft.client.renderer.chunk.RenderSectionRegion region, com.mojang.blaze3d.vertex.VertexSorting vertexSorting, net.minecraft.client.renderer.SectionBufferBuilderPack builders, CallbackInfoReturnable<SectionCompiler.Results> cir) {
        com.example.client.latency.InteractionLatencyProbe.noteCompileReturn(sectionPos);
        SectionCompiler.Results results = cir.getReturnValue();
        if (results == null) return;

        if (FarFieldGate.shouldSuppress(sectionPos)) {
            FarFieldGate.recordState(sectionPos, false);
            return;
        }
        FarFieldGate.recordState(sectionPos, true);

        final long scStartNanos = System.nanoTime();
        long scTagNanos = 0L;
        long scFusedNanos = 0L;
        long scJniNanos = 0L;
        long scOmmNanos = 0L;
        long scClearNanos = 0L;
        long scVoxelNanos = 0L;



        final SectionScratch scratch = SECTION_SCRATCH.get();
        scratch.clearVoxelAccumulators();
        final int[] vptRed = scratch.vptRed;
        final int[] vptGreen = scratch.vptGreen;
        final int[] vptBlue = scratch.vptBlue;
        final int[] vptCount = scratch.vptCount;

        int uploadedLayerMask = 0;

        int matchedTranslucentQuads = 0;

        for (Map.Entry<net.minecraft.client.renderer.chunk.ChunkSectionLayer, com.mojang.blaze3d.vertex.MeshData> entry : results.renderedLayers.entrySet()) {
            com.mojang.blaze3d.vertex.MeshData mesh = entry.getValue();
            if (mesh != null) {
                var drawState = mesh.drawState();

                ByteBuffer vertexBuffer = mesh.vertexBuffer();

                int vertexCount = drawState.vertexCount();
                int stride = drawState.format().getVertexSize();
                int layerId =
                        entry.getKey().ordinal();

                uploadedLayerMask |= 1 << layerId;

                if (vertexBuffer != null &&
                        vertexBuffer.isDirect() &&
                        vertexCount > 0) {

                    final boolean translucentLayer =
                            entry.getKey().name().contains("TRANSLUCENT");

                    if (translucentLayer) {
                        final long scTTag = System.nanoTime();
                        matchedTranslucentQuads += tagTranslucentQuads(
                                sectionPos,
                                region,
                                vertexBuffer,
                                vertexCount,
                                stride
                        );

                        matchedTranslucentQuads += fillUntaggedTranslucentQuads(
                                vertexBuffer,
                                vertexCount,
                                stride
                        );
                        scTagNanos += System.nanoTime() - scTTag;
                    } else {
                        final long scTFused = System.nanoTime();
                        boolean vptRustHandled = false;
                        if (RUST_VPT) {
                            try {
                                vptRustHandled = accumulateVptAlbedoRust(
                                        sectionPos,
                                        region,
                                        vertexBuffer,
                                        vertexCount,
                                        stride,
                                        vptRed,
                                        vptGreen,
                                        vptBlue,
                                        vptCount,
                                        entry.getKey().ordinal() == 1,
                                        scratch);
                            } catch (Throwable failure) {
                                if (VPT_DIAG < 3) {
                                    VPT_DIAG++;
                                    System.out.println("[RUST-VPT] failed, fallback to Java: " + failure
                                            + " | vc=" + vertexCount + " cap=" + vertexBuffer.capacity()
                                            + " lim=" + vertexBuffer.limit() + " pos=" + vertexBuffer.position()
                                            + " stride=" + stride + " ord=" + entry.getKey().ordinal());
                                }
                                vptRustHandled = false;
                            }
                        }
                        if (!vptRustHandled) {
                            accumulateVptAlbedoAndTagRainPuddles(
                                    sectionPos,
                                    region,
                                    vertexBuffer,
                                    vertexCount,
                                    stride,
                                    vptRed,
                                    vptGreen,
                                    vptBlue,
                                    vptCount,
                                    entry.getKey().ordinal() == 1,
                                    scratch
                            );
                        }
                        scFusedNanos += System.nanoTime() - scTFused;
                        if (layerId == 1) {
                            final long scTTag = System.nanoTime();
                            matchedTranslucentQuads += tagTranslucentQuads(
                                    sectionPos,
                                    region,
                                    vertexBuffer,
                                    vertexCount,
                                    stride,
                                    true
                            );
                            scTagNanos += System.nanoTime() - scTTag;
                        }
                    }

                    ByteBuffer scCulledBuffer = null;

                    if (translucentLayer || layerId == 1) {
                        final ByteBuffer[] scCullOut = new ByteBuffer[1];
                        final int scCulledVerts = cullInteriorGlassFaces(
                                sectionPos,
                                region,
                                vertexBuffer,
                                vertexCount,
                                stride,
                                scCullOut
                        );

                        if (scCulledVerts >= 0) {
                            scCulledBuffer = scCullOut[0];
                            vertexCount = scCulledVerts;
                        }
                    }

                    long pointer =
                            MemoryUtil.memAddress(
                                    scCulledBuffer != null
                                            ? scCulledBuffer
                                            : vertexBuffer
                            );

                    long scChunkHash = 0L;

                    if (SectionUploadDedup.enabled() && vertexCount > 0) {
                        final Object level =
                                net.minecraft.client.Minecraft.getInstance().level;

                        if (SC_DEDUP_LEVEL != level) {
                            SC_DEDUP_LEVEL = level;
                            SectionUploadDedup.invalidateAll();
                        }

                        final long scKey =
                                SectionUploadDedup.key(
                                        sectionPos.x(),
                                        sectionPos.y(),
                                        sectionPos.z(),
                                        layerId
                                );

                        scChunkHash =
                                SectionUploadDedup.hash(pointer, vertexCount * stride);

                        if (SectionUploadDedup.shouldSkip(scKey, scChunkHash)) {
                            continue;
                        }
                    }

                    final long scTJni = System.nanoTime();
                    try {
                        NativeVulkan.uploadChunk(
                                sectionPos.x(),
                                sectionPos.y(),
                                sectionPos.z(),
                                layerId,
                                pointer,
                                vertexCount,
                                stride
                        );
                    } catch (Throwable t) {
                        t.printStackTrace();
                    }
                    final long scOneJni = System.nanoTime() - scTJni;
                    scJniNanos += scOneJni;
                    if (NativeVulkan.rtActive) {
                        com.example.client.FrameBudget.recordUploadChunk(scOneJni);
                    }

                    if (SectionUploadDedup.enabled() && vertexCount > 0) {
                        SectionUploadDedup.record(
                                SectionUploadDedup.key(
                                        sectionPos.x(),
                                        sectionPos.y(),
                                        sectionPos.z(),
                                        layerId
                                ),
                                scChunkHash
                        );
                    }

                    if (layerId == 1) {
                        final long scTOmm = System.nanoTime();
                        final ByteBuffer ommVertexBuffer =
                                scCulledBuffer != null
                                        ? scCulledBuffer
                                        : vertexBuffer;
                        final OmmCutoutClassifier.Result omm =
                                OmmCutoutClassifier.buildForMinecraftQuads(
                                        ommVertexBuffer,
                                        vertexCount,
                                        stride
                                );
                        try {
                            NativeVulkan.uploadCutoutOmmSection(
                                    sectionPos.x(),
                                    sectionPos.y(),
                                    sectionPos.z(),
                                    omm.data() == null
                                            ? 0L
                                            : MemoryUtil.memAddress(omm.data()),
                                    omm.data() == null
                                            ? 0
                                            : omm.data().limit(),
                                    omm.triangleCount(),
                                    OmmCutoutClassifier.SUBDIVISION_LEVEL,
                                    omm.knownMicroTriangles()
                            );
                        } catch (Throwable t) {
                            t.printStackTrace();
                        } finally {
                            omm.free();
                        }
                        scOmmNanos += System.nanoTime() - scTOmm;
                    }
                }
            }
        }

        final int missingLayerMask =
                (~uploadedLayerMask) & TERRAIN_LAYER_MASK;

        if (missingLayerMask != 0) {
            final long scTClear = System.nanoTime();
            try {
                NativeVulkan.clearChunkLayers(
                        sectionPos.x(),
                        sectionPos.y(),
                        sectionPos.z(),
                        missingLayerMask
                );
            } catch (Throwable t) {
                t.printStackTrace();
            }
            scClearNanos += System.nanoTime() - scTClear;

            SectionUploadDedup.invalidateSection(
                    sectionPos.x(),
                    sectionPos.y(),
                    sectionPos.z(),
                    missingLayerMask
            );
        }

        final long scTVoxel = System.nanoTime();
        final int glassBlockCount = uploadSectionVoxelLight(
                sectionPos,
                region,
                vptRed,
                vptGreen,
                vptBlue,
                vptCount,
                scratch
        );
        scVoxelNanos += System.nanoTime() - scTVoxel;

        


        if (DEBUG && matchedTranslucentQuads > 0) {
            System.out.println(
                    "[T1 TRANSLUCENT MARKER]"
                            + " section=("
                            + sectionPos.x()
                            + ","
                            + sectionPos.y()
                            + ","
                            + sectionPos.z()
                            + ")"
                            + " glassBlocks="
                            + glassBlockCount
                            + " matchedQuads="
                            + matchedTranslucentQuads
            );
        }

        final long scTotalNanos = System.nanoTime() - scStartNanos;
        SC_TOTAL_NANOS.addAndGet(scTotalNanos);
        SC_MAX_NANOS.accumulateAndGet(scTotalNanos, Math::max);
        SC_TAG_NANOS.addAndGet(scTagNanos);
        SC_FUSED_NANOS.addAndGet(scFusedNanos);
        SC_JNI_NANOS.addAndGet(scJniNanos);
        SC_OMM_NANOS.addAndGet(scOmmNanos);
        SC_CLEAR_NANOS.addAndGet(scClearNanos);
        SC_VOXEL_NANOS.addAndGet(scVoxelNanos);

        // 2026-11-04：段数窗口 或 时间兜底，二者先到先打。
        final long scReportCount = SC_COUNT.incrementAndGet();
        final long scReportNow = System.nanoTime();
        if (scReportCount % SC_REPORT_WINDOW == 0L
                || scReportNow - SC_LAST_REPORT_NANOS >= SC_REPORT_INTERVAL_NANOS) {
            SC_LAST_REPORT_NANOS = scReportNow;
            scReport();
        }
    }


    private static int getTrackedGlassMarker(
            BlockState blockState
    ) {
        return (rtStateCache(blockState) >> RT_STATE_GLASS_SHIFT) & RT_STATE_GLASS_MASK;
    }



    private static int getTranslucentMarker(
            BlockState blockState
    ) {
        return (rtStateCache(blockState) >> RT_STATE_TRANSLUCENT_SHIFT)
                & RT_STATE_TRANSLUCENT_MASK;
    }


    private static int resolveTranslucentMarker(
            Block block
    ) {
        if (block == Blocks.NETHER_PORTAL) {
            return RT_MARKER_NETHER_PORTAL;
        }

        final int glassMarker =
                resolveTrackedGlassMarker(
                        block
                );

        if (glassMarker >= 2) {
            return glassMarker;
        }

        if (block == Blocks.TINTED_GLASS) {
            return RT_MARKER_TINTED_GLASS;
        }

        if (block == Blocks.ICE ||
                block == Blocks.PACKED_ICE ||
                block == Blocks.BLUE_ICE ||
                block == Blocks.FROSTED_ICE) {
            return RT_MARKER_ICE;
        }

        if (block == Blocks.SLIME_BLOCK) {
            return RT_MARKER_SLIME;
        }

        if (block == Blocks.HONEY_BLOCK) {
            return RT_MARKER_HONEY;
        }

        final BlockState state =
                block.defaultBlockState();

        if (!state.getFluidState().isEmpty()) {
            return 0;
        }

        return 0;
    }


    private static int resolveTrackedGlassMarker(
            Block block
    ) {
        if (block == Blocks.GLASS) {
            return 2;
        }

        if (block instanceof StainedGlassBlock stainedGlass) {
            final int dyeId = Math.max(
                    0,
                    Math.min(
                            15,
                            stainedGlass.getColor().getId()
                    )
            );

            return 3 + dyeId;
        }

        if (block == Blocks.GLASS_PANE) {
            return 2;
        }

        final Integer paneMarker =
                STAINED_PANE_MARKERS.get(
                        block
                );

        if (paneMarker != null) {
            return paneMarker;
        }

        final String path =
                BuiltInRegistries.BLOCK
                        .getKey(block)
                        .getPath();

        if ("glass_pane".equals(path)) {
            return 2;
        }

        if (path.endsWith("_stained_glass_pane")) {
            final String dyeName =
                    path.substring(
                            0,
                            path.length() - "_stained_glass_pane".length()
                    );

            for (int dyeId = 0; dyeId < 16; ++dyeId) {
                if (net.minecraft.world.item.DyeColor.byId(dyeId)
                        .getName()
                        .equals(dyeName)) {
                    return 3 + dyeId;
                }
            }
        }

        return 0;
    }



    private static boolean isGlassFamilyMarker(
            int marker
    ) {
        return marker >= 2 && marker <= RT_MARKER_TINTED_GLASS;
    }


    private static boolean isConnectableGlass(
            BlockState state
    ) {
        return getTrackedGlassMarker(state) >= 2 ||
                state.getBlock() == Blocks.TINTED_GLASS;
    }


    private static boolean isFlatGlassOwner(
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            BlockPos.MutableBlockPos ownerCandidateA,
            BlockPos.MutableBlockPos ownerCandidateB
    ) {
        final Block ownerA = region.getBlockState(
                ownerCandidateA
        ).getBlock();

        final Block ownerB = region.getBlockState(
                ownerCandidateB
        ).getBlock();

        return isPlainGlassBlock(ownerA) || isPlainGlassBlock(ownerB);
    }


    private static boolean isPlainGlassBlock(
            Block block
    ) {
        return block == Blocks.GLASS ||
                block == Blocks.GLASS_PANE;
    }


    private static int computeGlassConnectMask(
            float[] x,
            float[] y,
            float[] z,
            float[] u,
            float[] v,
            float centerX,
            float centerY,
            float centerZ,
            int minX,
            int minY,
            int minZ,
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            BlockPos.MutableBlockPos scratch
    ) {
        final float minU = Math.min(Math.min(u[0], u[1]), Math.min(u[2], u[3]));
        final float maxU = Math.max(Math.max(u[0], u[1]), Math.max(u[2], u[3]));
        final float minV = Math.min(Math.min(v[0], v[1]), Math.min(v[2], v[3]));
        final float maxV = Math.max(Math.max(v[0], v[1]), Math.max(v[2], v[3]));

        final int ownCellX = minX + (int) Math.floor(centerX);
        final int ownCellY = minY + (int) Math.floor(centerY);
        final int ownCellZ = minZ + (int) Math.floor(centerZ);

        int mask = 0;

        for (int edge = 0; edge < 4; ++edge) {
            final int a = edge;
            final int b = (edge + 1) & 3;

            final float midX = 0.5f * (x[a] + x[b]);
            final float midY = 0.5f * (y[a] + y[b]);
            final float midZ = 0.5f * (z[a] + z[b]);

            final int bit;

            if (Math.abs(u[a] - u[b]) <= Math.abs(v[a] - v[b])) {
                final float edgeU = 0.5f * (u[a] + u[b]);
                bit = Math.abs(edgeU - minU) <= Math.abs(edgeU - maxU)
                        ? 0x1
                        : 0x2;
            } else {
                final float edgeV = 0.5f * (v[a] + v[b]);
                bit = Math.abs(edgeV - minV) <= Math.abs(edgeV - maxV)
                        ? 0x4
                        : 0x8;
            }

            float stepX = midX - centerX;
            float stepY = midY - centerY;
            float stepZ = midZ - centerZ;

            final float ax = Math.abs(stepX);
            final float ay = Math.abs(stepY);
            final float az = Math.abs(stepZ);

            if (ax >= ay && ax >= az) {
                stepX = stepX < 0.0f ? -0.5f : 0.5f;
                stepY = 0.0f;
                stepZ = 0.0f;
            } else if (ay >= az) {
                stepX = 0.0f;
                stepY = stepY < 0.0f ? -0.5f : 0.5f;
                stepZ = 0.0f;
            } else {
                stepX = 0.0f;
                stepY = 0.0f;
                stepZ = stepZ < 0.0f ? -0.5f : 0.5f;
            }

            final int probeX = minX + (int) Math.floor(midX + stepX);
            final int probeY = minY + (int) Math.floor(midY + stepY);
            final int probeZ = minZ + (int) Math.floor(midZ + stepZ);

            if (probeX == ownCellX &&
                    probeY == ownCellY &&
                    probeZ == ownCellZ) {
                continue;
            }

            scratch.set(
                    probeX,
                    probeY,
                    probeZ
            );

            if (isConnectableGlass(region.getBlockState(scratch))) {
                mask |= bit;
            }
        }

        return mask;
    }


    

    private static int fillUntaggedTranslucentQuads(
            ByteBuffer vertexBuffer,
            int vertexCount,
            int stride
    ) {
        if (vertexBuffer == null ||
                !vertexBuffer.isDirect() ||
                stride != 28 ||
                vertexCount <= 0 ||
                (vertexCount % 4) != 0) {
            return 0;
        }

        final ByteBuffer vertices =
                vertexBuffer
                        .duplicate()
                        .order(
                                ByteOrder.nativeOrder()
                        );

        int tagged = 0;
        final int quadCount = vertexCount / 4;

        for (int quad = 0; quad < quadCount; ++quad) {
            final int quadVertexBase = quad * 4;
            final float centerU = (
                    vertices.getFloat(quadVertexBase * stride + 16) +
                    vertices.getFloat((quadVertexBase + 1) * stride + 16) +
                    vertices.getFloat((quadVertexBase + 2) * stride + 16) +
                    vertices.getFloat((quadVertexBase + 3) * stride + 16)
            ) * 0.25f;
            final float centerV = (
                    vertices.getFloat(quadVertexBase * stride + 20) +
                    vertices.getFloat((quadVertexBase + 1) * stride + 20) +
                    vertices.getFloat((quadVertexBase + 2) * stride + 20) +
                    vertices.getFloat((quadVertexBase + 3) * stride + 20)
            ) * 0.25f;

            if (!PBRAtlasStorage.spriteIsSeeThrough(centerU, centerV)) {
                continue;
            }

            for (int v = 0; v < 4; ++v) {
                final int markerOffset =
                        (quadVertexBase + v) * stride + 27;

                if ((vertices.get(markerOffset) & 0xFF) != 0) {
                    continue;
                }

                vertices.put(
                        markerOffset,
                        (byte) RT_MARKER_GENERIC_TRANSLUCENT
                );

                ++tagged;
            }
        }

        return tagged;
    }

    private static int tagTranslucentQuads(
            SectionPos sectionPos,
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            ByteBuffer vertexBuffer,
            int vertexCount,
            int stride
    ) {
        return tagTranslucentQuads(
                sectionPos,
                region,
                vertexBuffer,
                vertexCount,
                stride,
                false
        );
    }

    private static int tagTranslucentQuads(
            SectionPos sectionPos,
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            ByteBuffer vertexBuffer,
            int vertexCount,
            int stride,
            boolean glassOnly
    ) {
        if (
                region == null ||
                        vertexBuffer == null ||
                        !vertexBuffer.isDirect() ||
                        stride != 28 ||
                        vertexCount <= 0 ||
                        (vertexCount % 4) != 0
        ) {
            return 0;
        }

        ByteBuffer vertices =
                vertexBuffer
                        .duplicate()
                        .order(
                                ByteOrder.nativeOrder()
                        );

        final int minX =
                sectionPos.minBlockX();

        final int minY =
                sectionPos.minBlockY();

        final int minZ =
                sectionPos.minBlockZ();

        int matchedTranslucentQuads =
                0;

        BlockPos.MutableBlockPos ownerCandidateA =
                new BlockPos.MutableBlockPos();

        BlockPos.MutableBlockPos ownerCandidateB =
                new BlockPos.MutableBlockPos();

        BlockPos.MutableBlockPos glassConnectScratch =
                new BlockPos.MutableBlockPos();

        final int quadCount =
                vertexCount / 4;

        final float[] x =
                new float[4];

        final float[] y =
                new float[4];

        final float[] z =
                new float[4];

        final float[] u =
                new float[4];

        final float[] v =
                new float[4];

        for (int quad = 0; quad < quadCount; ++quad) {
            final int preMarker =
                    vertices.get((quad * 4) * stride + 27) & 0xFF;

            if (glassOnly) {
                if (!isGlassFamilyMarker(preMarker)) {
                    continue;
                }
            } else if (preMarker != 0 && !isGlassFamilyMarker(preMarker)) {
                continue;
            }

            float centerX =
                    0.0f;

            float centerY =
                    0.0f;

            float centerZ =
                    0.0f;

            for (int vertex = 0; vertex < 4; ++vertex) {
                final int base =
                        (quad * 4 + vertex) *
                                stride;

                x[vertex] =
                        vertices.getFloat(
                                base
                        );

                y[vertex] =
                        vertices.getFloat(
                                base + 4
                        );

                z[vertex] =
                        vertices.getFloat(
                                base + 8
                        );

                u[vertex] =
                        vertices.getFloat(
                                base + 16
                        );

                v[vertex] =
                        vertices.getFloat(
                                base + 20
                        );

                centerX +=
                        x[vertex];

                centerY +=
                        y[vertex];

                centerZ +=
                        z[vertex];
            }

            centerX *=
                    0.25f;

            centerY *=
                    0.25f;

            centerZ *=
                    0.25f;


            final float edge1X =
                    x[1] - x[0];

            final float edge1Y =
                    y[1] - y[0];

            final float edge1Z =
                    z[1] - z[0];


            final float edge2X =
                    x[2] - x[0];

            final float edge2Y =
                    y[2] - y[0];

            final float edge2Z =
                    z[2] - z[0];


            float normalX =
                    edge1Y * edge2Z -
                            edge1Z * edge2Y;

            float normalY =
                    edge1Z * edge2X -
                            edge1X * edge2Z;

            float normalZ =
                    edge1X * edge2Y -
                            edge1Y * edge2X;


            final float normalLengthSquared =
                    normalX * normalX +
                            normalY * normalY +
                            normalZ * normalZ;


            if (normalLengthSquared <= 1.0e-12f) {
                continue;
            }


            final float inverseNormalLength =
                    1.0f /
                            (float)Math.sqrt(
                                    normalLengthSquared
                            );


            normalX *=
                    inverseNormalLength;

            normalY *=
                    inverseNormalLength;

            normalZ *=
                    inverseNormalLength;


            final float probeDistance =
                    0.01f;


            final int localAX =
                    (int)Math.floor(
                            centerX -
                                    normalX *
                                            probeDistance
                    );

            final int localAY =
                    (int)Math.floor(
                            centerY -
                                    normalY *
                                            probeDistance
                    );

            final int localAZ =
                    (int)Math.floor(
                            centerZ -
                                    normalZ *
                                            probeDistance
                    );


            final int localBX =
                    (int)Math.floor(
                            centerX +
                                    normalX *
                                            probeDistance
                    );

            final int localBY =
                    (int)Math.floor(
                            centerY +
                                    normalY *
                                            probeDistance
                    );

            final int localBZ =
                    (int)Math.floor(
                            centerZ +
                                    normalZ *
                                            probeDistance
                    );


            ownerCandidateA.set(
                    minX + localAX,
                    minY + localAY,
                    minZ + localAZ
            );


            ownerCandidateB.set(
                    minX + localBX,
                    minY + localBY,
                    minZ + localBZ
            );


            final boolean markerAlreadyWritten =
                    preMarker != 0;

            boolean glassConnectCandidate =
                    markerAlreadyWritten;

            int translucentMarker;

            if (markerAlreadyWritten) {
                translucentMarker =
                        preMarker;
            } else {
                final net.minecraft.world.level.block.state.BlockState ownerStateA =
                        region.getBlockState(ownerCandidateA);
                final net.minecraft.world.level.block.state.BlockState ownerStateB =
                        region.getBlockState(ownerCandidateB);

                translucentMarker =
                        getTranslucentMarker(ownerStateA);

                if (translucentMarker < 2) {
                    translucentMarker =
                            getTranslucentMarker(ownerStateB);
                }

                glassConnectCandidate =
                        translucentMarker >= 2;

                final boolean isRedstoneWireOwner =
                        ownerStateA.is(Blocks.REDSTONE_WIRE) ||
                        ownerStateB.is(Blocks.REDSTONE_WIRE);

                if (translucentMarker == 0 && !isRedstoneWireOwner) {
                    final float centerU =
                            (u[0] + u[1] + u[2] + u[3]) * 0.25f;
                    final float centerV =
                            (v[0] + v[1] + v[2] + v[3]) * 0.25f;

                    translucentMarker =
                            PBRAtlasStorage.spriteIsSeeThrough(
                                    centerU,
                                    centerV
                            )
                                    ? RT_MARKER_GENERIC_TRANSLUCENT
                                    : 0;

                    glassConnectCandidate =
                            false;
                }
            }


            if (
                    translucentMarker >= 2
            ) {

                final boolean glassConnect =
                        glassConnectCandidate &&
                                isGlassFamilyMarker(translucentMarker);

                final boolean flatGlassWindow =
                        translucentMarker == RT_MARKER_GENERIC_TRANSLUCENT &&
                                isFlatGlassOwner(
                                        region,
                                        ownerCandidateA,
                                        ownerCandidateB
                                );

                final int connectMask = glassConnect
                        ? computeGlassConnectMask(
                                x,
                                y,
                                z,
                                u,
                                v,
                                centerX,
                                centerY,
                                centerZ,
                                minX,
                                minY,
                                minZ,
                                region,
                                glassConnectScratch
                        )
                        : 0;

                // Remap clear glass (Blocks.GLASS / GLASS_PANE) UVs to the non-cutout white_stained_glass
                // atlas rect to eliminate alpha-0 noise while preserving marker=2 (vec3(1.0) colorless
                // transmission) and GLASS_FLAT_CUBE_BIT.
                final boolean remapClearGlassCleanUv =
                        flatGlassWindow && PBRAtlasStorage.clearGlassCleanUvValid;
                final int glassPadValue =
                        connectMask |
                                (flatGlassWindow ? GLASS_FLAT_CUBE_BIT : 0);

                float minU = 0.0f;
                float spanU = 1.0f;
                float minV = 0.0f;
                float spanV = 1.0f;
                if (remapClearGlassCleanUv) {
                    minU = Math.min(Math.min(u[0], u[1]), Math.min(u[2], u[3]));
                    final float maxU = Math.max(Math.max(u[0], u[1]), Math.max(u[2], u[3]));
                    minV = Math.min(Math.min(v[0], v[1]), Math.min(v[2], v[3]));
                    final float maxV = Math.max(Math.max(v[0], v[1]), Math.max(v[2], v[3]));
                    spanU = Math.max(maxU - minU, 1.0e-7f);
                    spanV = Math.max(maxV - minV, 1.0e-7f);
                }

                for (int vertex = 0; vertex < 4; ++vertex) {
                    final int vertexBase =
                            (quad * 4 + vertex) *
                                    stride;

                    if (remapClearGlassCleanUv) {
                        final float nu = PBRAtlasStorage.clearGlassCleanU0 +
                                ((u[vertex] - minU) / spanU) *
                                        (PBRAtlasStorage.clearGlassCleanU1 - PBRAtlasStorage.clearGlassCleanU0);
                        final float nv = PBRAtlasStorage.clearGlassCleanV0 +
                                ((v[vertex] - minV) / spanV) *
                                        (PBRAtlasStorage.clearGlassCleanV1 - PBRAtlasStorage.clearGlassCleanV0);
                        vertices.putFloat(vertexBase + 16, nu);
                        vertices.putFloat(vertexBase + 20, nv);
                    }

                    if (!markerAlreadyWritten) {
                        vertices.put(
                                vertexBase + 27,
                                (byte)translucentMarker
                        );
                    }

                    if (glassPadValue != 0) {
                        final int lightCoords =
                                vertices.getInt(
                                        vertexBase + 24
                                );

                        vertices.putInt(
                                vertexBase + 24,
                                (lightCoords & GLASS_PAD_CLEAR) |
                                        (glassPadValue << GLASS_CONNECT_MASK_SHIFT)
                        );
                    }
                }

                ++matchedTranslucentQuads;
            }
        }

        return matchedTranslucentQuads;
    }

    private static final java.util.concurrent.atomic.AtomicLong SC_GLASS_CULLED_VERTS =
            new java.util.concurrent.atomic.AtomicLong();

    private static final ThreadLocal<ByteBuffer> GLASS_CULL_SCRATCH =
            ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(0));

    private static boolean glassInteriorCullEnabled() {
        final String raw = System.getProperty("rtx.glassInteriorCull");

        return raw == null || !"false".equalsIgnoreCase(raw);
    }

    private static ByteBuffer glassCullScratch(int bytes) {
        ByteBuffer buffer = GLASS_CULL_SCRATCH.get();

        if (buffer.capacity() < bytes) {
            buffer = ByteBuffer.allocateDirect(bytes);
            GLASS_CULL_SCRATCH.set(buffer);
        }

        buffer.clear();
        buffer.limit(bytes);

        return buffer;
    }

    private static boolean isInteriorSharedGlassFace(
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            BlockPos a,
            BlockPos b
    ) {
        if (a.equals(b)) {
            return false;
        }

        final BlockState stateA = region.getBlockState(a);
        final BlockState stateB = region.getBlockState(b);

        if (stateA == stateB || stateA.getBlock() != stateB.getBlock()) {
            return false;
        }

        return stateA.isCollisionShapeFullBlock(region, a)
                && stateB.isCollisionShapeFullBlock(region, b);
    }

    /**
     * 第二遍：把落在玻璃内部的共享面压缩掉。
     *
     * 不改原缓冲（它仍属于原版 MeshData，可能被别处使用），而是整块拷进
     * 线程本地 scratch 后在 scratch 上做原地压缩（write 指针 <= read 指针，
     * 同缓冲压缩安全），再把压缩后的缓冲交给 uploadChunk。
     *
     * @return 压缩后的顶点数；未启用 / 无需剔除时返回 -1，调用方沿用原缓冲。
     */
    private static int cullInteriorGlassFaces(
            SectionPos sectionPos,
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            ByteBuffer vertexBuffer,
            int vertexCount,
            int stride,
            ByteBuffer[] outBuffer
    ) {
        outBuffer[0] = null;

        if (!glassInteriorCullEnabled() ||
                region == null ||
                vertexBuffer == null ||
                !vertexBuffer.isDirect() ||
                stride != 28 ||
                vertexCount <= 0 ||
                (vertexCount % 4) != 0) {
            return -1;
        }

        final int quadCount = vertexCount / 4;

        final ByteBuffer markerReader = vertexBuffer
                .duplicate()
                .order(ByteOrder.nativeOrder());
        int glassQuads = 0;

        for (int quad = 0; quad < quadCount; ++quad) {
            if (isGlassFamilyMarker(markerReader.get((quad * 4) * stride + 27) & 0xFF)) {
                if (++glassQuads >= 2) {
                    break;
                }
            }
        }

        if (glassQuads < 2) {
            return -1;
        }

        final int byteCount = vertexCount * stride;
        final ByteBuffer source = vertexBuffer
                .duplicate()
                .order(ByteOrder.nativeOrder());
        source.position(0);
        source.limit(byteCount);

        final ByteBuffer out = glassCullScratch(byteCount);
        out.put(source);
        out.position(0);

        final int minX = sectionPos.minBlockX();
        final int minY = sectionPos.minBlockY();
        final int minZ = sectionPos.minBlockZ();

        final float[] vx = new float[4];
        final float[] vy = new float[4];
        final float[] vz = new float[4];
        final BlockPos.MutableBlockPos candidateA = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos candidateB = new BlockPos.MutableBlockPos();

        int writeQuad = 0;
        int culledQuads = 0;

        for (int quad = 0; quad < quadCount; quad++) {
            final int marker = out.get((quad * 4) * stride + 27) & 0xFF;

            boolean drop = false;

            if (isGlassFamilyMarker(marker)) {
                float centerX = 0.0f;
                float centerY = 0.0f;
                float centerZ = 0.0f;

                for (int vertex = 0; vertex < 4; ++vertex) {
                    final int base = (quad * 4 + vertex) * stride;

                    vx[vertex] = out.getFloat(base);
                    vy[vertex] = out.getFloat(base + 4);
                    vz[vertex] = out.getFloat(base + 8);

                    centerX += vx[vertex];
                    centerY += vy[vertex];
                    centerZ += vz[vertex];
                }

                centerX *= 0.25f;
                centerY *= 0.25f;
                centerZ *= 0.25f;

                final float edge1X = vx[1] - vx[0];
                final float edge1Y = vy[1] - vy[0];
                final float edge1Z = vz[1] - vz[0];
                final float edge2X = vx[2] - vx[0];
                final float edge2Y = vy[2] - vy[0];
                final float edge2Z = vz[2] - vz[0];

                final float normalX = edge1Y * edge2Z - edge1Z * edge2Y;
                final float normalY = edge1Z * edge2X - edge1X * edge2Z;
                final float normalZ = edge1X * edge2Y - edge1Y * edge2X;
                final float lengthSquared =
                        normalX * normalX + normalY * normalY + normalZ * normalZ;

                if (lengthSquared > 1.0e-12f) {
                    final float inverseLength =
                            1.0f / (float)Math.sqrt(lengthSquared);

                    final float probe = 0.01f;

                    candidateA.set(
                            minX + (int)Math.floor(centerX - normalX * inverseLength * probe),
                            minY + (int)Math.floor(centerY - normalY * inverseLength * probe),
                            minZ + (int)Math.floor(centerZ - normalZ * inverseLength * probe)
                    );
                    candidateB.set(
                            minX + (int)Math.floor(centerX + normalX * inverseLength * probe),
                            minY + (int)Math.floor(centerY + normalY * inverseLength * probe),
                            minZ + (int)Math.floor(centerZ + normalZ * inverseLength * probe)
                    );

                    if (Math.abs(centerX) <= 32.0f
                            && Math.abs(centerY) <= 32.0f
                            && Math.abs(centerZ) <= 32.0f) {
                        drop = isInteriorSharedGlassFace(region, candidateA, candidateB);
                    }
                }
            }

            if (drop) {
                ++culledQuads;
                continue;
            }

            if (writeQuad != quad) {
                MemoryUtil.memCopy(
                        MemoryUtil.memAddress(out) + (long)quad * 4L * stride,
                        MemoryUtil.memAddress(out) + (long)writeQuad * 4L * stride,
                        4L * stride
                );
            }

            ++writeQuad;
        }

        if (culledQuads == 0) {
            return -1;
        }

        final int newVertexCount = writeQuad * 4;

        out.position(0);
        out.limit(newVertexCount * stride);
        outBuffer[0] = out;

        SC_GLASS_CULLED_VERTS.addAndGet(vertexCount - newVertexCount);

        return newVertexCount;
    }

    private static float quadSpan(float a, float b, float c, float d) {
        final float min = Math.min(Math.min(a, b), Math.min(c, d));
        final float max = Math.max(Math.max(a, b), Math.max(c, d));

        return max - min;
    }


    /**
     * 光源档案 id（5 bit，0..31），写进体素字的 bits 6..10。
     *
     * <p>2026-10-31：取代原来 7 档的粗略分类。每档在
     * {@code cpp/shaders/local_light_profile.glsl} 里自带色温/发射色、满级亮度、
     * 基础传播距离 —— 于是火把、灯笼、营火、岩浆、荧石、海晶灯不再共用
     * {@code emission / 15} 同一个口径。**本方法的返回值与那张表的顺序逐项对应。**</p>
     *
     * <p>按注册名匹配而不是按 {@code Blocks.*} 常量：17 色蜡烛、3 色蛙明灯、
     * 4 级紫水晶芽这些变体自动归并，也不用为每个变体列一行。</p>
     */
    private static int classifyLocalLightType(
            BlockState blockState
    ) {
        final Block block = blockState.getBlock();
        final Integer cached = LIGHT_PROFILE_CACHE.get(block);
        if (cached != null) {
            return cached;
        }
        final int resolved = classifyLocalLightTypeUncached(block);
        LIGHT_PROFILE_CACHE.putIfAbsent(block, resolved);
        return resolved;
    }

    private static int classifyLocalLightTypeUncached(
            Block block
    ) {
        final var blockKey =
                BuiltInRegistries.BLOCK.getKey(block);
        if (blockKey == null || !"minecraft".equals(blockKey.getNamespace())) {
            // 模组方块：没有档案就不猜色温，落到 0 档（暖白 + 原版口径）。
            return 0;
        }

        final String path = blockKey.getPath();

        switch (path) {
            case "torch":
            case "wall_torch":
                return 1;

            case "lantern":
                return 2;

            case "campfire":
                return 3;

            case "fire":
                return 4;

            case "soul_torch":
            case "soul_wall_torch":
                return 5;

            case "soul_lantern":
                return 6;

            case "soul_campfire":
                return 7;

            case "soul_fire":
                return 8;

            case "redstone_torch":
            case "redstone_wall_torch":
                return 9;

            case "redstone_lamp":
                return 10;

            case "lava":
                return 11;

            case "magma_block":
                return 12;

            case "glowstone":
                return 13;

            case "sea_lantern":
                return 14;

            case "shroomlight":
                return 15;

            case "jack_o_lantern":
                return 16;

            case "end_rod":
                return 17;

            case "beacon":
                return 18;

            case "conduit":
                return 19;

            case "nether_portal":
                return 20;

            case "glow_lichen":
                return 21;

            case "crying_obsidian":
                return 24;

            case "respawn_anchor":
                return 25;

            // 只有点燃态才会有 emission > 0，所以不用额外判 LIT 属性。
            case "furnace":
            case "blast_furnace":
            case "smoker":
                return 26;

            case "ochre_froglight":
            case "verdant_froglight":
            case "pearlescent_froglight":
                return 27;

            case "brewing_stand":
                return 28;

            case "cave_vines":
                return 29;

            case "brown_mushroom":
                return 30;

            case "enchanting_table":
                return 31;

            default:
                break;
        }

        // candle / white_candle / … / candle_cake / white_candle_cake
        if (path.startsWith("candle") || path.endsWith("_candle")
                || path.endsWith("_candle_cake")) {
            return 23;
        }

        // amethyst_cluster / large_amethyst_bud / medium_… / small_…
        if (path.endsWith("amethyst_cluster") || path.endsWith("_amethyst_bud")) {
            return 22;
        }

        return 0;
    }

    /**
     * Rust VPT 路径（-Dorion.rustVpt=true）：plan（纯几何探针槽）→ Java 逐槽探针
     * （控制流/调用次数与生产一致；槽位谓词位 0x80|bits，未探=0xFF）→
     * build（albedo 累加 + 就地植被/雨洼打标全在 Rust）。返回 false = 回落 Java 路径。
     * 对拍与 A/B：rust/orion-farfield/bench/OrionFarFieldBench.java VPT 段。
     */
    private static boolean accumulateVptAlbedoRust(
            SectionPos sectionPos,
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            ByteBuffer vertexBuffer, int vertexCount, int stride,
            int[] red, int[] green, int[] blue, int[] count,
            boolean cutoutLayer, SectionScratch scratch) {
        if (region == null || vertexBuffer == null || !vertexBuffer.isDirect()
                || stride != 28 || vertexCount <= 0 || (vertexCount % 4) != 0) {
            return false;
        }
        if (cutoutLayer) {
            final int quadCount = vertexCount / 4;
            for (int quad = 0; quad < quadCount; ++quad) {
                if (isGlassFamilyMarker(vertexBuffer.get((quad * 4) * stride + 27) & 0xFF)) {
                    return false;
                }
            }
        }
        final com.mojang.blaze3d.platform.NativeImage albedoAtlas =
                PBRAtlasStorage.globalVptAlbedoAtlas;
        final boolean doAlbedo = albedoAtlas != null;
        if (!RustBridge.available()) {
            return false;
        }
        if (vertexCount / 4 > VPT_PLAN_QUAD_CAP) {
            return false;
        }

        ByteBuffer pbuf = VPT_PARAMS_BUF.get();
        ByteBuffer vptPlanBuf = VPT_PLAN_BUF.get();
        ByteBuffer vptBitsBuf = VPT_BITS_BUF.get();
        pbuf.clear();
        pbuf.putInt(sectionPos.minBlockX()).putInt(sectionPos.minBlockY()).putInt(sectionPos.minBlockZ());
        pbuf.putInt(vertexCount).putInt(stride);
        pbuf.putInt(doAlbedo ? albedoAtlas.getWidth() : 0);
        pbuf.putInt(doAlbedo ? albedoAtlas.getHeight() : 0);
        pbuf.putInt(cutoutLayer ? 1 : 0);
        pbuf.putInt(doAlbedo ? 1 : 0);
        pbuf.putInt(vertexCount / 4);
        pbuf.putLong(doAlbedo ? albedoAtlas.getPointer() : 0L);
        pbuf.flip();

        vptPlanBuf.clear();
        int slots;
        try {
            slots = RustBridge.vptPlan(pbuf, vertexBuffer, vptPlanBuf);
        } catch (Throwable planFailure) {
            if (VPT_DIAG < 3) {
                VPT_DIAG++;
                System.out.println("[RUST-VPT] PLAN threw: " + planFailure
                        + " | vc=" + vertexCount + " cap=" + vertexBuffer.capacity()
                        + " lim=" + vertexBuffer.limit() + " pos=" + vertexBuffer.position()
                        + " stride=" + stride + " cutout=" + cutoutLayer);
                for (StackTraceElement frame : planFailure.getStackTrace()) {
                    if (frame.getClassName().startsWith("com.example.")) {
                        System.out.println("    at " + frame);
                    }
                }
            }
            return false;
        }
        if (slots < 0 || slots % 6 != 0) {
            if (VPT_DIAG < 3) {
                VPT_DIAG++;
                System.out.println("[RUST-VPT] plan failed (fallback to Java): slots=" + slots
                        + " | vc=" + vertexCount + " cap=" + vertexBuffer.capacity()
                        + " lim=" + vertexBuffer.limit() + " pos=" + vertexBuffer.position()
                        + " stride=" + stride + " cutout=" + cutoutLayer);
            }
            return false;
        }
        final int quads = slots / 6; // 钳制后 quad 数（MC 26.x vertexBuffer 容量按 28B/quad 记，vertexCount 是 4× 展开数）
        if (VPT_DIAG < 3) {
            VPT_DIAG++;
            System.out.println("[RUST-VPT] ok: vc=" + vertexCount + " cap=" + vertexBuffer.capacity()
                    + " lim=" + vertexBuffer.limit() + " pos=" + vertexBuffer.position()
                    + " stride=" + stride + " cutout=" + cutoutLayer
                    + " quadsClaimed=" + (vertexCount / 4) + " quadsRust=" + quads);
        }

        // 探针循环（控制流与生产一致：getBlockState 次数同量同序）
        final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
        vptBitsBuf.clear();
        for (int quad = 0; quad < quads; ++quad) {
            for (int s = 0; s < 6; ++s) {
                final int kind = vptPlanBuf.get() & 0xFF;
                vptPlanBuf.get(); // pad
                final int lx = vptPlanBuf.getShort();
                final int ly = vptPlanBuf.getShort();
                final int lz = vptPlanBuf.getShort();
                byte out;
                switch (kind) {
                    case 1 -> out = (byte) (0x80 | (region.getBlockState(
                            probe.set(sectionPos.minBlockX() + lx, sectionPos.minBlockY() + ly,
                                    sectionPos.minBlockZ() + lz)).isAir() ? 1 : 0));
                    case 2 -> {
                        final int b0 = vptBitsBuf.get(quad * 6) & 0xFF;
                        out = (b0 != 0xFF && (b0 & 1) != 0)
                                ? (byte) (0x80 | (region.getBlockState(
                                        probe.set(sectionPos.minBlockX() + lx, sectionPos.minBlockY() + ly,
                                                sectionPos.minBlockZ() + lz)).isAir() ? 1 : 0))
                                : (byte) 0xFF;
                    }
                    case 3 -> out = (byte) (0x80 | (vptFoliageAt(region, probe,
                            sectionPos.minBlockX(), sectionPos.minBlockY(), sectionPos.minBlockZ(),
                            lx, ly, lz) ? 2 : 0));
                    case 4 -> {
                        final int b2 = vptBitsBuf.get(quad * 6 + 2) & 0xFF;
                        out = (b2 != 0xFF && (b2 & 2) != 0)
                                ? (byte) 0xFF
                                : (byte) (0x80 | (vptFoliageAt(region, probe,
                                        sectionPos.minBlockX(), sectionPos.minBlockY(), sectionPos.minBlockZ(),
                                        lx, ly, lz) ? 2 : 0));
                    }
                    case 5 -> out = (byte) (0x80 | (region.getBlockState(
                            probe.set(sectionPos.minBlockX() + lx, sectionPos.minBlockY() + ly,
                                    sectionPos.minBlockZ() + lz)).canOcclude() ? 4 : 0));
                    case 6 -> {
                        final int b4 = vptBitsBuf.get(quad * 6 + 4) & 0xFF;
                        out = (b4 != 0xFF && (b4 & 4) != 0)
                                ? (byte) (0x80 | (region.getBlockState(
                                        probe.set(sectionPos.minBlockX() + lx, sectionPos.minBlockY() + ly,
                                                sectionPos.minBlockZ() + lz)).canOcclude() ? 4 : 0))
                                : (byte) 0xFF;
                    }
                    default -> out = 0;
                }
                vptBitsBuf.put(out);
            }
        }
        vptPlanBuf.position(0);
        vptBitsBuf.position(0);

        final int ret = RustBridge.vptBuild(pbuf, vertexBuffer, vptPlanBuf, vptBitsBuf,
                red, green, blue, count);
        if (ret < 0) {
            return false;
        }
        if (ret != 0) {
            scratch.vptAny = true;
        }
        return true;
    }

    /** 生产语义：一次 getBlockState，同时判 LEAVES/FLOWERS 两个 tag。 */
    private static boolean vptFoliageAt(
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            BlockPos.MutableBlockPos pos, int minX, int minY, int minZ,
            int lx, int ly, int lz) {
        pos.set(minX + lx, minY + ly, minZ + lz);
        final BlockState state = region.getBlockState(pos);
        return state.is(net.minecraft.tags.BlockTags.LEAVES)
                || state.is(net.minecraft.tags.BlockTags.FLOWERS);
    }

    // 2026-11-22 批3：打标覆盖面扩展——原只有 LEAVES/FLOWERS 标签；草/作物/
    // 藤/甘蔗/树苗/浆果丛按类判定补上（摇摆的主视觉是大片草与作物）。
    // Block 级缓存：方块种类有限，computeIfAbsent 每块只算一次。
    private static final java.util.concurrent.ConcurrentHashMap<Block, Boolean>
            FOLIAGE_BLOCK_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean isFoliageOwnerState(
            net.minecraft.world.level.block.state.BlockState state) {
        return FOLIAGE_BLOCK_CACHE.computeIfAbsent(state.getBlock(), block -> {
            if (state.is(net.minecraft.tags.BlockTags.LEAVES) ||
                    state.is(net.minecraft.tags.BlockTags.FLOWERS) ||
                    state.is(net.minecraft.tags.BlockTags.SAPLINGS) ||
                    state.is(net.minecraft.tags.BlockTags.CROPS)) {
                return true;
            }
            return block instanceof net.minecraft.world.level.block.BushBlock
                    || block instanceof net.minecraft.world.level.block.CropBlock
                    || block instanceof net.minecraft.world.level.block.SaplingBlock
                    || block instanceof net.minecraft.world.level.block.VineBlock
                    || block instanceof net.minecraft.world.level.block.SugarCaneBlock;
        });
    }

    private static void accumulateVptAlbedoAndTagRainPuddles(
            SectionPos sectionPos,
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            ByteBuffer vertexBuffer,
            int vertexCount,
            int stride,
            int[] red,
            int[] green,
            int[] blue,
            int[] count,
            boolean cutoutLayer,
            SectionScratch scratch
    ) {
        if (region == null || vertexBuffer == null || !vertexBuffer.isDirect()
                || stride != 28 || vertexCount <= 0 || (vertexCount % 4) != 0) {
            return;
        }

        final com.mojang.blaze3d.platform.NativeImage albedoAtlas =
                PBRAtlasStorage.globalVptAlbedoAtlas;
        final boolean doAlbedo = albedoAtlas != null;
        final int atlasWidth = doAlbedo ? albedoAtlas.getWidth() : 0;
        final int atlasHeight = doAlbedo ? albedoAtlas.getHeight() : 0;
        final long atlasPixels = doAlbedo ? albedoAtlas.getPointer() : 0L;

        final ByteBuffer vertices = vertexBuffer.duplicate().order(ByteOrder.nativeOrder());
        final int minX = sectionPos.minBlockX();
        final int minY = sectionPos.minBlockY();
        final int minZ = sectionPos.minBlockZ();
        final BlockPos.MutableBlockPos position = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos owner = new BlockPos.MutableBlockPos();

        for (int quad = 0; quad < vertexCount / 4; ++quad) {
            if (cutoutLayer && isGlassFamilyMarker(vertices.get((quad * 4) * stride + 27) & 0xFF)) {
                continue;
            }
            float centerX = 0.0f, centerY = 0.0f, centerZ = 0.0f;
            float centerU = 0.0f, centerV = 0.0f;
            float x0 = 0.0f, y0 = 0.0f, z0 = 0.0f;
            float x1 = 0.0f, y1 = 0.0f, z1 = 0.0f;
            float x2 = 0.0f, y2 = 0.0f, z2 = 0.0f;
            float x3 = 0.0f, y3 = 0.0f, z3 = 0.0f;

            for (int v = 0; v < 4; ++v) {
                int base = (quad * 4 + v) * stride;
                float x = vertices.getFloat(base);
                float y = vertices.getFloat(base + 4);
                float z = vertices.getFloat(base + 8);
                if (v == 0) { x0 = x; y0 = y; z0 = z; }
                else if (v == 1) { x1 = x; y1 = y; z1 = z; }
                else if (v == 2) { x2 = x; y2 = y; z2 = z; }
                else { x3 = x; y3 = y; z3 = z; }
                centerX += x;
                centerY += y;
                centerZ += z;
                centerU += vertices.getFloat(base + 16);
                centerV += vertices.getFloat(base + 20);
            }

            centerX *= 0.25f;
            centerY *= 0.25f;
            centerZ *= 0.25f;
            centerU *= 0.25f;
            centerV *= 0.25f;

            if (doAlbedo) {
                float edge1X = x1 - x0, edge1Y = y1 - y0, edge1Z = z1 - z0;
                float edge2X = x2 - x0, edge2Y = y2 - y0, edge2Z = z2 - z0;
                float normalX = edge1Y * edge2Z - edge1Z * edge2Y;
                float normalY = edge1Z * edge2X - edge1X * edge2Z;
                float normalZ = edge1X * edge2Y - edge1Y * edge2X;
                float normalLength = (float) Math.sqrt(normalX * normalX +
                        normalY * normalY + normalZ * normalZ);
                if (normalLength > 1.0e-6f) {
                    normalX /= normalLength;
                    normalY /= normalLength;
                    normalZ /= normalLength;

                    int localX = (int) Math.floor(centerX - normalX * 0.01f);
                    int localY = (int) Math.floor(centerY - normalY * 0.01f);
                    int localZ = (int) Math.floor(centerZ - normalZ * 0.01f);
                    boolean probeInBounds =
                            localX >= 0 && localX < 16 && localY >= 0 &&
                            localY < 16 && localZ >= 0 && localZ < 16;
                    if (probeInBounds) {
                        position.set(minX + localX, minY + localY, minZ + localZ);
                        if (region.getBlockState(position).isAir()) {
                            localX = (int) Math.floor(centerX + normalX * 0.01f);
                            localY = (int) Math.floor(centerY + normalY * 0.01f);
                            localZ = (int) Math.floor(centerZ + normalZ * 0.01f);
                            probeInBounds =
                                    localX >= 0 && localX < 16 && localY >= 0 &&
                                    localY < 16 && localZ >= 0 && localZ < 16;
                            if (probeInBounds) {
                                position.set(minX + localX, minY + localY, minZ + localZ);
                                probeInBounds = !region.getBlockState(position).isAir();
                            }
                        }
                    }

                    if (probeInBounds) {
                        int atlasX = Math.max(0, Math.min(atlasWidth - 1,
                                (int) Math.floor(centerU * atlasWidth)));
                        int atlasY = Math.max(0, Math.min(atlasHeight - 1,
                                (int) Math.floor(centerV * atlasHeight)));
                        long pixel = atlasPixels
                                + (((long) atlasY * atlasWidth + atlasX) * 4L);

                        int index = localX + 16 * (localZ + 16 * localY);
                        red[index] += MemoryUtil.memGetByte(pixel) & 0xFF;
                        green[index] += MemoryUtil.memGetByte(pixel + 1L) & 0xFF;
                        blue[index] += MemoryUtil.memGetByte(pixel + 2L) & 0xFF;
                        ++count[index];
                        scratch.vptAny = true;
                    }
                }
            }

            if (cutoutLayer) {
                float fnx = (y1 - y0) * (z2 - z0) - (z1 - z0) * (y2 - y0);
                float fny = (z1 - z0) * (x2 - x0) - (x1 - x0) * (z2 - z0);
                float fnz = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0);
                float fnLen = (float) Math.sqrt(fnx * fnx + fny * fny + fnz * fnz);
                if (fnLen > 1.0e-6f) {
                    fnx /= fnLen; fny /= fnLen; fnz /= fnLen;
                    boolean foliageOwner = false;
                    position.set(
                            minX + (int) Math.floor(centerX - fnx * 0.02f),
                            minY + (int) Math.floor(centerY - fny * 0.02f),
                            minZ + (int) Math.floor(centerZ - fnz * 0.02f)
                    );
                    net.minecraft.world.level.block.state.BlockState ownerState =
                            region.getBlockState(position);
                    foliageOwner = isFoliageOwnerState(ownerState);
                    if (!foliageOwner) {
                        position.set(
                                minX + (int) Math.floor(centerX),
                                minY + (int) Math.floor(centerY),
                                minZ + (int) Math.floor(centerZ)
                        );
                        ownerState = region.getBlockState(position);
                        foliageOwner = isFoliageOwnerState(ownerState);
                    }
                    if (foliageOwner) {
                        final byte foliageMarker = ownerState.is(net.minecraft.tags.BlockTags.LEAVES)
                                ? (byte) RT_MARKER_LEAVES
                                : (byte) RT_MARKER_FOLIAGE;
                        for (int v = 0; v < 4; ++v) {
                            vertices.put((quad * 4 + v) * stride + 27, foliageMarker);
                        }
                    }
                }
            }
            final float spanX = quadSpan(x0, x1, x2, x3);
            final float spanY = quadSpan(y0, y1, y2, y3);
            final float spanZ = quadSpan(z0, z1, z2, z3);
            final float collapseEpsilon = 1.0e-4f;
            final boolean flatX = spanX <= collapseEpsilon;
            final boolean flatY = spanY <= collapseEpsilon;
            final boolean flatZ = spanZ <= collapseEpsilon;

            if ((flatX ? 1 : 0) + (flatY ? 1 : 0) + (flatZ ? 1 : 0) != 1) {
                continue;
            }

            final boolean ownerResolved;

            if (flatY) {
                owner.set(
                        minX + (int)Math.floor(centerX),
                        minY + (int)Math.floor(centerY - 0.01f),
                        minZ + (int)Math.floor(centerZ)
                );

                ownerResolved = region.getBlockState(owner).canOcclude();
            } else {
                final float sideX = flatX ? 1.0f : 0.0f;
                final float sideZ = flatZ ? 1.0f : 0.0f;

                owner.set(
                        minX + (int)Math.floor(centerX - sideX * 0.01f),
                        minY + (int)Math.floor(centerY),
                        minZ + (int)Math.floor(centerZ - sideZ * 0.01f)
                );

                boolean resolved = region.getBlockState(owner).canOcclude();

                if (!resolved) {
                    owner.set(
                            minX + (int)Math.floor(centerX + sideX * 0.01f),
                            minY + (int)Math.floor(centerY),
                            minZ + (int)Math.floor(centerZ + sideZ * 0.01f)
                    );

                    resolved = region.getBlockState(owner).canOcclude();
                }

                ownerResolved = resolved;
            }

            if (!ownerResolved) {
                continue;
            }

            for (int vertex = 0; vertex < 4; ++vertex) {
                vertices.put((quad * 4 + vertex) * stride + 27, (byte)23);
            }
        }
    }

    // 2026-11-04（#1）：取本段的 BitStorage 与调色板。
    // 任何一步不成立都返回 null（不抛异常），调用点据此跳过快路径。
    private static BitStorage rtx$paletteStorage(
            PalettedContainer<BlockState> palette, int paletteSize) {
        if (!VOXEL_PALETTE_WORDS
                || palette == null
                || paletteSize <= 1
                || paletteSize > 1024) {
            return null;
        }

        try {
            // 2026-11-04：改为反射取 Data（@Accessor 无法匹配私有嵌套类型，
            // 见 PalettedContainerAccessor 顶部的说明）。
            final PalettedContainerStorageAccessor data =
                    PalettedContainerAccessor.data(palette);
            if (data == null) {
                return null;
            }

            final BitStorage storage = data.orion$storage();

            // 0 bit = ZeroBitStorage = 整段同一个 id，交给 #2 的单值快填。
            if (storage == null || storage.getBits() == 0) {
                return null;
            }

            return storage;
        } catch (Throwable notApplied) {
            return null;
        }
    }

    // 2026-11-04（#1）：按调色板 id 预计算，再按下标展开 4096 个体素。
    // 返回 false 表示这次没处理（调用点回退到逐格循环）。
    // counters = { emissiveVoxels, maxEmission, glassBlocks }。
    private static boolean rtx$fillVoxelsFromPalette(
            PalettedContainer<BlockState> palette,
            int paletteSize,
            BitStorage storage,
            int[] vptRed,
            int[] vptGreen,
            int[] vptBlue,
            int[] vptCount,
            ByteBuffer voxelBuffer,
            SectionScratch scratch,
            int[] counters) {
        final BlockState[] stateById = scratch.stateById;
        final int[] wordById = scratch.wordById;
        final int[] emissionById = scratch.emissionById;
        final int[] glassById = scratch.glassById;
        final int[] countById = scratch.countById;
        final boolean[] stainedById = scratch.stainedById;
        final int[] cursor = scratch.paletteCursor;

        if (paletteSize > stateById.length) {
            return false;
        }

        // forEachInPalette 就是 0..palette.getSize()-1 顺序（PalettedContainer:283），
        // 与 storage 里的 id 一一对应。
        cursor[0] = 0;
        palette.forEachInPalette(state -> {
            final int slot = cursor[0]++;
            if (slot < stateById.length) {
                stateById[slot] = state;
            }
        });

        java.util.Arrays.fill(countById, 0, paletteSize, 0);

        for (int id = 0; id < paletteSize; ++id) {
            final BlockState state = stateById[id];
            if (state == null) {
                return false;
            }

            final int emission = Math.max(0, Math.min(15, state.getLightEmission()));
            final int glassMarker = getTrackedGlassMarker(state);

            // 复用 #2 的单值布局函数：它给出的就是"无 VPT 颜色贡献"时的完整字。
            wordById[id] = rtx$singleStateVoxelWord(state, emission, glassMarker);
            emissionById[id] = emission;
            glassById[id] = glassMarker;
            stainedById[id] = glassMarker >= 3 && glassMarker <= 18;
        }

        final int voxelCount = SECTION_EDGE * SECTION_EDGE * SECTION_EDGE;

        for (int voxel = 0; voxel < voxelCount; ++voxel) {
            final int id = storage.get(voxel);
            ++countById[id];

            int word = wordById[id];

            // 染色玻璃固定用染料色（与循环体一致）；其余才叠加 VPT 颜色。
            if (!stainedById[id]) {
                final int contribution = vptCount[voxel];
                if (contribution != 0) {
                    final int denominator = contribution * 255;
                    final int bias = contribution * 127;
                    word |= (Math.min(31, (vptRed[voxel] * 31 + bias) / denominator) << 11)
                            | (Math.min(31, (vptGreen[voxel] * 31 + bias) / denominator) << 16)
                            | (Math.min(31, (vptBlue[voxel] * 31 + bias) / denominator) << 21);
                }
            }

            voxelBuffer.putInt(word);
        }

        for (int id = 0; id < paletteSize; ++id) {
            final int count = countById[id];
            if (count == 0) {
                continue;
            }
            if (emissionById[id] > 0) {
                counters[0] += count;
            }
            if (glassById[id] >= 2) {
                counters[2] += count;
            }
            if (emissionById[id] > counters[1]) {
                counters[1] = emissionById[id];
            }
        }

        return true;
    }

    // 2026-11-04（#2）：整段同值时的体素字。
    //
    // 必须与 uploadSectionVoxelLight 的循环体逐位一致 —— 唯一差别是 VPT 颜色项：
    // 循环体里 r5/g5/b5 来自 (vptRed*31 + vptCount*127)/(vptCount*255)，而调用本函数
    // 的前提是 vptCount 全为 0，此时那三项都退化成 0（染色玻璃除外，颜色固定）。
    // 若将来改了循环体的位布局，这里必须一起改。
    private static int rtx$singleStateVoxelWord(
            BlockState state, int emissionClamped, int glassMarker) {
        final int voxelClass;
        int partialTransmission = 0;

        if (glassMarker >= 2) {
            voxelClass = VLI_VOXEL_TRANSLUCENT;
        } else if (state.canOcclude()) {
            if (state.isSolidRender()) {
                voxelClass = VLI_VOXEL_OPAQUE;
            } else {
                final int fillPermille = occlusionFillPermille(state);
                if (fillPermille <= 0) {
                    voxelClass = VLI_VOXEL_TRANSLUCENT;
                } else if (fillPermille >= 1000) {
                    voxelClass = VLI_VOXEL_OPAQUE;
                } else {
                    voxelClass = VLI_VOXEL_PARTIAL;
                    partialTransmission = Math.max(
                            1,
                            Math.min(
                                    VLI_PARTIAL_MAX,
                                    (VLI_PARTIAL_MAX * (1000 - fillPermille) + 500) / 1000
                            )
                    );
                }
            }
        } else {
            voxelClass = VLI_VOXEL_TRANSLUCENT;
        }

        final boolean stainedGlass = glassMarker >= 3 && glassMarker <= 18;

        int r5 = 0;
        int g5 = 0;
        int b5 = 0;

        if (stainedGlass) {
            final int rgb = net.minecraft.world.item.DyeColor
                    .byId(glassMarker - 3)
                    .getFireworkColor();
            r5 = (((rgb >> 16) & 0xFF) * 31 + 127) / 255;
            g5 = (((rgb >> 8) & 0xFF) * 31 + 127) / 255;
            b5 = ((rgb & 0xFF) * 31 + 127) / 255;
        }

        final int typeCode = emissionClamped > 0
                ? classifyLocalLightType(state)
                : 0;

        return voxelClass
                | (emissionClamped << 2)
                | (typeCode << 6)
                | (r5 << 11)
                | (g5 << 16)
                | (b5 << 21)
                | (stainedGlass ? VLI_STAINED_GLASS_BIT : 0)
                | (partialTransmission << VLI_PARTIAL_SHIFT);
    }

    private static int uploadSectionVoxelLight(
            SectionPos sectionPos,
            net.minecraft.client.renderer.chunk.RenderSectionRegion region,
            int[] vptRed,
            int[] vptGreen,
            int[] vptBlue,
            int[] vptCount,
            SectionScratch scratch
    ) {
        if (region == null) {
            return 0;
        }

        ByteBuffer voxelBuffer = scratch.voxelBuffer;
        voxelBuffer.clear();

        final int minX = sectionPos.minBlockX();
        final int minY = sectionPos.minBlockY();
        final int minZ = sectionPos.minBlockZ();

        BlockPos.MutableBlockPos pos =
                new BlockPos.MutableBlockPos();

        int emissiveVoxelCount = 0;
        int maxEmission = 0;
        int trackedGlassBlocks = 0;

        final PaletteProbe probe = scratch.paletteProbe;
        final SectionCopy sectionCopy = sectionCopyAt(sectionPos, region);
        final PalettedContainer<BlockState> palette = sectionCopy == null
                ? null
                : ((SectionCopyAccessor) sectionCopy).getSectionPalette();
        final boolean paletteKnown = sectionCopy != null;
        final boolean emptyChunk = paletteKnown && palette == null;

        int paletteSize = 0;
        boolean singleAir = false;
        if (palette != null) {
            probe.reset();
            palette.forEachInPalette(probe);
            paletteSize = probe.count;
            singleAir = paletteSize == 1 && probe.first != null && probe.first.isAir();
        }
        final boolean allAir = emptyChunk || singleAir;

        if (PALETTE_DIAG) {
            PD_SECTIONS.incrementAndGet();
            if (scratch.vptAny) {
                PD_VPT_ANY.incrementAndGet();
            }
            if (!paletteKnown) {
                PD_NO_SNAPSHOT.incrementAndGet();
            } else if (emptyChunk) {
                PD_NO_PALETTE.incrementAndGet();
            } else {
                PD_PALETTE_ENTRIES.addAndGet(paletteSize);
                PD_PALETTE_MAX.accumulateAndGet(paletteSize, Math::max);
                if (singleAir) {
                    PD_AIR_ONLY.incrementAndGet();
                } else if (paletteSize == 1) {
                    PD_SINGLE_NONAIR.incrementAndGet();
                    if (!scratch.vptAny) {
                        PD_SINGLE_NONAIR_CLEAN.incrementAndGet();
                    }
                }
                if (palette.maybeHas(state -> getTrackedGlassMarker(state) >= 2)) {
                    PD_HAS_GLASS.incrementAndGet();
                }
                if (palette.maybeHas(state -> state.getLightEmission() > 0)) {
                    PD_HAS_EMISSIVE.incrementAndGet();
                }
                if (palette.maybeHas(state -> state.canOcclude() && !state.isSolidRender())) {
                    PD_HAS_PARTIAL.incrementAndGet();
                }
            }
        }

        // 2026-11-04（#1）：拿本段调色板容器的位存储。
        // 拿到就用"按 id 预计算 + 线性下标展开"的快路径；拿不到返回 null，
        // 整条快路径跳过，行为与 #2/#3 之后完全一致。
        final BitStorage sectionStorage = rtx$paletteStorage(palette, paletteSize);

        int scanEdge = (SECTION_FAST_FILL && allAir) ? 0 : SECTION_EDGE;
        if (scanEdge == 0) {
            MemoryUtil.memSet(MemoryUtil.memAddress(voxelBuffer, 0), 0, SECTION_VOXEL_BYTES);
        } else if (VOXEL_SINGLE_FILL
                && paletteSize == 1
                && !scratch.vptAny
                && probe.first != null
                && !probe.first.isAir()) {
            // 2026-11-04（#2）：整段同值快填。
            //
            // 条件：本段只有一个调色板表项（整段同一种方块），且本段没有任何 VPT
            // 颜色贡献（clearVoxelAccumulators 在每个 section 开始时把 vptAny 清 0，
            // 所以 vptAny==false ⇒ 4096 个 vptCount 全是 0 ⇒ 逐体素的 r5/g5/b5
            // 恒为 0）。此时 4096 个体素字完全相同，三重循环可以整体跳过。
            // 地下实心段、整段水、整段石头都属于这一类。
            //
            // 把 scanEdge 置 0（而不是复制一份循环体）是让下面那段**未改动**的
            // 三重循环自然空转，把"两处逻辑必须同步"的风险降到零。
            final BlockState onlyState = probe.first;
            final int onlyEmission =
                    Math.max(0, Math.min(15, onlyState.getLightEmission()));
            final int onlyGlassMarker = getTrackedGlassMarker(onlyState);

            if (onlyGlassMarker >= 2) {
                trackedGlassBlocks += SECTION_VOXEL_COUNT;
            }
            if (onlyEmission > 0) {
                emissiveVoxelCount += SECTION_VOXEL_COUNT;
                maxEmission = Math.max(maxEmission, onlyEmission);
            }

            final int onlyWord = rtx$singleStateVoxelWord(
                    onlyState, onlyEmission, onlyGlassMarker);

            for (int voxel = 0; voxel < SECTION_VOXEL_COUNT; ++voxel) {
                voxelBuffer.putInt(onlyWord);
            }

            scanEdge = 0;
        } else if (VOXEL_PALETTE_WORDS
                && sectionStorage != null
                && palette != null
                && paletteSize > 1) {
            // 2026-11-04（#1）：整段按下标展开。
            // 每个调色板表项只分类一次，4096 次循环里只剩
            //   storage.get(i) + 查表 + （有 VPT 时）颜色混合 + putInt
            final int[] voxelCounters = scratch.voxelCounters;
            voxelCounters[0] = 0;
            voxelCounters[1] = 0;
            voxelCounters[2] = 0;

            if (rtx$fillVoxelsFromPalette(
                    palette,
                    paletteSize,
                    sectionStorage,
                    vptRed,
                    vptGreen,
                    vptBlue,
                    vptCount,
                    voxelBuffer,
                    scratch,
                    voxelCounters)) {
                emissiveVoxelCount += voxelCounters[0];
                maxEmission = Math.max(maxEmission, voxelCounters[1]);
                trackedGlassBlocks += voxelCounters[2];
                scanEdge = 0;
            }
        }

        final long scTLoop = System.nanoTime();
        try {
            for (int localY = 0; localY < scanEdge; ++localY) {
                final int worldY =
                        minY + localY;

                for (int localZ = 0; localZ < scanEdge; ++localZ) {
                    final int worldZ =
                            minZ + localZ;

                    for (int localX = 0; localX < scanEdge; ++localX) {
                        final int worldX =
                                minX + localX;

                        // 2026-11-04（#3）：直接读本段的 PalettedContainer，绕开
                        // RenderSectionRegion / SectionCopy 的三层包装。
                        //
                        // 原路径（MC 26.3 反编译源码，见 .tmp/mcsrc）：
                        //   region.getBlockState(pos)              RenderSectionRegion:36
                        //     -> blockToSectionCoord ×3 + sections[index(..)]
                        //     -> SectionCopy.getBlockState(pos)    SectionCopy:47
                        //        （debug 分支 + try/catch + x&15,y&15,z&15）
                        //     -> PalettedContainer.get(x,y,z)      PalettedContainer:136
                        //        -> strategy.getIndex + palette.valueFor(storage.get(id))
                        // 4096 个方块每个都要重做这些坐标换算与 section 定位，而本段
                        // 自己的 palette 就在上面（sectionCopyAt 已经取到）。
                        //
                        // 快路径只在 palette 已知且非空时启用 —— 此时"本段"就是缓存
                        // 的那一个 section，坐标用 localX/localY/localZ 等价于原来的
                        // x&15/y&15/z&15。其余情况（空段、快照缺失）仍走原路径。
                        //
                        // ⚠ 已知差异：DebugWorld（y=60 屏障 / y=70 调试图案）在
                        // SectionCopy 里有合成分支，本快路径会读到真实方块。RT 路径
                        // 不用于调试世界；需要时 ORION_VOXEL_DIRECT_SECTION=0 关掉。
                        final BlockState blockState =
                                palette != null && VOXEL_DIRECT_SECTION
                                        ? palette.get(localX, localY, localZ)
                                        : region.getBlockState(
                                                pos.set(worldX, worldY, worldZ)
                                        );

                        if (blockState.isAir()) {
                            voxelBuffer.putInt(0);
                            continue;
                        }

                        final int emission =
                                blockState.getLightEmission();

                        final int glassMarker = getTrackedGlassMarker(blockState);
                        if (glassMarker >= 2) {
                            ++trackedGlassBlocks;
                        }
                        final int voxelClass;
                        int partialTransmission = 0;

                        if (blockState.isAir()) {
                            voxelClass = VLI_VOXEL_EMPTY;
                        } else if (glassMarker >= 2) {
                            voxelClass = VLI_VOXEL_TRANSLUCENT;
                        } else if (blockState.canOcclude()) {
                            if (blockState.isSolidRender()) {
                                voxelClass = VLI_VOXEL_OPAQUE;
                            } else {
                                final int fillPermille =
                                        occlusionFillPermille(blockState);
                                if (fillPermille <= 0) {
                                    voxelClass = VLI_VOXEL_TRANSLUCENT;
                                } else if (fillPermille >= 1000) {
                                    voxelClass = VLI_VOXEL_OPAQUE;
                                } else {
                                    voxelClass = VLI_VOXEL_PARTIAL;
                                    partialTransmission = Math.max(
                                            1,
                                            Math.min(
                                                    VLI_PARTIAL_MAX,
                                                    (VLI_PARTIAL_MAX *
                                                            (1000 - fillPermille) +
                                                            500) / 1000
                                            )
                                    );
                                }
                            }
                        } else {
                            voxelClass = VLI_VOXEL_TRANSLUCENT;
                        }

                        final int emissionClamped =
                                Math.max(0, Math.min(15, emission));

                        if (emissionClamped > 0) {
                            ++emissiveVoxelCount;
                            maxEmission = Math.max(maxEmission, emissionClamped);
                        }

                        final int typeCode =
                                emissionClamped > 0
                                        ? classifyLocalLightType(blockState)
                                        : 0;

                        final int voxelIndex =
                                localX + SECTION_EDGE * (
                                        localZ + SECTION_EDGE * localY
                                );

                        int r5 = vptCount[voxelIndex] == 0
                                ? 0
                                : Math.min(31, (vptRed[voxelIndex] * 31 +
                                vptCount[voxelIndex] * 127) /
                                (vptCount[voxelIndex] * 255));
                        int g5 = vptCount[voxelIndex] == 0
                                ? 0
                                : Math.min(31, (vptGreen[voxelIndex] * 31 +
                                vptCount[voxelIndex] * 127) /
                                (vptCount[voxelIndex] * 255));
                        int b5 = vptCount[voxelIndex] == 0
                                ? 0
                                : Math.min(31, (vptBlue[voxelIndex] * 31 +
                                vptCount[voxelIndex] * 127) /
                                (vptCount[voxelIndex] * 255));

                        final boolean stainedGlass =
                                glassMarker >= 3 && glassMarker <= 18;
                        if (stainedGlass) {
                            final int rgb = net.minecraft.world.item.DyeColor
                                    .byId(glassMarker - 3)
                                    .getFireworkColor();
                            r5 = (((rgb >> 16) & 0xFF) * 31 + 127) / 255;
                            g5 = (((rgb >> 8) & 0xFF) * 31 + 127) / 255;
                            b5 = ((rgb & 0xFF) * 31 + 127) / 255;
                        }

                        final int voxelWord =
                                voxelClass |
                                        (emissionClamped << 2) |
                                        (typeCode << 6) |
                                        (r5 << 11) |
                                        (g5 << 16) |
                                        (b5 << 21) |
                                        (stainedGlass ? VLI_STAINED_GLASS_BIT : 0) |
                                        (partialTransmission << VLI_PARTIAL_SHIFT);

                        voxelBuffer.putInt(voxelWord);

                    }
                }
            }

            SC_VOXEL_LOOP_NANOS.addAndGet(System.nanoTime() - scTLoop);

            final long scTVoxelJni = System.nanoTime();
            try {
                NativeVulkan.uploadVoxelLightSection(
                        sectionPos.x(),
                        sectionPos.y(),
                        sectionPos.z(),
                        MemoryUtil.memAddress(voxelBuffer, 0),
                        SECTION_VOXEL_BYTES
                );
            } catch (Throwable t) {
                t.printStackTrace();
            }
            SC_VOXEL_JNI_NANOS.addAndGet(System.nanoTime() - scTVoxelJni);

            if (DEBUG && emissiveVoxelCount > 0) {
                System.out.println(
                        "[VPT EMISSION]"
                                + " section=("
                                + sectionPos.x()
                                + ","
                                + sectionPos.y()
                                + ","
                                + sectionPos.z()
                                + ")"
                                + " emissiveVoxels="
                                + emissiveVoxelCount
                                + " maxEmission="
                                + maxEmission
                );
            }

        } finally {
            voxelBuffer.clear();
        }

        return trackedGlassBlocks;
    }

    private static final class SectionScratch {
        final int[] vptRed = new int[SECTION_VOXEL_COUNT];
        final int[] vptGreen = new int[SECTION_VOXEL_COUNT];
        final int[] vptBlue = new int[SECTION_VOXEL_COUNT];
        final int[] vptCount = new int[SECTION_VOXEL_COUNT];
        final ByteBuffer voxelBuffer = MemoryUtil.memAlloc(SECTION_VOXEL_BYTES)
                .order(ByteOrder.nativeOrder());
        final PaletteProbe paletteProbe = new PaletteProbe();
        boolean vptAny;

        // 2026-11-04（#1）：按调色板 id 的预计算表（上界 1024，超过就放弃快路径）。
        final BlockState[] stateById = new BlockState[1024];
        final int[] wordById = new int[1024];
        final int[] emissionById = new int[1024];
        final int[] glassById = new int[1024];
        final int[] countById = new int[1024];
        final boolean[] stainedById = new boolean[1024];
        final int[] paletteCursor = new int[1];
        final int[] voxelCounters = new int[3];

        void clearVoxelAccumulators() {
            java.util.Arrays.fill(vptRed, 0);
            java.util.Arrays.fill(vptGreen, 0);
            java.util.Arrays.fill(vptBlue, 0);
            java.util.Arrays.fill(vptCount, 0);
            vptAny = false;
        }
    }

}
