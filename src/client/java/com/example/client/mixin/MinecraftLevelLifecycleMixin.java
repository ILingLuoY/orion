package com.example.client.mixin;

import com.example.client.EntityRtCapture;
import com.example.client.compat.FarFieldGate;
import com.example.client.compat.dh.DhBridge;
import com.example.client.lod.OrionLodManager;
import com.example.client.access.SectionUploadDedup;
import com.example.vulkan.NativeVulkan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 换世界时释放上一个存档留在原生侧的光追几何。
 *
 * <p>原生侧的 {@code g_chunkMeshes} 是 RT 几何的唯一权威来源：每个条目都会
 * 得到一个 Section BLAS 和一条 TLAS 实例，所以残留条目会同时出现在画面和
 * 光线求交里 —— 表现为"上一个存档的地形投影"：碰不到（原版碰撞与大世界状态
 * 早已切走）、却又参与光追。</p>
 *
 * <p>清除必须挂在 {@code Minecraft.setLevel} 的 HEAD，而不是渲染路径上：
 * 这个入口只在 ClientPacketListener 的登录 / 重生里被调用，此刻新世界的
 * ClientLevel 刚构造完、还没有任何 Section 进入编译，所以清掉的只可能是旧
 * 世界的残留。若改在 GameRenderer.extract 里按 ready 翻转检测，新世界已经
 * 编译并上传的 Section 会被一起抹掉，而原版不会再把它们标脏重编译，留下
 * 永久空洞。</p>
 *
 * <p>Section 的上传点只有 SectionCompiler.compile 一处，换世界后每个 Section
 * 都会重新编译上传，因此清空不需要任何配套的重建请求。</p>
 */
@Mixin(Minecraft.class)
public class MinecraftLevelLifecycleMixin {

    @Inject(
            method = "setLevel",
            at = @At("HEAD")
    )
    private void rtx$releasePreviousWorldGeometry(
            ClientLevel newLevel,
            CallbackInfo ci
    ) {
        Minecraft minecraft = Minecraft.getInstance();

        if (minecraft.level == newLevel) {
            return;
        }

        if (!NativeVulkan.isLoaded()) {
            return;
        }

        NativeVulkan.clearWorldGeometry();
        EntityRtCapture.invalidateTextureCache();
        // 原生侧的贴图绑定表是在之后的帧首异步清空的（Frame.cpp 的
        // g_worldResetPendingDescriptorSync），且清完会把 dirty 置 false。这里挂一个
        // 足够长的重发布窗口，保证至少有一次 publish 落在清空之后，否则 Java 侧会以为
        // 贴图仍然有效 ⇒ 玩家/手持物/粒子贴图整片错乱且不自愈。
        EntityRtCapture.armTextureRepublish(40);
        SectionUploadDedup.invalidateAll();

        DhBridge.reset();
        OrionLodManager.reset();

        FarFieldGate.onLodHardReset();
    }
}
