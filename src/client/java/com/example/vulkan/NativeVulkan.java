package com.example.vulkan;

import org.lwjgl.vulkan.VK;
import com.example.client.config.RTXSettingsConfig;
import net.minecraft.client.Minecraft;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.stream.Stream;



public final class NativeVulkan {
    public static native void updateCamera(
            float[] viewInvArray,
            float[] projInvArray,
            int frameCount,
            float cameraNear,
            float cameraFar,
            float cameraFov,
            float overworldTimePhase,
            float rainLevel,
            float thunderLevel,
            float dimensionCode,
            float playerX,
            float playerY,
            float playerZ,
            float playerVelocityX,
            float playerVelocityY,
            float playerVelocityZ,
            float playerInWater,
            float waterSurfaceY,
            float cameraInWater
    );

    /**
     * 2026-10-17 实体交互波（掉落物/船）：一次性脉冲入队。(x, z) 是世界坐标，
     * strength 带符号（正 = 入水挤压、负 = 离水回填）。C++ 侧 FIFO（≤64 条），
     * 30 Hz 模拟 tick 时逐条消费进波场高度步。
     *
     * <p>2026-11-21 追加 {@code radius}：尾迹 stamp 沿路径逐个携带自己的波源
     * 半径（格）；≤ 0 = 旧档（按入水/离水沿取固定半径 1.0/1.8）。</p>
     */
    public static native void queueWaterImpulse(
            float x, float z, float strength, float radius);

    /**
     * 2026-10-17 实体交互波（船）：每帧整批替换持续移动波源列表。
     * {@code data} 每条船 5 个 float（x, z, vx, vz, 幅值倍率），{@code count} ≤ 8。
     */
    public static native void updateWaterBoats(float[] data, int count);

    /**
     * 2026-11-21 水体掩码：玩家周围 {@code extent}×{@code extent} 块（现役 48），
     * 行主序（v=z, u=x），水面 Y 平面上逐块取流体：水 = 255、陆地 = 0。
     * {@code (originX, originZ)} 为窗口块对齐原点；sim 用它做岸线反射与
     * 旱地波源门控。
     */
    public static native void updateWaterSimMask(
            byte[] mask, int extent, float originX, float originZ);

    /**
     * 2026-11-21 群系水色：{@code (r, g, b)} 为玩家所在群系的 vanilla 水染色
     *（0..1），经 UBO 死车道 waterSimImpulse 进着色端，按海洋参照归一调制
     * 吸收/散射；{@code valid=false} 时着色端回落海洋参照（逐位旧档）。
     */
    public static native void updateWaterBiomeTint(
            float r, float g, float b, boolean valid);

    /**
     * 2026-10-29：多带一份 **sprite 矩形表**。
     *
     * <p>{@code spriteRects} 是每 4 个 int 一组 {@code (x, y, w, h)}，描述每个 sprite 在
     * 图集里的像素矩形；{@code spriteRectCount} 是组数。</p>
     *
     * <p>用途：native 侧生成 mip 时**按 sprite 矩形独立降采样**，而不是对整张图集做
     * box。整图 box 会让双线性足迹在方块边界处跨进邻居 sprite，mip 越深渗色越宽
     * （mip4 时约 16 个原 texel ≈ 1/8 个方格），表现就是"方块与方块之间的分界线"。
     * 传空数组 / 0 组时 native 退回原来的整图 blit 行为（逐位同旧档）。</p>
     */
    public static native void uploadPBRAtlases(
            long normalPointer,
            long specularPointer,
            int width,
            int height,
            int[] spriteRects,
            int spriteRectCount
    );

    public static native void beginEntityFrameAt(float captureX, float captureY, float captureZ);

    /**
     * 2026-10-09 运动矢量（DLSS-RR）：{@code motionPointer} 是**可选**的位移通道，
     * 每顶点 3 个 float（{@code prev − cur}，<b>相机相对</b>坐标 —— 见 native 侧
     * {@code SectionGeometrySplit::entityMotion} 的方向约定；closest-hit 补 Δcam
     * 之后才是世界位移，所以 <b>Java 不要自己补相机</b>）。
     *
     * <p>2026-10-17 起实体层传的是<b>逐顶点</b>位姿增量展开成的位移（含整体旋转，
     * 不只根平移）；粒子层按粒子逐个上报。{@code 0} 表示"这一批没有位移"：native
     * 会把该段的位移补 0（而不是沿用上一帧的旧值）。</p>
     */
    public static native void uploadEntityBatch(int textureSlot, long vertexPointer, int vertexCount, int vertexStride, long motionPointer);
    public static native void endEntityFrame();
    public static native void updateEntityTexture(int textureSlot, long imageView, long sampler);

    /**
     * 2026-10-09 实体 LabPBR（`_n`/`_s`）：与 {@link #updateEntityTexture} 同槽、
     * 同批推送，区别只是一次带两张贴图的句柄。
     *
     * <p>{@code 0} 表示"这一槽没有该贴图"：native 侧会把它绑回中性 1×1 兜底
     * （normal = (0,0,0,1)、specular = (0,0,0,1)），于是着色器的内容判据自动判成
     * "无贴图"、回落类别值。所以<b>槽被复用</b>时必须显式推 0，不能"什么都不推"。</p>
     */
    public static native void updateEntityPbrTexture(
            int textureSlot,
            long normalView, long normalSampler,
            long specularView, long specularSampler
    );
    public static native void beginParticleFrame();
    /** 同 {@link #uploadEntityBatch} 的 {@code motionPointer} 约定。 */
    public static native void uploadParticleBatch(long vertexPointer, int vertexCount, int vertexStride, long motionPointer);
    public static native void endParticleFrame();

    /**
     * 2026-10-07 动态光源（移动光源）：每帧上报 ≤32 条光源记录，走 RT 描述符集的
     * binding 61（STORAGE_BUFFER，头部自带条数，所以不需要新的 CameraUBO 车道）。
     *
     * <p>记录格式 32 字节：{@code float worldX, worldY, worldZ, emission} +
     * {@code int typeCode, pad, pad, pad}；{@code emission} 是 0..15 的方块光照等级，
     * 颜色由 {@code typeCode} 走既有调色板（{@code vliDecodeEmitterColor}）。</p>
     *
     * <p>{@code recordCount = 0} 表示本帧没有移动光源；内容逐字节没变时 native 侧
     * 整段跳过上传。</p>
     */
    public static native void uploadDynamicLights(long recordPointer, int recordCount, float intensity);
    public static native void updateParticleTexture(int textureSlot, long imageView, long sampler);
    public static native void updateRainStreakTexture(long imageView, long sampler);
    public static native void updateStarMapTexture(long imageView, long sampler);
    public static native void updateEndSkyAtlasTexture(long imageView, long sampler);
    /**
     * 2026-10-06 极光强度 [0,1]。由主持端按玩家所处生物群系（寒冷 / 雪地 / 云杉
     * 针叶林）算出后推来，写进 CameraUBO.auroraParams.x。夜间 / 雨雪 / 维度的
     * 门控在 rt_test.rmiss 里，这里只给强度。
     */
    public static native boolean setAuroraStrength(float value);
    /**
     * 2026-10-10 极光亮度倍率 [0,3]。叠加在生物群系强度之上，写进
     * CameraUBO.auroraParams.y（evaluateAurora 里 `x * y`）。0 = 关，1 = 现网观感。
     */
    public static native boolean setAuroraBrightness(float value);
    /**
     * 2026-10-10 极光流动速度倍率 [0,4]。写进 CameraUBO.auroraParams.z（帘幕时间步
     * 的乘数）。0 = 凝固，1 = 现网观感。
     */
    public static native boolean setAuroraFlowSpeed(float value);
    /**
     * 2026-11-02 屏幕空间降级链：SSPT 射程，单位区块 [0,12]。
     * 写进 CameraUBO.ssHybridParams.x（0 = 关，宿主不建图/不建管线/不 dispatch）。
     * 消费方 cpp/shaders/ss_hybrid.comp：屏幕空间路径追踪替换该半径内的间接光项。
     */
    public static native boolean setSSPTRange(float chunks);
    /**
     * 2026-11-02 屏幕空间降级链：SSR 射程上限，单位区块 [0,64]，0 = 关。
     * 写进 CameraUBO.ssHybridParams.y。硬性约束：只有"RT 镜面命中距离 > 12 区块
     * （192 格）或未命中"的像素才会被 SSR 接手，1..11 会在 native/Java 两侧都被
     * 抬到 12（判据本身在 ss_hybrid.comp 里逐像素成立）。
     */
    public static native boolean setSSRRange(float chunks);
    /**
     * 2026-11-03 RT 光泽射线总开关，写进 CameraUBO.ssHybridParams.z。
     * false = rgen 整段跳过 GGX 反射射线，镜面交给 SSR（>12 区块）/ SSPT（射程内）
     * ⇒ 省下一条逐像素反射射线；代价是屏幕外/射程外的镜面只剩环境底。
     * 出厂 true（旧行为）。
     */
    public static native boolean setRTGlossyEnabled(boolean enabled);
    /**
     * 2026-11-15「性能模式」：SSR 的区块下限，写进 CameraUBO.ssHybridParams.w。
     * 0 ⇒ 着色器回落到 12（旧行为）；8 ⇒ 8 区块以外的镜面交给 SSR，
     * 6~8 区块由 SSPT 负责（配合 setSSPTRange(8)）。
     */
    public static native boolean setSsHybridFloor(float chunks);
    /**
     * 2026-11-15「性能模式」总开关：写 CameraUBO.perfBandParams.z。
     * 打开后 ss_hybrid 按「相机到表面」的距离分档（≤6 RT / 6~8 SSPT / >8 SSR），
     * rgen 的漫反射弹射次数也按距离分档（≤4 用设定值，4~6 只 1 弹）。
     */
    public static native boolean setPerformanceMode(boolean enabled);
    public static native boolean uploadVoxyLodAtlas(byte[] pixels, int size, int mipLevels);

    public static native void updateAtlas(long imageView, long sampler, int colorVkFormat);
    public static long pendingInstanceHandle = 0L;

    /**
     * Distant Horizons 远场纹理句柄（color / depth / blockRatioAtlas）。
     *
     * <p>三个句柄取自 DH 自己的 Blaze3D 纹理包装，与我们的 RT 共用同一个 VkDevice
     * （DH 在 MC 26.3 上走 renderpearl 的 VULKAN 后端）。{@code dhDevice} 是 DH 纹理
     * 自己记录的 {@code VkDevice}，C++ 侧只做<b>纯指针比较</b>——不产生任何 Vulkan
     * 调用，所以即便句柄无效也不会影响驱动。</p>
     *
     * @return 这套句柄是否与我们的设备同源、可以直接用于 descriptor。
     *         返回 false 时不要指望 C++ 会用它们（细节见 run/rt_debug.log 的 {@code [DH TEX]} 行）。
     */
    public static native boolean publishDhTextures(
            long colorImage, long colorView, long colorSampler,
            long depthImage, long depthView, long depthSampler,
            long atlasImage, long atlasView, long atlasSampler,
            long dhDevice, int width, int height);

    /**
     * 只推 DH 的 {@code blockRatioAtlas} 句柄（远场顶点纹理采样用，rchit binding 49）。
     *
     * <p>与 {@link #publishDhTextures} 分开的理由：那个要求 color/depth 成套，而
     * color/depth 只在 DH 自己渲染时才创建。我们把 {@code rendererMode} 留在
     * {@code DISABLED}（几何已被我们接管进 TLAS），它们永远不会出现；atlas 则由 Java
     * 侧主动调 {@code BlazeBlockTextureAtlas.uploadPendingTiles()} 建出来
     * （见 {@code DhTextureHandles}），只能单独推。</p>
     *
     * @return 这张 atlas 是否与我们的设备同源、可以直接绑进 binding 49。
     */
    public static native boolean publishDhBlockRatioAtlas(
            long atlasImage, long atlasView, long atlasSampler,
            long dhDevice);

