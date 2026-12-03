package com.example.client.mixin;

import com.mojang.blaze3d.vertex.QuadInstance;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.IdentityHashMap;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;


@Mixin(BlockModelLighter.class)
public class BlockModelLighterMixin {

    @Unique
    private static final boolean RTX_DEBUG =
            Boolean.getBoolean("rtx.debug");

    @Unique
    private static final boolean STRIP_VANILLA_RASTER_SHADE = true;

    /**
     * 门探针开关：{@code -Dorion.doorProbe=1}。
     *
     * <p>用途：确认“门上半格整体偏暗”到底是<b>网格里烘的四个顶点光照值</b>造成的，
     * 还是后续 RT 侧引入的。门的上下两半是两个不同方块、走同一条 {@code prepareQuad*}
     * 路径，所以只要把两者在写入 {@code QuadInstance} 时的 lightCoords 打出来对比，
     * 一眼就能定责。每秒最多一行，且只打印玩家 5 格内的门。</p>
     */
    @Unique
    private static final boolean DOOR_PROBE =
            Boolean.getBoolean("orion.doorProbe")
                    || "1".equals(System.getProperty("orion.doorProbe"));

    @Unique
    private static long vulkan$doorProbeLastNs;

    @Unique
    private static void vulkan$probeDoor(
            final BlockState state,
            final BlockPos pos,
            final QuadInstance outputInstance
    ) {
        if (!DOOR_PROBE
                || !(state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock)) {
            return;
        }
        final long now = System.nanoTime();
        if (now - vulkan$doorProbeLastNs < 1_000_000_000L) {
            return;
        }
        final var player = net.minecraft.client.Minecraft.getInstance().player;
        if (player == null
                || player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 36.0) {
            return;
        }
        vulkan$doorProbeLastNs = now;
        final StringBuilder line = new StringBuilder("[RTX-DOOR] pos=").append(pos)
                .append(" half=").append(state.getValue(net.minecraft.world.level.block.DoorBlock.HALF))
                .append(" facing=").append(state.getValue(net.minecraft.world.level.block.DoorBlock.FACING));
        for (int vertex = 0; vertex < 4; ++vertex) {
            final int light = outputInstance.getLightCoords(vertex);
            line.append(" v").append(vertex)
                    .append("(sky=").append(light >> 16 & 0xFFFF)
                    .append(",block=").append(light & 0xFFFF)
                    .append(",color=").append(Integer.toHexString(outputInstance.getColor(vertex)))
                    .append(')');
        }
        System.out.println(line);
    }

    @Unique
    private static final IdentityHashMap<Block, Integer> STAINED_PANE_MARKERS =
            vulkan$createStainedPaneMarkers();

    @Unique
    private static IdentityHashMap<Block, Integer> vulkan$createStainedPaneMarkers() {
        IdentityHashMap<Block, Integer> markers = new IdentityHashMap<>(32);
        for (DyeColor dye : DyeColor.values()) {
            markers.put(Blocks.STAINED_GLASS_PANE.pick(dye), 3 + dye.getId());
        }
        return markers;
    }

    @Unique
    private static boolean vulkan$isGlass(
            BlockState state
    ) {
        return vulkan$glassMarker(state) != 0;
    }


    @Unique
    private static int vulkan$glassMarker(
            BlockState state
    ) {
        var block =
                state.getBlock();

        if (block == Blocks.GLASS || block == Blocks.GLASS_PANE) {
            return 2;
        }

        if (block instanceof StainedGlassBlock stainedGlass) {
            final int dyeId =
                    Math.max(
                            0,
                            Math.min(
                                    15,
                                    stainedGlass.getColor().getId()
                            )
                    );

            return 3 + dyeId;
        }

        final Integer paneMarker = STAINED_PANE_MARKERS.get(block);
        if (paneMarker != null) {
            return paneMarker;
        }

        return 0;
    }


    @Unique
    private static void vulkan$tagGlass(
            BlockState state,
            QuadInstance outputInstance
    ) {
        if (!vulkan$isGlass(state)) {
            return;
        }

        final int marker =
                vulkan$glassMarker(
                        state
                );

        if (marker == 0) {
            return;
        }


        if (RTX_DEBUG) {
            System.out.println(
                    "[T1-1B GLASS PROBE]"
                            + " block="
                            + state.getBlock()
                            + " marker="
                            + marker
            );
        }


        for (int vertex = 0; vertex < 4; ++vertex) {
            int lightCoords =
                    outputInstance.getLightCoords(
                            vertex
                    );


            outputInstance.setLightCoords(
                    vertex,
                    (lightCoords & 0x00FFFFFF) |
                            (marker << 24)
            );
        }
    }


    @Inject(
            method = "prepareQuadAmbientOcclusion",
            at = @At("RETURN")
    )
    private void vulkan$tagGlassAO(
            BlockAndTintGetter level,
            BlockState state,
            BlockPos pos,
            BakedQuad quad,
            QuadInstance outputInstance,
            CallbackInfo ci
    ) {
        vulkan$probeDoor(state, pos, outputInstance);
        if (STRIP_VANILLA_RASTER_SHADE) {
            outputInstance.setColor(-1);
        }
        vulkan$tagGlass(
                state,
                outputInstance
        );
    }


    @Inject(
            method = "prepareQuadFlat",
            at = @At("RETURN")
    )
    private void vulkan$tagGlassFlat(
            BlockAndTintGetter level,
            BlockState state,
            BlockPos pos,
            int lightCoords,
            BakedQuad quad,
            QuadInstance outputInstance,
            CallbackInfo ci
    ) {
        vulkan$probeDoor(state, pos, outputInstance);
        if (STRIP_VANILLA_RASTER_SHADE) {
            outputInstance.setColor(-1);
        }
        vulkan$tagGlass(
                state,
                outputInstance
        );
    }
}