    /**
     * DH stage B：每帧推入 DH 的逆 MVP 与远场阶段开关（24 个 float，布局见 C++）。
     *
     * <p>纯状态拷贝：C++ 侧只写自己的全局变量，下一帧由 {@code updateCamera}
     * 填进 CameraUBO，<b>不产生任何 Vulkan 调用</b>。全零矩阵 = "失效"信号
     * （换世界时由 {@code DhFarFieldGeometry.invalidate()} 发出），远场随即回落到
     * stage-1 的直通。</p>
     *
     * @return 载荷是否被接受（长度、全零矩阵与 native 是否加载都会影响它）。
     */
    public static native boolean updateDhFarField(
            float[] payload);

    public static native boolean setPOMDepth(
            float value
    );

    public static native float getPOMDepth();

    /**
     * 2026-10-18 视差高度场采样（设置界面按钮）。
     *
     * <p>{@code false = 平滑}（双线性高度场，默认 / 现状）；{@code true = 锐利}
     * （单纹素 texelFetch）。只影响不透明地形 POM 的高度场采样，不动位移 / 深度 /
     * 自阴影。纯状态拷贝：C++ 只写全局变量，下一帧 {@code updateCamera} 填进
     * CameraUBO.pomParams.x，不产生任何 Vulkan 调用。</p>
     */
    public static native boolean setPOMSharp(
            boolean sharp
    );

    public static native boolean getPOMSharp();

    /**
     * 2026-10-25 近场 GI 采样率：0 = 全速 / 1 = 半速 / 2 = 四分之一。
     *
     * <p>跳过的是 GI **信号**（独立随机位 + 权重补偿的无偏时间估计量），像素仍然
     * 每帧全写 ⇒ 不引入几何锯齿。代价是 GI 方差随档位放大（半速约 1.4×、
     * 四分之一约 2× 幅度），由 DLSS-RR 的时间累积抹平。会话内生效，不写配置。
     */
    public static native boolean setGiNearRate(
            int level
    );

    public static native int getGiNearRate();

    /**
     * 2026-10-25 光泽反射按粗糙度降速：roughness ≥ 0.30 半速、≥ 0.65 四分之一，
     * 光滑面保持全速。与距离级合成同一个级别，权重只乘一次。
     */
    public static native boolean setGlossyRoughLod(
            boolean enabled
    );

    public static native boolean getGlossyRoughLod();

    /**
     * 2026-10-22 UE 风格体积云的八项参数（设置界面滑条）。
     *
     * <p>索引与 CameraUBO 的 {@code ueCloudA}（偏移 1536）/ {@code ueCloudB}
     * （偏移 1552）的两组 lane 严格一致：</p>
     * <pre>
     *   0 msOctaves          多重散射 octaves，1..3（UE 文档建议游戏只用 1）
     *   1 msContribution     每阶能量权重 0..1
     *   2 msOcclusion        每阶消光衰减 0.05..1
     *   3 luminanceScale     Cloud Scattering Luminance Scale（octave 能量补偿）
     *   4 groundContribution 地面反照照亮云底 0..1
     *   5 cloudAO            云遮挡天空光强度 0..4
     *   6 atmosphereDensity  逐采样大气透射率强度 0..2（0 = 关）
     *   7 weatherScaleMul    weather map 频率倍率 0..4
     * </pre>
     *
     * <p>纯状态拷贝：C++ 只写全局变量，下一帧 {@code updateCamera} 填进
     * CameraUBO，不产生任何 Vulkan 调用。</p>
     */
    public static native boolean setUeCloudParam(
            int index,
            float value
    );

    public static native float getUeCloudParam(
            int index
    );

    /**
     * 2026-10-19 树叶次表面散射（设置界面按钮）。
     *
     * <p>{@code false = 太阳背光}（旧档，只有太阳直射到叶面背面时触发）；
     * {@code true = 真次表面散射}（叶面背半球一条透射射线，miss 时按天空辐亮度
     * 加透射光，不依赖太阳直射）。纯状态拷贝：C++ 只写全局变量，下一帧
     * {@code updateCamera} 填进 CameraUBO.sssParams.x，不产生任何 Vulkan 调用。</p>
     */
    public static native boolean setSSSMode(
            boolean trueSubsurface
    );

    public static native boolean getSSSMode();

    /**
     * 本地光距离系数（设置界面滑块的 0.25 ~ 2.00，1.0 = 标准）。
     *
     * <p>语义在 2026-10-31 从"最远距离（格）"改成**整体系数**：每个光源方块在
     * {@code cpp/shaders/local_light_profile.glsl} 里有各自的基础传播距离
     * （火把 11 格、荧石 18 格、岩浆 26 格…），这里只统一缩放，乘积在着色器里
     * 仍被 30 格封顶。纯状态拷贝，不产生 Vulkan 调用。</p>
     */
    public static native boolean setLocalLightMaxDistance(
            float value
    );

    public static native float getLocalLightMaxDistance();

    /**
     * 本地光源照射强度（设置界面滑块）。
     *
     * <p>纯状态拷贝：C++ 侧只写自己的全局变量，下一帧由 {@code updateCamera}
     * 填进 {@code CameraUBO.historyPadding1}，<b>不产生任何 Vulkan 调用</b>。</p>
     *
     * <p>0.0 = 关掉本地光源，1.0 = 出厂观感（着色器里的
     * {@code LOCAL_LIGHT_ENERGY_SCALE}），上限 4.0。</p>
     *
     * @return 取值是否被接受（非有限值或越界会被拒绝）。
     */
    public static native boolean setLocalLightIntensity(
            float value
    );

    public static native float getLocalLightIntensity();

    public static native boolean setSunVisualSettings(
            float diskLuminance,
            float angularDiameterDegrees
    );

    public static native boolean setPhysicalAtmosphereSettings(
            float rayleighScale,
            float mieDensityScale,
            float mieAnisotropy,
            float ozoneScale,
            float multiScatterScale,
            float aerialPerspectiveScale,
            float nightAirglowScale,
            float rainSkyDimScale,
            float starIntensity
    );

    public static native boolean setPowderStrength(
            float value
    );

    /**
     * 2026-11-16 月光两旋钮（车道 = CameraUBO.moonParams.x / .y）。
     *
     * @param lightFloor  月光能量地板 0..1：新月夜 = 满月的这一比例
     *                    （0 = 纯物理，月亮落到地平线下就只剩环境光）
     * @param daylightDim 白天月亮亮度 0..1：占夜间基准的比例（1 = 不压暗）
     */
    public static native boolean setMoonSettings(
            float lightFloor,
            float daylightDim
    );

    /**
     * 2026-11-16 雾外观两旋钮（车道 = CameraUBO.fogMoodParams.x / .y）。
     *
     * @param shape     雾形态强度 0..2：0 = 主体积雾回到均匀灰膜旧档，
     *                  1 = 出厂（120 格尺度的大团块厚薄不均）
     * @param dawnBoost 晨雾峰值倍率 1..3：1 = 不增强，1.75 = 出厂
     */
    public static native boolean setFogMoodSettings(
            float shape,
            float dawnBoost
    );

    /** 相位上限过渡 [0,1]：0 = 旧视觉钳制 1.05，1 = 双瓣 HG 自然峰值 2.52（默认）。 */
    public static native boolean setCloudSunForwardScattering(
            float value
    );

    /** 批次1-A：夕阳云体红化 [0,1]（cloudParams6.y）。0 = 关（逐位旧档）。 */
    public static native boolean setCloudSunReddening(
            float value
    );

    /** 批次2-T2b：云顶随云量 Möbius 拉伸 [0,1]（cloudParams6.z）。0 = 关。 */
    public static native boolean setCloudTopStretch(
            float value
    );

    /** 2026-10-18：云缘细节尺度 [0.1,12]（cloudParams6.w，×8 → cfg.detailScale）。 */
    public static native boolean setCloudDetileStrength(
            float value
    );

    /** 2026-10-18：云型 [0,1]（cloudParams5.x）。0=层云 0.5=层积云 1=积云。 */
    public static native boolean setCloudType(
            float value
    );

    /**
     * 2026-11-07：回读云型。native 的 setCloudType 会把旧出厂值 0.35 迁移成 0.8
     * （JniSettings.cpp），界面据此回写存档，避免"存档存 0.35、实际跑 0.8"。
     */
    public static native float getCloudType();

    /** 2026-10-18：云缘侵蚀幅度 [0,2]（cloudParams5.y，1.0 = 出厂标定）。 */
    public static native boolean setCloudErosionScale(
            float value
    );

    /** 2026-10-18：天气图尺度 [2000,60000] 格（cloudParams1.y，3D 低频周期）。 */
    public static native boolean setCloudWeatherScale(
            float value
    );

    public static native float getCloudWeatherScale();

    /** 2026-10-19：逆光银边强度 [0,1]（cloudParams2.z）。出厂 0.08。 */
    public static native boolean setCloudSilver(
            float value
    );

    public static native float getCloudSilver();

    /** 2026-10-18：云视距 [2000,200000] 格（cloudParams1.z）。 */
    public static native boolean setCloudViewDistance(
            float value
    );

    public static native float getCloudViewDistance();


    /** S2：云 march 分辨率下限 = 输出分辨率 × percent%（0 = 关 = 旧行为）。 */
    public static native boolean setCloudResFloorPercent(
            int percent
    );

    public static native int getCloudResFloorPercent();

    /** 远云脱离 RR 水平距离（格 = 米，0 = 全部进 RR）。 */
    public static native boolean setCloudFarBandSplitDistance(
            float distance
    );

    public static native float getCloudFarBandSplitDistance();

    /** 云与体积雾物理联动强度（0 = 关，1 = 默认，2 = 强）。 */
    public static native boolean setCloudFogCoupling(
            float value
    );

    public static native float getCloudFogCoupling();

    /** 神经体积雾多散射强度（0 = 旧近似，1 = 物理默认，1.5 = 增强）。 */
    public static native boolean setFogNeuralMsStrength(
            float value
    );

    public static native float getFogNeuralMsStrength();

    /** 卷云冰晶 22° 日晕 / 幻日强度（0 = 关，1 = 默认，2 = 增强）。 */
    public static native boolean setCirrusHaloStrength(
            float value
    );

    public static native float getCirrusHaloStrength();

    /** 云底雨幡强度（0 = 关，1 = 默认，2 = 强）。 */
    public static native boolean setCloudVirgaStrength(float value);
    public static native float getCloudVirgaStrength();

    /** 高空火烧云顶底色差（0 = 关，1 = 默认，2 = 强）。 */
    public static native boolean setCloudAlpenglowContrast(float value);
    public static native float getCloudAlpenglowContrast();

    /** 体积云飘移速度倍率（0 = 静止，1 = 默认，3 = 3倍）。 */
    public static native boolean setCloudDriftSpeedMul(float value);
    public static native float getCloudDriftSpeedMul();

    /** 体积云垂直翻涌演化速度（0 = 静止，1 = 默认，3 = 3倍）。 */
    public static native boolean setCloudConvectionSpeed(float value);
    public static native float getCloudConvectionSpeed();

    /** 高空卷云形态混合（0 = 纯丝状，0.35 = 默认混合，1 = 鱼鳞卷积云）。 */
    public static native boolean setCirrusMorphMix(float value);
    public static native float getCirrusMorphMix();

    /** 云分帧渲染模式：0 = 全像素(原画) / 1 = 1/2棋盘 / 2 = 1/4四帧(最快)。 */
    public static native boolean setCloudTemporalMode(
            int mode
    );

    public static native int getCloudTemporalMode();

    public static native boolean setCloudClusterBreakup(float value);

    public static native boolean setCloudOnlineResidual(float value);


    /** GI 循环俄罗斯轮盘：1 = 开（出厂，省 −7.8ms 整帧）/ 0 = 旧档。 */
    public static native boolean setGiRoulette(
            int enabled
    );

    public static native int getGiRoulette();


    /** 直接光模式：0 = 传统 RIS（出厂）/ 1 = RTXDI 式时域 reservoir。 */
    public static native boolean setDirectLightMode(
            int mode
    );

    public static native int getDirectLightMode();

    /**
     * 2026-10-28 间接光模式：0 = GI（出厂）/ 1 = SHaRC。
     * ⚠ SHaRC 的缓冲与 RT 管线在 initDeviceHandlesNative() 里创建，
     * 所以本调用必须发生在它**之前**（见 initDeviceHandles 的 SER/AE 那一批），
     * 运行期改值只会写原子量，需重启客户端才真正生效。
     */
    public static native boolean setIndirectMode(
            int mode
    );

    public static native int getIndirectMode();

    /** 稀疏渲染采样率 %：0 = 关（出厂）/ 100 = 全采样（白噪声逐像素抽签）。 */
    public static native boolean setSparseRatePercent(
            int percent
    );

    public static native int getSparseRatePercent();

    /** 非活跃像素仍更新直接光 reservoir（官方 enableRtxdiReuseForInactivePixels）。 */
    public static native boolean setRtdiReuseInactive(
            int enabled
    );

    /**
     * 2026-10-09 运动矢量（DLSS-RR）**调试视图**：0 = 关（出厂）/ 1 = 幅值热图 /
     * 2 = 有向色。
     *
     * <p>走 CameraUBO.perfAblationStage 的**保留 lane .y**（与 giRoulette 走
     * rtSampleParams.y 同一做法），native 侧只存一个原子量 ⇒ <b>切换下一帧即生效</b>，
     * 不重建任何资源、不需要重启，也不需要重编着色器。</p>
     *
     * <p>判读（详见 rt_test.rgen 的 rtMotionDebugColor）：模式 1 下静态世界与天空
     * 必须是<b>纯黑</b>；出现整屏灰就说明有相机成分漏进了 MV。</p>
     */
    public static native boolean setMotionDebugView(int mode);

    public static native int getMotionDebugView();

    /**
     * 2026-10-09 运动矢量**总开关**：0 = 关 / 1 = 开（出厂）。
     *
     * <p>关掉时 rgen 会把 MV 图**写 0**（不是"不写"）⇒ 与接 MV 之前逐位一致。
     * 它有两个用途：出问题时立即退路；以及把"画面异常是否来自 MV"一刀切开
     * （关掉后异常消失 ⇒ 就是 MV；还在 ⇒ 与 MV 无关）。</p>
     *
     * <p>同样走 CameraUBO.perfAblationStage 的保留 lane（.z），切换下一帧生效。</p>
     */
    public static native boolean setMotionVectorsEnabled(int enabled);

    public static native int getMotionVectorsEnabled();

    public static native int setMotionVectorScaleMode(int mode);

    public static native int getMotionVectorScaleMode();

    /** 太阳透射 march 的远距简化距离（格）：超过即只用 1 步；0 = 关 = 固定 6 步。 */
    public static native boolean setSunMarchFarDistance(
            int blocks
    );

    public static native int getSunMarchFarDistance();

    /** S3：远段步长加密 [1,4]。1 = 旧档（逐位不变）；越大外层步长越细。 */
    public static native boolean setCloudFarStepDensity(
            float value
    );

    public static native float getCloudFarStepDensity();

    /** 批次2：步进旋钮（cloudMarchParams）。见 CloudMarchSettings.toParamArray()。 */
    public static native boolean setCloudMarchParams(float[] params);

    /**
     * 2026-10-03 远淡出是否跟随 RR 档位。
     *
     * <p>地平线那条掠射带（弦长可达 200+ km）同时被两件事打薄：云的 march 渲染
     * 分辨率 = RR 档位反查出的 renderWidth/Height（超高性能档实测 707x376 @
     * 2120x1200），以及该带自身的步长量化。项目原本的收口手段就是远淡出
     * （{@code cloudFarFadeDistance}，出厂 80 km），所以开着时按上采样倍率收短：
     * 倍率 &ge; 2（性能 / 超高性能）时 淡出距离 / 倍率；平衡/质量/DLAA 不动。</p>
     *
     * <p>关掉 = 逐字节回到"淡出与档位无关"的旧行为。</p>
     */
    public static native boolean setCloudFadeFollowsRrMode(boolean enabled);

    public static native boolean getCloudFadeFollowsRrMode();

    /** 批次3：水体观感四件套（waterParams）。见 WaterParamsSettings.toParamArray()。 */
    public static native boolean setWaterParams(float[] params);

    public static native boolean setCloudSettings(
            boolean enabled,
            float bottom,
            float thickness,
            float coverage,
            float density,
            float detailStrength,
            float windSpeed,
            float evolution,
            int quality,
            float size,
            float distribution,
            float baseFeather,
            float sunlightStrength
    );
    

    public static native boolean setCloudHpParams(float[] params);

    /** 读回原生侧当前生效的 28 项（调试 / UI 同步用），长度不足 28 返回 false。 */
    public static native boolean getCloudHpParams(float[] out);

    public static native boolean setCloudMsParams(float[] params);

    /**
 * 平面云：9 个分量一次下发
     * （启用 / 高度偏移 / 尺度 / 速度 / 密度 / 覆盖率 / 八度数 / 淡出距离 / 亮度）。
     * 见 RTXSettingsConfig.PlaneCloudSettings.toParamArray() 与
     * CameraUBO.highCloudParams（偏移 944）。
     */
    public static native boolean setPlaneCloudParams(float[] params);

    /**
     * 参考重构（2026-10-02）：phi_fwd 四件套（边界受光置信度 / MSBuildScale /
     * Compress / CONE_RATIO）。见 RTXSettingsConfig.CloudPhiSettings.toParamArray()。
     */
    public static native boolean setCloudPhiParams(float[] params);

    /**
     * 参考重构（2026-10-02）：云底软化 + 两级步进阈值。**密度场共享** ⇒ 视图、
     * 云影、反射、光柱四个消费者同源。见
     * RTXSettingsConfig.CloudShapeSettings.toParamArray()。
     */
    public static native boolean setCloudShapeParams(float[] params);

    /**
     * 参考重构（2026-10-02）：物理月光项（强度 / 月相 = 被照亮比例）。见
     * RTXSettingsConfig.CloudMoonSettings.toParamArray()。
     */
    public static native boolean setCloudMoonParams(float[] params);

    /**
     * 第四阶段（2026-10-02）：细节/形状旋钮（细节尺度 / 细节对比 / 廓形曲线）。
     * 密度场共享 ⇒ 视图、云影、反射、光柱同源。见
     * RTXSettingsConfig.CloudShape2Settings.toParamArray()。
     */
    public static native boolean setCloudShape2Params(float[] params);

    /**
     * 参考重构（2026-10-02）**#2 环境光接天空**：天顶/地面环境倍率、朝阳侧暖环境
     * 强度、天光色相跟随（0 = 固定冷蓝 = 旧档）。见
     * RTXSettingsConfig.CloudAmbientSettings.toParamArray()。
     */
    public static native boolean setCloudAmbientParams(float[] params);

    /**
     * 2026-10-15 云地面反射与显式视觉回退参数：
     * x = 均匀水平地面 Lambert 反照率，y = 地面反射近似强度，
     * z = 非物理自阴影残光回退，w = 非物理相位地板回退。
     * 反照只覆盖均匀水平地面受直射日光的近似，不包含地形遮挡或场景级环境积分；
     * 两种回退默认均为 0（关闭）。见 RTXSettingsConfig.CloudPhysicsSettings.toParamArray()。
     */
    public static native boolean setCloudPhysicsParams(float[] params);

    /**
     * **#6 散射染色 + MS 级联三参数**：染色强度 / 级数(1..3) / 衰减率 / 偏心率。
     * 见 RTXSettingsConfig.CloudMs2Settings.toParamArray()。
     */
    public static native boolean setCloudMs2Params(float[] params);

    /**
     * **#3 剖面云型**（Cu/Tcu/Cb 三段插值 + 云型随区域幅度）。**密度场共享** ⇒
     * 视图、云影、反射、光柱同源。见
     * RTXSettingsConfig.CloudProfileSettings.toParamArray()。
     */
    public static native boolean setCloudProfileParams(float[] params);

    /**
     * **#4 两族侵蚀**（絮状强度 / 边缘宽度 / 下沉量 / 顶部高度）。**密度场共享**，
     * 用形状噪声体此前未使用的 B/A 胞元通道实现，零额外纹理读。见
     * RTXSettingsConfig.CloudDetailSettings.toParamArray()。
     */
    public static native boolean setCloudDetailParams(float[] params);

    /**
 * 2026-10-10 **#5 晨雾 / #6 彩虹 + 闪电**（CameraUBO.
     * fogExtrasParams，偏移 1376）：动态光源强度 / 地面锚定 / 天空环境项 /
     * 时域抖动。四项出厂 1.0 = 开，0 = 逐位旧档。
     * 见 RTXSettingsConfig.FogExtrasSettings.toParamArray()。
     *
     * 2026-10-23：四个字段的**含义换新**（原来是彩虹/闪电/晨雾/晨雾标高，
     * 那三项自 2026-10-19 体积雾重做后已无着色器消费者）。JNI 符号与数组长度不变。
     */
    public static native boolean setFogExtrasParams(float[] params);

    /**
     * 2026-11-04：贴地薄雾四车道（CameraUBO.godRayParams[4..7]）。
     * params = {enabled(0/1), 层厚标尺, 浓度, 距相机淡出半径(格)}。
     * 消费方 volumetric_fog.glsl：层厚 ×6 = e 折叠格数，浓度 ×0.05 = 每格消光。
     */
    public static native boolean setFogGroundMistParams(float[] params);

    /** 云隙光三件套：[enabled, 强度(云层光学厚度倍率), 缝宽偏置]。 */
    public static native boolean setCloudGapParams(float[] params);

    /** 雨波纹：[大小倍率(0.25~4), 明显度(0~3)]。水面与地面水洼共用。 */
    public static native boolean setRainRippleParams(float[] params);

    /** 雾光学：[涡流强度(0~2), 红权重, 绿权重, 蓝权重(0.5~1.5)]。 */
    public static native boolean setFogOpticsParams(float[] params);

    /**
 * 2026-10-10 **#3 天光自遮挡 / #4 时域速度抑制**
     * （CameraUBO.cloudTemporalParams，偏移 1392）：天光自遮挡强度 / 步数 /
     * 时域速度抑制强度 / 保留。三项出厂 0 = 关（逐位旧档）。见
     * RTXSettingsConfig.CloudTemporalSettings.toParamArray()。
     */
    public static native boolean setCloudTemporalParams(float[] params);

    /**
     * 2026-10-10 借鉴 **#1 云后空气透视 / #2 地面遮挡衰减**
     * （CameraUBO.cloudAerialParams，偏移 1408）：云层大气透视强度 /
     * 地面大气透视强度 / 地面大气透视遮挡衰减 / 保留。三项出厂 0 = 关（逐位旧档）。
     * 见 RTXSettingsConfig.CloudAerialSettings.toParamArray()。
     */
    public static native boolean setCloudAerialParams(float[] params);

    /** Cloud storm darkness, in-cloud lightning intensity, sunset warmth, weather coupling. */
    public static native boolean setCloudSkyHueParams(float[] params);

    /** Cloud Beer-Powder, silver-lining spread, Catmull-Rom edge sharpness, base erosion. */
    public static native boolean setCloudLight2Params(float[] params);

    /**
     * 2026-10-03 薄层 SSS 四件套（参考 HPWater BSDF 的 thinLayerSSS）：
     * 非线性光程混合 / 散射能量补偿 / 相位各向异性 g / 总强度。
     * 见 RTXSettingsConfig.WaterSssSettings.toParamArray()。
     */
    public static native boolean setWaterSssParams(float[] params);

    /**
     * 2026-10-02 水面波面参考重构（HPWater）—— **波面法线侧**（CameraUBO.
     * waterWaveParams，偏移 1232，rt_test.rchit / rt_test.rgen 读）：
     * 交互场法线标定（1 = 参考 1/(2Δ)）/ 强度倍率 / 波面混合模式（1 = 参考
     * XZ 相加 Y 相乘）。见 RTXSettingsConfig.WaterWaveSettings.toParamArray()。
     * <p>数组**第 5 个**量（2026-10-20 新增）= 反射焦散强度，写进本块原保留 lane w3。
     * 长度 < 5 时该项停在 C++ 出厂值 4.0 ⇒ 旧 jar 配新 DLL 逐位不变。
     */
    public static native boolean setWaterWaveParams(float[] params);

    /**
     * 2026-10-02 水面波面参考重构（HPWater）—— **波动方程侧**（water_sim.comp 的
     * push constant，不占 UBO lane）：海绵层宽度 / 障碍物诺伊曼反射 / 高斯波源 /
     * 阻尼倍率。见 RTXSettingsConfig.WaterSimWaveSettings.toParamArray()。
     */
    public static native boolean setWaterSimWaveParams(float[] params);

    /**
     * 2026-10-03 FFT 频谱海面（Tessendorf/Phillips 谱）：
     * 开关 / 波高倍率(振幅) / 波峰锐化 / 平铺周期(格) / 波浪细节(0 = 关)。
 *（2026-10-17：删风速/风向/涌浪强度三项死设置；
     *   2026-10-19 新增第 5 项「波浪细节」= 细分子层倍率。）
     * 见 RTXSettingsConfig.WaterFftSettings.toParamArray()。
     */
    public static native boolean setWaterFftParams(float[] params);

    /**
     * 2026-11-22 统一风场（CameraUBO.windParams）：[0]=风向角（度），
     * [1]=风强倍率（0..2），[2]=阵风强度（0..1）。见 RTXSettingsConfig.WindSettings。
     * 旧数组语义（少于 3 项）按缺位落默认处理。
     */
    public static native boolean setWindParams(float[] params);

    /**
     * 2026-11-29 显示后处理重写：16 个 lane，**只放后处理旋钮**（TLAS 剔除 / 镜像弹射
     * 走 {@link #setRayTracingCullParams}）。顺序与 C++ Memory.cpp 的 lane 表逐项对应：
     * <pre>
     *  0 tonemapMode(0..6)  1 自动曝光强度  2 对比度  3 饱和度  4 gamma
     *  5 泛光强度           6..8 RGB 增益   9 锐化强度
     * 10 白平衡色温 K       11 白平衡色调   12 HDR 参考白 nits  13 HDR 峰值 nits
     * 14 色域压缩           15 抖动倍率
     * </pre>
     * 缺省 lane = 出厂零影响。所有旋钮最终汇入 PostDisplayUbo（rr_display_post.comp）。
     */
    public static native boolean setPostProcessingParams(float[] params);

    /** Quick and fine-grade contrast: 0 legacy affine, 1 highlight-preserving S. */
    public static native boolean setPostContrastCurve(int mode);

    // Session-only, deliberately absent from RTXSettingsConfig / JSON persistence.
    private static volatile int colorDiagnosticMode;
    private static native boolean setColorDiagnosticModeNative(int mode);

    public static int getColorDiagnosticMode() {
        return colorDiagnosticMode;
    }

    public static boolean setColorDiagnosticMode(int mode) {
        if (mode < 0 || mode > 2 || !isLoaded()
                || !setColorDiagnosticModeNative(mode)) {
            return false;
        }
        colorDiagnosticMode = mode;
        return true;
    }

    /** 光追侧剔除参数：镜像弹射次数（1..8）/ TLAS 剔除距离（0..512）/ 视锥余量（0..256）。 */
    public static native boolean setRayTracingCullParams(
        int mirrorBounceCount, int tlasCullDistance, int tlasFrustumCullMargin);

    /**
     * 2026-10-26 **色彩分级**（设置页「色彩映射与调色」）24 个 lane，顺序与
     * {@link com.example.client.config.RTXSettingsConfig#COLOR_GRADE_LABELS} 一致：
     * 手动曝光 / 黑点 / 白点 / 显示对比 / 对比支点 / Lift RGB / Gamma RGB /
     * Gain RGB / 阴影色相+强度 / 高光色相+强度 / 自然饱和度 / 褪色 /
     * 暗角强度+半径 / 色相旋转 / 绿品红。
     *
     * <p>作用点是 rr_display_post.comp 的分级空间（tonemap → pow(1/gamma) → 显示域 S 曲线 → 饱和度之后）；
     * 全部中性值时着色器整块跳过 ⇒ 没调过的人画面逐位不变。</p>
     *
     * <p>走独立入口而不是塞进 {@code setPostProcessingParams}：那个数组已经到
     * 12 个 lane，再加 24 个会让"改一个旋钮要同时改 C++ / Java / JNI 签名"。</p>
     *
     * @return 长度不是 24、或含非有限值时为 false（native 侧逐项钳制到
     *         RTXSettingsConfig.COLOR_GRADE_RANGES 的同一区间）。
     */
    public static native boolean setColorGradeParams(float[] params);

    /**
     * 2026-10-03 RR guide 设置（rr_guide_relax.comp 的两个职责）。
     *
     * <p>{@code farCloudDistance} = 云的前线命中距离阈值（格 = 米）：像素被云遮挡
     * 且云距离不小于该阈值时，把 RR 的 guide/深度换成"云面"记录（反照率 = 云散射色、
     * roughness = 1、specular = 0、hit distance/深度 = 云距离）。云是在 rgen 之后才
     * 合成进 RR 颜色输入的，guide 却由 rgen 写，所以云像素上 RR 拿到的是云后那个面
     * （通常是天空：深度 0、65504 距离）⇒ 远处云被按"无穷远静态背景"重投影而糊成一团。
     * 0 = 关闭（逐字节回旧档），上限 80000。</p>
     *
     * <p>{@code relaxEnabled} = 跨 delta 的粗糙度定向放宽（2026-10-01 既有功能）。</p>
     *
     * @return 取值是否被接受（非有限值或越界会被拒绝）。
     */
    public static native boolean setRrGuideSettings(
            boolean relaxEnabled,
            float farCloudDistance
    );

    /** 当前生效的远云距离（格；0 = 关闭）。回滚 UI 用。 */
    public static native float getRrFarCloudDistance();

    /**
     * 2026-10-02 **波形本体**（CameraUBO.waterWaveShapeParams，偏移 1248）：
     * 波长倍率 / 主波向（度）/ 涌浪陡度 / 波峰扭曲。作用在共享波场内部 ⇒
     * 可见水面与解析焦散自动同源。见 RTXSettingsConfig.WaterWaveShapeSettings。
     */
    public static native boolean setWaterWaveShapeParams(float[] params);

    /**
     * 2026-10-14 **波面后端**（复用退役的 CameraUBO.waterWaveShapeParams，偏移 1248）：
     * 基波长（格）/ 域扭曲 warp / 波数 / 波长带宽。
     * <p>2026-10-20：可见水面定档 FFT 涌浪、ROUTE C 整体 `#if 0` 后，只有 index 0/2
 * 还有编译端读者；1/3 两项的
     * GUI 入口已按"死设置"移除，但 **wire 仍发 4 个量**，1/3 填 ROUTE C 出厂常数
     * 0.90 / 8.0 ⇒ 将来放开那段 `#if 0` 不会读到 0。
     * <p>方法名与 JNI 符号名**刻意沿用 "Afl"**：改名会让"只换 jar 不换 DLL"（或反之）
     * 在 JNI 解析符号时失败并让整个模组启动即崩。见 RTXSettingsConfig.WaterWaveAflSettings。
     */
    public static native boolean setWaterWaveAflParams(float[] params);

    /**
     * 体积雾（2026-10-19 B 方案）。
     * 完整实现见 cpp/shaders/volumetric_fog.glsl；这里只有落在 cloudParams7/8/9
     * 的 11 个字段：
     *
     * <pre>
     *   density         VFOG_DENSITY_BASE：参考高度处的密度基准
     *   height          VFOG_HEIGHT：双高度带的上界（世界 Y，格）
     *   scaleHeight     VFOG_HEIGHT_2：双高度带的下界（世界 Y，格）
     *   anisotropy      Henyey-Greenstein 的 g（0 = 各向同性）
     *   sunStrength     VFOG_SUNLIGHT_DENSITY：太阳入散射倍率
     *   ambientStrength VFOG_FOG_DENSITY：环境项倍率
     *   maxDistance     雾的最远作用距离（格）
     *   startDistance   近处留白距离（格）
     *   sunSteps        沿太阳方向的密度 march 步数（1..8，不是阴影图取样）
     *   rainBoost       VFOG_RAIN_DENSITY_MUL：雨强对密度的倍率
     * </pre>
     *
     * 旧档的噪声尺度 / 漂移速度 / 细节层数 / 贴地薄雾 / Rayleigh / 彩虹 / 闪电
     * 等字段已随旧实现删除，不要再按那些字段理解本方法。
     */
    public static native boolean setVolumetricFogSettings(
            boolean enabled,
            float density,
            float height,
            float scaleHeight,
            float anisotropy,
            float sunStrength,
            float ambientStrength,
            float maxDistance,
            float startDistance,
            int sunSteps,
            float rainBoost
    );

    /**
     * Rain run-off on vertical faces (the wet film and the droplets running
     * down walls in {@code rt_test.rgen}).  Unlike {@code rainOpacity} and
     * friends, which ParticleRtCapture reads straight out of the config while
     * rebuilding the weather lattice, these have to reach the shader through
     * {@code CameraUBO.rainWallParams}, so this call can fail and the caller
     * must keep the previous values rather than assume they took.
     * <p>
     * The five scale fields are relative to the shader's own constants, so 1.0
     * is the calibrated look; {@code distance} is the one cost control.
     */
    public static native boolean setRainWallSettings(
            boolean enabled,
            float wetness,
            float dripDensity,
            float dripSpeed,
            float dripSize,
            float dripBump,
            float distance
    );

    /**
     * Water style dials (Waterlight turquoise look): wave scale, turquoise
     * tint mix, absorption density scale, caustic strength, natural-wave
     * speed and the noise-wave octave spectrum (swell / mid / fine).  The
     * shaders read these from {@code CameraUBO.waterStyleParams}, so this
     * call can fail and the caller must keep the previous values rather than
     * assume they took.  {@code waveScale}/{@code tintMix}/{@code
     * densityScale}/{@code waveSpeed}/{@code swellScale}/{@code midScale}/
     * {@code fineScale} are relative dials (1.0 is the shipped look;
     * waveSpeed 0.0 freezes the natural waves, an octave dial 0.0 flattens
     * that octave); {@code causticStrength} is the absolute brightness
     * multiplier.
     */
    public static native boolean setWaterStyleSettings(
            float waveScale,
            float tintMix,
            float densityScale,
            float causticStrength,
            float waveSpeed,
            float swellScale,
            float midScale,
            float fineScale
    );

    /**
     * 2026-10-08 末地银河旋钮（Shadertoy "Spiral galaxy" 移植的观感控制）。
     * 着色器从 {@code CameraUBO.galaxyParams} 每帧读取，所以与雨痕/水色同一条
     * 应用规则：本调用可能失败，调用方必须保留旧值而不是假设已生效。
     * {@code scale} 是大小倍率（调小 = 银河更大，出厂 0.85）；{@code tiltDegrees}
     * 是银河盘面与水平面的夹角（度，出厂 30）；{@code yawDegrees} 是核心方位的
     * 世界方位角（度，出厂 -45；银河随星图自转，这是相对星空的初始方位）；
     * {@code mix} 是叠加强度（出厂 0.5）—— 2026-10-08 起图集星空恒做底，银河
     * 按这个权重加在上面，0 = 只剩原版图集星空，1 = 两者都满亮。
     */
    public static native boolean setGalaxySettings(
            float scale,
            float tiltDegrees,
            float yawDegrees,
            float mix
    );

    /**
     * 体积光（2026-10-19：空气体积光退役，本组设置主要控制水下分支）。
     * <p>
     * 空气散射现在完全由体积雾的 rayColor 提供；volumetric_light.comp 的
     * {@code VL_AIR_GODRAYS = 0}，默认只执行 marchUnderwaterGodRays()。
     * {@code VL_AIR_GODRAYS = 1} 时才会恢复旧空气路径用于 A/B。
     * <p>
     * {@code steps} 与 {@code occlusionSamples} 是纯成本旋钮（水下步数 / 云影
     * march），{@code intensity} 乘在昼夜 strength 上（1.0 = 标定档，0 = 关，
     * 上限 4.0）。2026-10-02 的 {@code selfShadow} 已随设置删除，不再存在。
     */
    public static native boolean setVolumetricLightSettings(
            boolean enabled,
            int steps,
            int occlusionSamples,
            float intensity
    );

    /**
     * 2026-10-04（P1）：体积光时间重投影的历史权重（0 = 关，0.85 = 出厂）。
     * 刻意独立成入口：给上面的 setter 加形参一旦漏改某个调用点，JNI 会在启动期
     * 解析失败并直接崩模组。走 cloudProfileParams.z（保留位）。
     */
    public static native boolean setGodRayReprojection(float weight);

    public static long pendingPhysicalDeviceHandle = 0L;
    public static long pendingDeviceHandle = 0L;
    public static long pendingQueueHandle = 0L;
    public static int pendingQueueFamilyIndex = -1;
    public static boolean handlesPending = false;

    public static native void clearWorldGeometry();

    public static native void uploadChunk(int sectionX, int sectionY, int sectionZ, int layerId, long vertexPointer, int vertexCount, int vertexStride);

    /**
     * 一次擦掉一个 Section 的多个地形层（位 = layerId：bit0 SOLID、bit1 CUTOUT、
     * bit2 TRANSLUCENT）。
     *
     * <p>语义与"逐层发零顶点 {@link #uploadChunk}"完全相同，只是把取锁与
     * {@code markWorldGeometryDirty} 合并成一次：原先 SectionCompilerMixin 对本次
     * 编译没有几何的每一层各发一次（最多 3 次/section），FarFieldGate 每次状态迁移
     * 连发 3 次、单帧最多 24 次。</p>
     *
     * <p>只有真的擦掉了缓存条目才会标脏该空间 Section，所以对从未有几何的层重复
     * 调用是廉价空操作 —— 与原路径的语义一致。</p>
     *
     * @return 是否真的擦掉了缓存（观测用）。
     */
    public static native boolean clearChunkLayers(int sectionX, int sectionY, int sectionZ, int layerMask);

    /** Voxy's provider ABI supplies 64-byte LOD quads and therefore has a separate JNI path. */
    public static native void uploadVoxyLodMesh(
            long sourceKey, long version,
            int originX, int originY, int originZ, int width, int dataPointWidth,
            byte[] opaque, byte[] transparent
    );

    public static native void removeVoxyLodMesh(long sourceKey);

    public static native void clearVoxyLodMeshes();

    /**
     * DH 远场几何（C 阶段）：<b>一个 DH section 一份</b>，per-section 增量上传。
     *
     * <p>与 {@link #uploadVoxyLodMesh} 走同一条原生通路：解码成我方 {@code Vertex} 后
     * 进 {@code g_chunkMeshes}，因而<b>自动</b>拿到 Section BLAS、自动进 TLAS、
     * 自动参与 GI / 阴影 / 反射（rchit 只输出 payload，光照统一在 rgen 里算）。</p>
     *
     * <p>字节布局由 Orion 自己定义，不复用 voxy 那套（voxy 把 material 塞在顶点 0
     * 的 b 通道上，同一字节两种语义）：每 quad 64 字节 = 4 顶点 × 16 字节，
     * material 位于顶点 0 的 +14 字节。Java 侧编码见
     * {@code com.example.client.compat.dh.DhFarFieldUploader} 的 {@code convert()}。</p>
     *
     * <p>{@code sectionKey} 是 DH 自己的 {@code DhSectionPos} 编码，作为该节的稳定身份；
     * {@code version} 单调递增，重复上传同一个 key 时 C++ 只认更新的 version
     * （与 voxy 通路的 {@code sourceKey/version} 同一套语义，见 {@code VulkanCore.cpp}
     * 的 {@code Java_..._uploadVoxyLodMesh}）。</p>
     *
     * <p>原点语义：{@code originX/Y/Z} 是该 section 的最小角（DH 顶点只带 section 内
     * 局部 short 坐标），{@code width} 是方块边长。</p>
     */
    public static native void uploadDhLodSection(
            long sectionKey, long version,
            int originX, int originY, int originZ, int width, byte[] quads
    );

    /** 撤掉一个 DH section（该节不再被 DH 启用 / 换世界）。 */
    public static native void removeDhLodSection(long sectionKey);

    /** 撤掉全部 DH 远场节（关开关 / 换世界）。 */
    public static native void clearDhLodSections();

    /** 配置内置自研远景 LOD（不依赖 DH/Voxy）。 */
    public static native void configureOrionLod(
            boolean enabled, int maxDistanceChunks,
            int seaLevel, int minY, int maxY, int dimKind, String cacheDir
    );

    /** 每帧更新内置远景 LOD 相机与原版渲染距离。 */
    public static native void updateOrionLodCamera(
            double camX, double camY, double camZ, int vanillaRenderDistanceChunks
    );

    /** 设置内置远景 LOD 的 DH 水平细节分级 (0=LOWEST..4=EXTREME)。 */
    public static native void setOrionLodQuality(int quality);

    /** 提交 16x16 真实区块柱状表面摘要（4096 bytes，高优先级实机探索数据）。 */
    public static native void submitOrionLodRealChunk(
            int chunkX, int chunkZ, byte[] columnData
    );

    /** 提交后台估算的多级远景 Tile（16x16 采样点 = 4096 bytes，仅填补未探索区域）。 */
    public static native void submitOrionLodTile(
            int lodLevel, int tileX, int tileZ, byte[] cellData, boolean isReal
    );

    /** 切换世界或关闭时清空内置远景 LOD。 */
    public static native void clearOrionLod();

    /** Phase 1: 提交 8B OrionLodQuad 列（含多个垂直 32x32x32 slice）到 5 分区 SSBO 池。 */
    public static native void submitOrionLodColumnQuads(
            int lodLevel, int colX, int colZ,
            int[] sliceTys, int[] opaqueCounts, int[] waterCounts,
            byte[] quadBytes
    );

    /** Phase 1: 更新 128x128 逐区块原版视距占用掩码（1=原版已加载，0=未加载）。 */
    public static native void updateOrionLodChunkMask(
            int centerChunkX, int centerChunkZ, byte[] mask128x128
    );

    /** One 4-state record per CUTOUT triangle; unknown records keep Any-Hit. */
    public static native void uploadCutoutOmmSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long dataPointer,
            int dataBytes,
            int triangleCount,
            int subdivisionLevel,
            int knownMicroTriangleCount
    );

    public static native void uploadVoxelLightSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long voxelPointer,
            int voxelBytes
    );

    public static native void uploadLightSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long lightPointer,
            int lightCount,
            int lightStride
    );

    public static native void removeLightChunk(
            int chunkX,
            int chunkZ
    );

    private static boolean loaded = false;


    private static final String MOD_ID =
            "orion";

    private static final String NATIVE_RESOURCE_DIR =
            "natives/windows";


    /**
     * 2026-10-19：把随包分发的 SPIR-V 释放到游戏目录的 shaders/。
     *
     * 着色器是 C++ 用文件路径加载的（不是 classpath），所以必须落盘。
     * 内容相同就跳过（用 Files.mismatch 比较），避免每次启动都重写。
     *
     * 2026-10-21：**移除双工作区支持**（用户要求「抹掉延迟版，只维护生产版」）。
     * 源目录固定为 `shaders/`，原 `-Drtx.shaderSet=shaders_deferred` 分支一并删除。
     * 找不到 `shaders/` 时仍按原逻辑报错、绝不静默回退。
     */
    private static void extractBundledShaders(
            Path gameDir
    ) throws IOException {

        final ModContainer mod =
                FabricLoader
                        .getInstance()
                        .getModContainer(MOD_ID)
                        .orElse(null);

        if (mod == null) {
            return;
        }

        final Path targetDir =
                gameDir.resolve("shaders");

        final String shaderSet = "shaders";

        int copied = 0;

        boolean foundSet = false;


        for (Path root : mod.getRootPaths()) {

            final Path shaderRoot =
                    root.resolve(shaderSet);

            if (!Files.isDirectory(shaderRoot)) {
                continue;
            }

            foundSet = true;


            try (Stream<Path> stream = Files.walk(shaderRoot)) {

                for (Path source : stream.filter(Files::isRegularFile).toList()) {

                    final Path target =
                            targetDir.resolve(
                                    source.getFileName().toString()
                            );

                    boolean needsCopy = true;

                    if (Files.isRegularFile(target)) {
                        try {
                            needsCopy =
                                    Files.mismatch(source, target) != -1L;
                        } catch (IOException ignored) {
                            needsCopy = true;
                        }
                    }

                    if (needsCopy) {
                        Files.createDirectories(targetDir);
                        Files.copy(
                                source,
                                target,
                                StandardCopyOption.REPLACE_EXISTING
                        );
                        copied++;
                    }
                }
            }
        }

        if (!foundSet) {
            System.err.println(
                    "[RTX] shaderSet='" + shaderSet + "' 未在 mod 根目录找到；"
                            + targetDir + " 保持原样（不回退到生产档）。"
                            + "延迟档请先跑 _build_deferred.bat + _deploy_deferred_set.py。"
            );
            return;
        }

        System.out.println(
                "[RTX] shaders: set=" + shaderSet
                        + " target=" + targetDir
                        + " copied=" + copied
        );
    }


    private static void extractBundledDlls(
            Path gameDir
    ) throws IOException {

        final ModContainer mod =
                FabricLoader
                        .getInstance()
                        .getModContainer(MOD_ID)
                        .orElseThrow(
                                () -> new IOException(
                                        "Cannot find Fabric mod container: "
                                                + MOD_ID
                                )
                        );


        int bundledDllCount = 0;


        for (Path root : mod.getRootPaths()) {

            final Path nativeRoot =
                    root.resolve(
                            NATIVE_RESOURCE_DIR
                    );


            if (!Files.isDirectory(nativeRoot)) {
                continue;
            }


            try (Stream<Path> stream =
                         Files.walk(nativeRoot)) {

                final java.util.List<Path> dlls =
                        stream
                                .filter(Files::isRegularFile)
                                .filter(
                                        path ->
                                                path
                                                        .getFileName()
                                                        .toString()
                                                        .toLowerCase(Locale.ROOT)
                                                        .endsWith(".dll")
                                )
                                .toList();


                for (Path source : dlls) {

                    final Path target =
                            gameDir.resolve(
                                    source
                                            .getFileName()
                                            .toString()
                            );


                    boolean needsCopy =
                            true;


                    if (Files.isRegularFile(target)) {

                        try {
                            needsCopy =
                                    Files.size(source) !=
                                            Files.size(target) ||
                                    Files.mismatch(
                                            source,
                                            target
                                    ) != -1L;

                        } catch (IOException ignored) {
                            needsCopy = true;
                        }
                    }


                    if (needsCopy) {

                        Files.copy(
                                source,
                                target,
                                StandardCopyOption.REPLACE_EXISTING
                        );


                        System.out.println(
                                "[NativeVulkan] Extracted native: "
                                        + target
                        );

                    } else {

                        System.out.println(
                                "[NativeVulkan] Native already current: "
                                        + target
                        );
                    }


                    ++bundledDllCount;
                }
            }
        }


        if (bundledDllCount == 0) {
            throw new IOException(
                    "No bundled DLL files found under "
                            + NATIVE_RESOURCE_DIR
            );
        }


        System.out.println(
                "[NativeVulkan] Bundled native DLL count="
                        + bundledDllCount
        );
    }

    /**
     * RT 后端是否激活。由 VulkanBackendMixin 在 createDevice 期间探测写入：
     * 设备缺少 acceleration structure / ray tracing pipeline / buffer device
     * address 任一项时为 false，此时所有 native 入口都必须早退，让宿主按
     * 原版 Vulkan 渲染。默认 true 保持"未探测时行为不变"。
     */
    public static volatile boolean rtActive = true;

    public static long currentSwapchainImage = 0;
    public static long currentCommandBuffer = 0;


    public static long pendingGuiTargetImage = 0L;

    public static int pendingGuiTargetWidth = 0;
    public static int pendingGuiTargetHeight = 0;

    public static boolean guiRtPending = false;

    public static boolean rtInjectedToMainTarget = false;


    public static void resetGuiRtState() {

        // 2026-11-11 接管式渲染：帧边界结算"上一帧 RT 是否真的出图了"。
        // 必须在清零之前取走 —— 清零后这个信息就没了；而地形提交发生在本帧 RT 注入
        // 之前，只有上一帧的结论可以用来决定本帧要不要跳过地形光栅。
        com.example.client.TerrainTakeover.onFrameBoundary(rtInjectedToMainTarget);

        pendingGuiTargetImage = 0L;

        pendingGuiTargetWidth = 0;
        pendingGuiTargetHeight = 0;

        guiRtPending = false;

        rtInjectedToMainTarget = false;
    }

    public static native void updateBindlessDescriptorsNative();

    public static native void setInWorld(boolean inWorld);

    public static native void setVisibleSections(int[] coords, int count);

    static {
        try {
            final Path gameDir =
                    FabricLoader
                            .getInstance()
                            .getGameDir()
                            .toAbsolutePath()
                            .normalize();


            Files.createDirectories(
                    gameDir
            );


            extractBundledDlls(
                    gameDir
            );

            try {
                extractBundledShaders(
                        gameDir
                );
            } catch (Throwable shaderExtractFailure) {
                System.err.println(
                        "[RTX] bundled shader extraction failed (RTX backend will still load): "
                                + shaderExtractFailure
                );
            }


            final Path backendPath =
                    gameDir.resolve(
                            "rtx_backend.dll"
                    );


            if (!Files.isRegularFile(backendPath)) {
                throw new IOException(
                        "Bundled rtx_backend.dll was not extracted: "
                                + backendPath
                );
            }


            System.out.println(
                    "[NativeVulkan] gameDir="
                            + gameDir
            );


            System.out.println(
                    "[NativeVulkan] backendPath="
                            + backendPath
            );


            System.load(
                    backendPath.toString()
            );


            System.out.println(
                    "[NativeVulkan] Loaded rtx_backend"
            );


            loaded = true;

        } catch(Throwable e) {

            System.err.println(
                    "[NativeVulkan] Native runtime extraction/load failed"
            );

            e.printStackTrace();

            loaded = false;
        }
    }

    public static native boolean setNoDirectLightAmbient(
            float value
    );

    public static native float getNoDirectLightAmbient();

    public static boolean setPerformanceSettings(
            RTXSettingsConfig.PerformanceSettings settings
    ) {
        return setPerformanceSettingsNative(
                settings.aoNearSamples(),
                settings.aoMidSamples(),
                settings.giBounces(),
                settings.sunShadowSamples(),
                settings.localLightRisCandidates(),
                settings.localLightAreaSamples(),
                settings.waterReflectionInterval(),
                settings.glossyFullDistance(),
                settings.dynamicRtasInterval(),
                settings.rtSpp(),
                settings.volumetricRestir()
        );
    }

    private static native boolean setPerformanceSettingsNative(
            int aoNearSamples,
            int aoMidSamples,
            int giBounces,
            int sunShadowSamples,
            int localLightRisCandidates,
            int localLightAreaSamples,
            int waterReflectionInterval,
            int glossyFullDistance,
            int dynamicRtasInterval,
            float rtSpp,
            int volumetricRestir
    );

    private NativeVulkan() {}

    public static boolean isLoaded() {
        return loaded;
    }

    public static native void initStreamlineEarly();


    public static native boolean isFGRequirementsReady();

    public static native String[] getFGInstanceExtensions();

    public static native String[] getFGDeviceExtensions();

    public static native String[] getFGVulkan12Features();

    public static native String[] getFGVulkan13Features();

    public static native int getFGGraphicsQueuesRequired();

    public static native int getFGComputeQueuesRequired();

    public static native int getFGOpticalFlowQueuesRequired();

    public static native void setStreamlineQueuePlan(
            int graphicsFamily,
            int graphicsStartIndex,
            int computeFamily,
            int computeStartIndex,
            int opticalFlowFamily,
            int opticalFlowStartIndex,
            boolean useNativeOpticalFlow
    );


    public static native boolean prepareStreamlineVulkan(
            long instance,
            long physicalDevice,
            long device
    );


    public static native int slCreateWin32Surface(
            long instance,
            long hwnd,
            long surfaceOutAddress
    );


    public static native void slDestroySurface(
            long instance,
            long surface
    );


    public static native int slCreateSwapchain(
            long device,
            long createInfoAddress,
            long swapchainOutAddress
    );


    public static native void slDestroySwapchain(
            long device,
            long swapchain
    );


    public static native int slGetSwapchainImages(
            long device,
            long swapchain,
            long countAddress,
            long imagesAddress
    );


    public static native int slAcquireNextImage(
            long device,
            long swapchain,
            long timeout,
            long semaphore,
            long fence,
            long imageIndexAddress
    );


    public static native int slQueuePresent(
            long queue,
            long presentInfoAddress
    );



    public static native void setFGBackbufferFormat(
            int vkFormat
    );


    public static native void captureFGFinalAndBuildUIAlpha(
            long commandBuffer,
            long finalColorImage,
            int width,
            int height
    );


    public static native void testFrame();
    public static native boolean probeHDRSurface(
            long surfaceHandle
    );

    public static native void setHDREnabledNative(boolean enabled);
    public static native void setHDRSurfaceSupportedNative(boolean supported);

    /**
     * 2026-11-28 步骤0（HDR 可观测性）：读 C++ 侧 HDR 状态位域，供设置页实时显示。
     * bit0 = 系统 HDR 查询有效；bit1 = 显示器支持 HDR；bit2 = Windows 系统 HDR 开；
     * bit3 = surface 支持 HDR10_ST2084；bit4 = mod 开关已生效；bit5 = 正在输出 PQ。
     */
    public static native int queryHDRStatusNative();

    public static volatile boolean hdrSwapchainDirty = false;

    public static native void setAutoExposureEnabledNative(boolean enabled);
    public static native boolean setAutoExposureCompensationNative(float ev);
    public static native float getAutoExposureCompensation();

    private static final String DEVICE_INIT_PROPERTY =
            "orion.native.deviceInit";

    private static boolean deviceInitEnabled() {
        String raw =
                System.getProperty(DEVICE_INIT_PROPERTY);

        if (raw == null) {
            raw = System.getenv(
                    DEVICE_INIT_PROPERTY
                            .toUpperCase(java.util.Locale.ROOT)
                            .replace('.', '_')
            );
        }

        if (raw == null) {
            return true;
        }

        final String value = raw.trim();

        return !("0".equals(value) || "false".equalsIgnoreCase(value));
    }

    public static void initDeviceHandles(

            long instance,
            long physicalDevice,
            long device,
            long queue,
            int queueFamily
    )
    {
        if (!rtActive) {
            System.err.println(
                    "[NativeVulkan] RT backend inactive on this device — "
                            + "native handle init skipped (vanilla Vulkan path)."
            );

            return;
        }

        if (!deviceInitEnabled()) {
            System.err.println(
                    "[NativeVulkan] device init DISABLED by "
                            + DEVICE_INIT_PROPERTY
                            + " -- the native RT chain stays inert (diagnostic mode)."
            );

            return;
        }



        setSerEnabledNative(
                RTXSettingsConfig.isSerEnabled()
        );

        setAutoExposureEnabledNative(
                RTXSettingsConfig.isAutoExposureEnabled()
        );

        setAutoExposureCompensationNative(
                RTXSettingsConfig.getAutoExposureCompensation()
        );

        final String indirectModeEnv =
                System.getenv("ORION_INDIRECT_MODE");
        if((indirectModeEnv == null || indirectModeEnv.isEmpty())
                && !setIndirectMode(
                        RTXSettingsConfig.getIndirectMode()
                )) {
            System.err.println("[RTX CONFIG] Failed to restore indirect mode");
        }


        initDeviceHandlesNative(
                instance,
                physicalDevice,
                device,
                queue,
                queueFamily,
                0L,
                0L
        );



        if(isReflexAvailable())
        {
            final int savedMode =
                    RTXSettingsConfig.getReflexMode();


            final int currentMode =
                    getReflexMode();


            if(currentMode != savedMode)
            {
                final boolean restored =
                        setReflexMode(
                                savedMode
                        );


                if(restored)
                {
                    System.out.println(
                            "[RTX CONFIG] Restored Reflex mode="
                                    + savedMode
                    );
                }
                else
                {
                    System.err.println(
                            "[RTX CONFIG] Failed to restore Reflex mode="
                                    + savedMode
                    );
                }
            }
            else
            {
                System.out.println(
                        "[RTX CONFIG] Reflex mode already active="
                                + savedMode
                );
            }
        }

        final boolean savedFGFrameSync =
                RTXSettingsConfig.isFGFrameSyncEnabled();
        setFGFrameSync(savedFGFrameSync);
        setFGRefreshCapEnabled(
                RTXSettingsConfig.isFGRefreshCapEnabled()
        );
        setFGMultiplier(RTXSettingsConfig.getFGMultiplier());
        setFGBaseFrameLimit(RTXSettingsConfig.getFGBaseFrameLimit());

        try {
            setMotionVectorScaleMode(
                    RTXSettingsConfig.getMotionVectorsEnabled()
            );
        } catch (Throwable ignored) {
        }

        setUpscalerMode(RTXSettingsConfig.UPSCALER_MODE_RR);


        final int savedRRMode =
                RTXSettingsConfig.getRRMode();

        final int currentRRMode =
                getRRMode();


        if(currentRRMode != savedRRMode)
        {
            final boolean restored =
                    setRRMode(
                            savedRRMode
                    );


            if(restored)
            {
                System.out.println(
                        "[RTX CONFIG] Restored RR mode="
                                + savedRRMode
                );
            }
            else
            {
                System.err.println(
                        "[RTX CONFIG] Failed to restore RR mode="
                                + savedRRMode
                );
            }
        }
        else
        {
            System.out.println(
                    "[RTX CONFIG] RR mode already active="
                            + savedRRMode
            );
        }

        final int savedCustomUpscalePercent =
                RTXSettingsConfig.getCustomUpscalePercent();
        try {
            if (setCustomUpscalePercent(savedCustomUpscalePercent)) {
                System.out.println(
                        "[RTX CONFIG] Restored customUpscalePercent="
                                + savedCustomUpscalePercent
                );
            }
        } catch (UnsatisfiedLinkError ignored) {
        }

        final float savedAmbient =
                RTXSettingsConfig.getNoDirectLightAmbient();


        if(setNoDirectLightAmbient(
                savedAmbient
        ))
        {
            System.out.println(
                    "[RTX CONFIG] Restored ambient="
                            + savedAmbient
            );
        }
        else
        {
            System.err.println(
                    "[RTX CONFIG] Failed to restore ambient="
                            + savedAmbient
            );
        }

        final float savedPOMDepth =
                RTXSettingsConfig.getPOMDepth();


        if(setPOMDepth(
                savedPOMDepth
        ))
        {
            System.out.println(
                    "[RTX CONFIG] Restored POM depth="
                            + savedPOMDepth
            );
        }
        else
        {
            System.err.println(
                    "[RTX CONFIG] Failed to restore POM depth="
                            + savedPOMDepth
            );
        }

        final boolean savedPOMSharp =
                RTXSettingsConfig.isPOMSharp();


        if(setPOMSharp(
                savedPOMSharp
        ))
        {
            System.out.println(
                    "[RTX CONFIG] Restored POM sampling sharp="
                            + savedPOMSharp
            );
        }
        else
        {
            System.err.println(
                    "[RTX CONFIG] Failed to restore POM sampling sharp="
                            + savedPOMSharp
            );
        }

        final boolean savedSSSMode =
                RTXSettingsConfig.isTrueSubsurfaceScattering();


        if(setSSSMode(
                savedSSSMode
        ))
        {
            System.out.println(
                    "[RTX CONFIG] Restored true subsurface scattering="
                            + savedSSSMode
            );
        }
        else
        {
            System.err.println(
                    "[RTX CONFIG] Failed to restore true subsurface scattering="
                            + savedSSSMode
            );
        }


        final float savedLocalLightIntensity =
                RTXSettingsConfig.getLocalLightIntensity();


        if(setLocalLightIntensity(
                savedLocalLightIntensity
        ))
        {
            System.out.println(
                    "[RTX CONFIG] Restored local light intensity="
                            + savedLocalLightIntensity
            );
        }
        else
        {
            System.err.println(
                    "[RTX CONFIG] Failed to restore local light intensity="
                            + savedLocalLightIntensity
            );
        }

        // 2026-11-21 持久化修复：本地光范围系数此前只在 UI「确认」时下发，
        // 重启后 native 回默认而 UI 显示存档值（显示≠实际）。补启动恢复。
        // 摘除本段即回到旧行为。
        if(!setLocalLightMaxDistance(
                RTXSettingsConfig.getLocalLightMaxDistance()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore local light max distance");
        }

        RTXSettingsConfig.SunVisualSettings sunVisuals =
                RTXSettingsConfig.getSunVisualSettings();
        if(!setSunVisualSettings(
                sunVisuals.diskLuminance(),
                sunVisuals.angularDiameterDegrees()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore sun visual settings");
        }

        RTXSettingsConfig.PhysicalAtmosphereSettings atmo =
                RTXSettingsConfig.getPhysicalAtmosphereSettings();
        if(!setPhysicalAtmosphereSettings(
                atmo.rayleighScale(),
                atmo.mieDensityScale(),
                atmo.mieAnisotropy(),
                atmo.ozoneScale(),
                atmo.multiScatterScale(),
                atmo.aerialPerspectiveScale(),
                atmo.nightAirglowScale(),
                atmo.rainSkyDimScale(),
                atmo.starIntensity()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore physical atmosphere settings");
        }
        if(!setPowderStrength(
                RTXSettingsConfig.getPowderStrength()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore powder strength");
        }
        if(!setMoonSettings(
                RTXSettingsConfig.getMoonLightFloor(),
                RTXSettingsConfig.getMoonDaylightDim()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore moon settings");
        }
        if(!setFogMoodSettings(
                RTXSettingsConfig.getFogShapeStrength(),
                RTXSettingsConfig.getFogDawnBoost()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore fog mood settings");
        }
        if(!setCloudSunForwardScattering(
                RTXSettingsConfig.getCloudSunForwardScattering()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud sun forward scattering");
        }
        if(!setAuroraBrightness(
                RTXSettingsConfig.getAuroraBrightness()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore aurora brightness");
        }
        if(!setAuroraFlowSpeed(
                RTXSettingsConfig.getAuroraFlowSpeed()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore aurora flow speed");
        }
        // 2026-11-02 屏幕空间降级链（默认 0 = 关 ⇒ 这两个调用等价于 no-op）
        if(!setSSPTRange(
                RTXSettingsConfig.getSsptRange()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore SSPT range");
        }
        if(!setSSRRange(
                RTXSettingsConfig.getSsrRange()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore SSR range");
        }
        if(!setGiNearRate(
                RTXSettingsConfig.getGiNearRate()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore GI near rate");
        }
        if(!setGlossyRoughLod(
                RTXSettingsConfig.isGlossyRoughLod()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore glossy rough LOD");
        }
        if(!setRTGlossyEnabled(
                RTXSettingsConfig.isRTGlossyEnabled()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore RT glossy switch");
        }
        // 2026-11-15「性能模式」：SSR 区块下限（性能模式 8，否则 12）。
        if(!setSsHybridFloor(
                RTXSettingsConfig.isPerformanceMode()
                        ? RTXSettingsConfig.PERF_MODE_SSR_FLOOR_CHUNKS
                        : 12.0f
        )) {
            System.err.println("[RTX CONFIG] Failed to restore SS hybrid floor");
        }
        if(!setPerformanceMode(
                RTXSettingsConfig.isPerformanceMode()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore performance mode");
        }
        if(!setCloudSunReddening(
                RTXSettingsConfig.getCloudSunReddening()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud sun reddening");
        }
        if(!setCloudTopStretch(
                RTXSettingsConfig.getCloudTopStretch()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud top stretch");
        }
        if(!setCloudDetileStrength(
                RTXSettingsConfig.getCloudDetileStrength()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud detile strength");
        }
        if(!setCloudType(
                RTXSettingsConfig.getCloudType()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud type");
        }
        if(!setCloudErosionScale(
                RTXSettingsConfig.getCloudErosionScale()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud erosion scale");
        }
        if(!setCloudWeatherScale(
                RTXSettingsConfig.getCloudWeatherScale()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud weather scale");
        }
        if(!setCloudSilver(
                RTXSettingsConfig.getCloudSilver()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud silver");
        }
        if(!setCloudViewDistance(
                RTXSettingsConfig.getCloudViewDistance()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud view distance");
        }
        if(!setCloudResFloorPercent(
                RTXSettingsConfig.getCloudResFloorPercent()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud res floor");
        }
        if(!setCloudFarBandSplitDistance(
                RTXSettingsConfig.getCloudFarBandSplitDistance()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud far band split distance");
        }
        if(!setCloudFogCoupling(
                RTXSettingsConfig.getCloudFogCoupling()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud fog coupling");
        }
        if(!setFogNeuralMsStrength(
                RTXSettingsConfig.getFogNeuralMsStrength()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore fog neural MS strength");
        }
        if(!setCirrusHaloStrength(
                RTXSettingsConfig.getCirrusHaloStrength()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cirrus halo strength");
        }
        if(!setCloudVirgaStrength(
                RTXSettingsConfig.getCloudVirgaStrength()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud virga strength");
        }
        if(!setCloudAlpenglowContrast(
                RTXSettingsConfig.getCloudAlpenglowContrast()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud alpenglow contrast");
        }
        if(!setCloudDriftSpeedMul(
                RTXSettingsConfig.getCloudDriftSpeedMul()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud drift speed mul");
        }
        if(!setCloudConvectionSpeed(
                RTXSettingsConfig.getCloudConvectionSpeed()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud convection speed");
        }
        if(!setCirrusMorphMix(
                RTXSettingsConfig.getCirrusMorphMix()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cirrus morph mix");
        }
        if(!setCloudTemporalMode(
                RTXSettingsConfig.getCloudTemporalMode()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud temporal mode");
        }
        if(!setCloudClusterBreakup(
                RTXSettingsConfig.getCloudClusterBreakup()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud cluster breakup");
        }
        if(!setCloudOnlineResidual(
                RTXSettingsConfig.getCloudOnlineResidual()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud online residual");
        }
        if(!setCloudFarStepDensity(
                RTXSettingsConfig.getCloudFarStepDensity()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud far step density");
        }
        if(!setGiRoulette(
                RTXSettingsConfig.getGiRoulette()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore GI roulette");
        }
        if(!setSunMarchFarDistance(
                RTXSettingsConfig.getSunMarchFarDistance()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore sun march far distance");
        }
        final String directLightModeEnv =
                System.getenv("ORION_DIRECT_LIGHT_MODE");
        if((directLightModeEnv == null || directLightModeEnv.isEmpty())
                && !setDirectLightMode(
                        RTXSettingsConfig.getDirectLightMode()
                )) {
            System.err.println("[RTX CONFIG] Failed to restore direct light mode");
        }
        final String sparseRateEnv =
                System.getenv("ORION_SPARSE_RATE");
        if((sparseRateEnv == null || sparseRateEnv.isEmpty())
                && !setSparseRatePercent(
                        RTXSettingsConfig.getSparseRatePercent()
                )) {
            System.err.println("[RTX CONFIG] Failed to restore sparse rate percent");
        }
        if(!setMotionDebugView(
                RTXSettingsConfig.getMotionDebugView()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore motion debug view");
        }
        // 2026-11-07 死设置修复：这里原来无条件 setMotionVectorScaleMode(1)，
        // 把上面 1664-1667 刚从存档恢复的值整体覆盖 ⇒「运动矢量」开关的持久化
        // 失效（重启后 UI 显示关、native 却是 1）。删掉这行，恢复"存档优先"。
        if(!setCloudMarchParams(
                RTXSettingsConfig.getCloudMarchSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud march settings");
        }
        if(!setCloudFadeFollowsRrMode(
                RTXSettingsConfig.isCloudFadeFollowsRrMode()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud far fade mode");
        }
        if(!setWaterParams(
                RTXSettingsConfig.getWaterParamsSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore water params");
        }
        if(!setWaterWaveParams(
                RTXSettingsConfig.getWaterWaveSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore water wave params");
        }
        if(!setWaterSimWaveParams(
                RTXSettingsConfig.getWaterSimWaveSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore water sim wave params");
        }
        if(!setWaterFftParams(
                RTXSettingsConfig.getWaterFftSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore water FFT params");
        }
        if(!setWindParams(
                RTXSettingsConfig.getWindSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore wind params");
        }
        if(!setWaterWaveAflParams(
                RTXSettingsConfig.getWaterWaveAflSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore water wave afl params");
        }
        int restoredTlasCull =
                RTXSettingsConfig.getPostProcessingSettings().tlasCullDistance();
        if(restoredTlasCull == 0) {
            try {
                restoredTlasCull = Math.min(512, Math.max(64,
                        Minecraft.getInstance().options.renderDistance().get() * 16 * 5 / 4));
            } catch(Throwable ignored) {
                restoredTlasCull = 0;
            }
        }
        // 2026-11-29：lane 表见 setPostProcessingParams 注释（16 lane，纯后处理）。
        if(!setPostProcessingParams(new float[] {
                RTXSettingsConfig.getPostProcessingSettings().tonemapMode(),
                RTXSettingsConfig.getPostProcessingSettings().exposureStrength(),
                RTXSettingsConfig.getPostProcessingSettings().contrast(),
                RTXSettingsConfig.getPostProcessingSettings().saturation(),
                RTXSettingsConfig.getPostProcessingSettings().gamma(),
                RTXSettingsConfig.getPostBloomStrength(),
                RTXSettingsConfig.getPostGainR(),
                RTXSettingsConfig.getPostGainG(),
                RTXSettingsConfig.getPostGainB(),
                RTXSettingsConfig.getPostSharpenStrength(),
                RTXSettingsConfig.getColorManageKelvin(),
                RTXSettingsConfig.getColorManageTint(),
                RTXSettingsConfig.getHdrReferenceWhiteNits(),
                RTXSettingsConfig.getHdrPeakNits(),
                RTXSettingsConfig.getGamutCompress(),
                RTXSettingsConfig.getPostDitherScale() })) {
            System.err.println("[RTX CONFIG] Failed to restore post processing params");
        }
        if(!setPostContrastCurve(RTXSettingsConfig.getPostContrastCurve())) {
            System.err.println("[RTX CONFIG] Failed to restore contrast curve");
        }
        // 光追侧剔除参数与后处理分离。
        if(!setRayTracingCullParams(
                RTXSettingsConfig.getPostProcessingSettings().mirrorBounceCount(),
                restoredTlasCull,
                RTXSettingsConfig.getPostProcessingSettings().tlasFrustumCullMargin())) {
            System.err.println("[RTX CONFIG] Failed to restore ray tracing cull params");
        }
        if(!setColorGradeParams(
                RTXSettingsConfig.getColorGradeSettings().toParamArray())) {
            System.err.println("[RTX CONFIG] Failed to restore color grade params");
        }
        if(!setRrGuideSettings(
                true,
                RTXSettingsConfig.getPostProcessingSettings().rrFarCloudDistance())) {
            System.err.println("[RTX CONFIG] Failed to restore RR guide settings");
        }
        if(!setWaterWaveShapeParams(
                RTXSettingsConfig.getWaterWaveShapeSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore water wave shape params");
        }

        RTXSettingsConfig.CloudSettings clouds =
                RTXSettingsConfig.getCloudSettings();
        RTXSettingsConfig.CloudMsSettings cloudMs = RTXSettingsConfig.getCloudMsSettings();
        if(!setCloudMsParams(cloudMs.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud ms settings");
        RTXSettingsConfig.CloudHpSettings cloudHp = RTXSettingsConfig.getCloudHpSettings();
        if(!setCloudHpParams(cloudHp.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud hp settings");
        RTXSettingsConfig.PlaneCloudSettings planeCloud =
                RTXSettingsConfig.getPlaneCloudSettings();
        if(!setPlaneCloudParams(planeCloud.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore plane cloud settings");
        RTXSettingsConfig.CloudPhiSettings cloudPhi = RTXSettingsConfig.getCloudPhiSettings();
        if(!setCloudPhiParams(cloudPhi.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud phi settings");
        RTXSettingsConfig.CloudShapeSettings cloudShape = RTXSettingsConfig.getCloudShapeSettings();
        if(!setCloudShapeParams(cloudShape.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud shape settings");
        RTXSettingsConfig.CloudMoonSettings cloudMoon = RTXSettingsConfig.getCloudMoonSettings();
        if(!setCloudMoonParams(cloudMoon.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud moon settings");
        RTXSettingsConfig.CloudShape2Settings cloudShape2 = RTXSettingsConfig.getCloudShape2Settings();
        if(!setCloudShape2Params(cloudShape2.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud shape2 settings");
        RTXSettingsConfig.CloudAmbientSettings cloudAmbient =
                RTXSettingsConfig.getCloudAmbientSettings();
        if(!setCloudAmbientParams(cloudAmbient.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud ambient settings");
        RTXSettingsConfig.CloudPhysicsSettings cloudPhysics =
                RTXSettingsConfig.getCloudPhysicsSettings();
        if(!setCloudPhysicsParams(cloudPhysics.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud physics settings");
        RTXSettingsConfig.CloudMs2Settings cloudMs2 = RTXSettingsConfig.getCloudMs2Settings();
        if(!setCloudMs2Params(cloudMs2.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud ms2 settings");
        RTXSettingsConfig.CloudProfileSettings cloudProfile =
                RTXSettingsConfig.getCloudProfileSettings();
        if(!setCloudProfileParams(cloudProfile.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud profile settings");
        RTXSettingsConfig.CloudDetailSettings cloudDetail =
                RTXSettingsConfig.getCloudDetailSettings();
        if(!setCloudDetailParams(cloudDetail.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud detail settings");
        RTXSettingsConfig.CloudTemporalSettings cloudTemporal =
                RTXSettingsConfig.getCloudTemporalSettings();
        if(!setCloudTemporalParams(cloudTemporal.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud temporal settings");
        RTXSettingsConfig.FogExtrasSettings fogExtras = RTXSettingsConfig.getFogExtrasSettings();
        if(!setFogExtrasParams(fogExtras.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore fog extras settings");
        RTXSettingsConfig.FogGroundMistSettings fogGroundMist =
                RTXSettingsConfig.getFogGroundMistSettings();
        if(!setFogGroundMistParams(fogGroundMist.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore fog ground mist settings");
        // 2026-11-21 持久化修复：雾光学（卷流强度/色调 RGB）此前只在 UI「确认」时
        // 下发，重启后 native 回默认而 UI 显示存档值。补启动恢复。摘除本段即回到旧行为。
        if(!setFogOpticsParams(
                RTXSettingsConfig.getFogOpticsSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore fog optics params");
        }
        RTXSettingsConfig.CloudAerialSettings cloudAerial =
                RTXSettingsConfig.getCloudAerialSettings();
        if(!setCloudAerialParams(cloudAerial.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud aerial settings");
        RTXSettingsConfig.CloudWeatherStyleSettings weatherStyle =
                RTXSettingsConfig.getCloudWeatherStyleSettings();
        if(!setCloudSkyHueParams(weatherStyle.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud weather style settings");
        RTXSettingsConfig.CloudLight2Settings cloudLight2 =
                RTXSettingsConfig.getCloudLight2Settings();
        if(!setCloudLight2Params(cloudLight2.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore cloud light2 settings");
        RTXSettingsConfig.WaterSssSettings waterSss = RTXSettingsConfig.getWaterSssSettings();
        if(!setWaterSssParams(waterSss.toParamArray()))
            System.err.println("[RTX CONFIG] Failed to restore water SSS settings");
        if(!setCloudSettings(
                clouds.enabled(),
                clouds.bottom(),
                clouds.thickness(),
                clouds.coverage(),
                clouds.density(),
                clouds.detailStrength(),
                clouds.windSpeed(),
                clouds.evolution(),
                clouds.quality(),
                clouds.size(),
                clouds.distribution(),
                clouds.baseFeather(),
                clouds.sunlightStrength()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud settings");
        }

        // 2026-11-21 持久化修复：UE 云八项参数此前只在 UI「确认」时逐项下发，
        // 重启后 native 回默认而 UI 显示存档值。补启动恢复（与 UI apply 相同的
        // 逐项模式，纯状态拷贝无 Vulkan 调用）。摘除本段即回到旧行为。
        float[] ueCloudSaved = RTXSettingsConfig.getUeCloudAll();
        for(int i = 0;
                i < RTXSettingsConfig.UE_CLOUD_PARAM_COUNT && i < ueCloudSaved.length;
                ++i) {
            if(!setUeCloudParam(i, ueCloudSaved[i]))
                System.err.println("[RTX CONFIG] Failed to restore ue cloud param #" + i);
        }

        // 2026-11-21 持久化修复：云隙（开关/强度/宽度）此前只在 UI「确认」时下发，
        // 重启后 native 回默认而 UI 显示存档值。补启动恢复。摘除本段即回到旧行为。
        if(!setCloudGapParams(
                RTXSettingsConfig.getCloudGapSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore cloud gap params");
        }

        RTXSettingsConfig.VolumetricFogSettings fog =
                RTXSettingsConfig.getVolumetricFogSettings();
        if(!setVolumetricFogSettings(
                fog.enabled(),
                fog.density(),
                fog.height(),
                fog.scaleHeight(),
                fog.anisotropy(),
                fog.sunStrength(),
                fog.ambientStrength(),
                fog.maxDistance(),
                fog.startDistance(),
                fog.sunSteps(),
                fog.rainBoost()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore volumetric fog settings");
        }

        RTXSettingsConfig.VolumetricLightSettings godRays =
                RTXSettingsConfig.getVolumetricLightSettings();
        if(!setVolumetricLightSettings(
                godRays.enabled(),
                godRays.steps(),
                godRays.occlusionSamples(),
                godRays.intensity()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore volumetric light settings");
        }
        if(!setGodRayReprojection(godRays.reprojection())) {
            System.err.println("[RTX CONFIG] Failed to restore volumetric light reprojection");
        }

        RTXSettingsConfig.RainWallSettings rainWall =
                RTXSettingsConfig.getRainWallSettings();
        if(!setRainWallSettings(
                rainWall.enabled(),
                rainWall.wetness(),
                rainWall.dripDensity(),
                rainWall.dripSpeed(),
                rainWall.dripSize(),
                rainWall.dripBump(),
                rainWall.distance()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore rain wall settings");
        }

        // 2026-11-21 持久化修复：水面雨滴涟漪（大小/强度）此前只在 UI「确认」时
        // 下发，重启后 native 回默认而 UI 显示存档值（显示≠实际）。补启动恢复。
        // 摘除本段即回到旧行为。
        if(!setRainRippleParams(
                RTXSettingsConfig.getRainRippleSettings().toParamArray()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore rain ripple params");
        }

        RTXSettingsConfig.WaterStyleSettings waterStyle =
                RTXSettingsConfig.getWaterStyleSettings();
        if(!setWaterStyleSettings(
                waterStyle.waveScale(),
                waterStyle.tintMix(),
                waterStyle.densityScale(),
                waterStyle.causticStrength(),
                waterStyle.waveSpeed(),
                waterStyle.swellScale(),
                waterStyle.midScale(),
                waterStyle.fineScale()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore water style settings");
        }

        RTXSettingsConfig.GalaxySettings galaxy =
                RTXSettingsConfig.getGalaxySettings();
        if(!setGalaxySettings(
                galaxy.scale(),
                galaxy.tiltDegrees(),
                galaxy.yawDegrees(),
                galaxy.mix()
        )) {
            System.err.println("[RTX CONFIG] Failed to restore galaxy settings");
        }

        if(!setPerformanceSettings(
                RTXSettingsConfig.getPerformanceSettings()
        ))
        {
            System.err.println("[RTX CONFIG] Failed to restore performance settings");
        }
    }


    private static native void initDeviceHandlesNative(

            long instance,
            long physicalDevice,
            long device,
            long queue,
            int queueFamily,
            long getInstanceProcAddr,
            long getDeviceProcAddr
    );

    private static native void setSerEnabledNative(
            boolean enabled
    );

    public static native void recordFrameCommand(
            long commandBufferHandle,
            long targetImageHandle,
            int width,
            int height,
            boolean targetIsMainRenderTarget
    );

    public static native boolean setReflexMode(int mode);

    public static native boolean isReflexAvailable();

    public static native int getReflexMode();

    public static native boolean setFGFrameSync(boolean enabled);

    public static native boolean setFGRefreshCapEnabled(boolean enabled);

    public static native boolean getFGRefreshCapEnabled();

    public static native boolean pclTriggerFlash();

    public static native boolean pclLatencyPing();

    public static native boolean setStreamlineDevPluginsEnabled(boolean enabled);

    public static native boolean setFGMultiplier(int multiplier);

    public static native int getFGMultiplierMax();

    public static native boolean setFGBaseFrameLimit(int fps);

    public static native int getFGBaseFrameLimit();

    public static native int getDisplayRefreshRateHz();

    public static native boolean setFullscreenMenuOpen(boolean open);

    public static native boolean setRRMode(int mode);

    public static native int getRRMode();

    public static native boolean setUpscalerMode(int mode);
    public static native boolean setSRMode(int mode);
    public static native boolean setCustomUpscalePercent(int percent);
    public static native int getCustomUpscalePercent();


    public static native boolean beginStreamlineFrame();
    public static native boolean markSimulationStart();

    public static native boolean markSimulationEnd();
    public static native boolean markRenderSubmitStart();

    public static native boolean markRenderSubmitEnd();
    public static native boolean markPresentStart();

    public static native boolean markPresentEnd();
    public static native void cleanup();
}
