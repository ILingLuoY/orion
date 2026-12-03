// Orion backend — Entities 模块。
// 2026-11-01 规范化拆分：本文件由单文件 VulkanCore.cpp 机械拆出，
// 函数体保持逐字不变；共享声明见 OrionInternal.h。

#include "OrionInternal.h"
#include "TrackingHooks.h"


// -------------------------------------------------------------------------
// 2026-10-09 实体 LabPBR 中性兜底图（binding 63/64）
// -------------------------------------------------------------------------
// 1×1 RGBA8，内容恒为 (0,0,0,255)。存在的唯一理由：descriptor 必须指向合法视图，
// 而"这一槽没有 `_n`/`_s`"要能用**内容**表达（rgb 全 0 ⇒ 着色器判为无贴图）。
// 法线图与高光图的中性值都是 rgb=0 / a=1，所以两处共用同一张图。
// 与 createWaterDetailNormalResources 同一套一次性上传写法（staging + 一次性
// 命令缓冲，跑在 RT 初始化时，不在帧内）。
void createEntityPbrFallbackResources()
{
    if(g_entityPbrFallbackView != VK_NULL_HANDLE)
    {
        return;
    }

    const uint8_t texel[4] = { 0u, 0u, 0u, 255u };

    VkBuffer stagingBuffer = VK_NULL_HANDLE;
    VkDeviceMemory stagingMemory = VK_NULL_HANDLE;
    createBuffer(g_device, g_physicalDevice, sizeof(texel), VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
        stagingBuffer, stagingMemory);
    void* mapped = nullptr;
    check(vkMapMemory(g_device, stagingMemory, 0u, sizeof(texel), 0u, &mapped),
        "entity pbr fallback staging map failed");
    std::memcpy(mapped, texel, sizeof(texel));
    vkUnmapMemory(g_device, stagingMemory);

    VkImageCreateInfo imageInfo{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
    imageInfo.extent = {1u, 1u, 1u};
    imageInfo.mipLevels = 1u;
    imageInfo.arrayLayers = 1u;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    check(vkCreateImage(g_device, &imageInfo, nullptr, &g_entityPbrFallbackImage),
        "entity pbr fallback create image failed");
    VkMemoryRequirements requirements{};
    vkGetImageMemoryRequirements(g_device, g_entityPbrFallbackImage, &requirements);
    VkMemoryAllocateInfo allocation{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    allocation.allocationSize = requirements.size;
    allocation.memoryTypeIndex = findMemoryType(g_physicalDevice, requirements.memoryTypeBits,
        VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    check(vkAllocateMemory(g_device, &allocation, nullptr, &g_entityPbrFallbackMemory),
        "entity pbr fallback allocate failed");
    check(vkBindImageMemory(g_device, g_entityPbrFallbackImage, g_entityPbrFallbackMemory, 0u),
        "entity pbr fallback bind failed");

    VkCommandBufferAllocateInfo commandAllocation{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    commandAllocation.commandPool = g_rtCommandPool;
    commandAllocation.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    commandAllocation.commandBufferCount = 1u;
    VkCommandBuffer commandBuffer = VK_NULL_HANDLE;
    check(vkAllocateCommandBuffers(g_device, &commandAllocation, &commandBuffer),
        "entity pbr fallback command allocation failed");
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    check(vkBeginCommandBuffer(commandBuffer, &begin), "entity pbr fallback command begin failed");

    VkImageMemoryBarrier barrier{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    barrier.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    barrier.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.image = g_entityPbrFallbackImage;
    barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    barrier.subresourceRange.levelCount = 1u;
    barrier.subresourceRange.layerCount = 1u;
    barrier.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT, 0u, 0u, nullptr, 0u, nullptr, 1u, &barrier);

    VkBufferImageCopy copy{};
    copy.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    copy.imageSubresource.layerCount = 1u;
    copy.imageExtent = {1u, 1u, 1u};
    vkCmdCopyBufferToImage(commandBuffer, stagingBuffer, g_entityPbrFallbackImage,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1u, &copy);

    barrier.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    barrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR, 0u, 0u, nullptr, 0u, nullptr, 1u, &barrier);

    check(vkEndCommandBuffer(commandBuffer), "entity pbr fallback command end failed");
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.commandBufferCount = 1u;
    submit.pCommandBuffers = &commandBuffer;
    check(vkQueueSubmit(g_queue, 1u, &submit, VK_NULL_HANDLE), "entity pbr fallback submit failed");
    check(vkQueueWaitIdle(g_queue), "entity pbr fallback upload wait failed");
    vkFreeCommandBuffers(g_device, g_rtCommandPool, 1u, &commandBuffer);
    vkDestroyBuffer(g_device, stagingBuffer, nullptr);
    vkFreeMemory(g_device, stagingMemory, nullptr);

    VkImageViewCreateInfo viewInfo{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    viewInfo.image = g_entityPbrFallbackImage;
    viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
    viewInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
    viewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    viewInfo.subresourceRange.levelCount = 1u;
    viewInfo.subresourceRange.layerCount = 1u;
    check(vkCreateImageView(g_device, &viewInfo, nullptr, &g_entityPbrFallbackView),
        "entity pbr fallback view failed");

    VkSamplerCreateInfo samplerInfo{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    samplerInfo.magFilter = VK_FILTER_NEAREST;
    samplerInfo.minFilter = VK_FILTER_NEAREST;
    samplerInfo.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    samplerInfo.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.minLod = 0.0f;
    samplerInfo.maxLod = 0.0f;
    check(vkCreateSampler(g_device, &samplerInfo, nullptr, &g_entityPbrFallbackSampler),
        "entity pbr fallback sampler failed");

    RTLog("[ENTITY PBR] neutral 1x1 fallback created (normal/specular = rgb 0)");
}
void destroyEntityPbrFallbackResources()
{
    if(g_entityPbrFallbackSampler) vkDestroySampler(g_device, g_entityPbrFallbackSampler, nullptr);
    if(g_entityPbrFallbackView) vkDestroyImageView(g_device, g_entityPbrFallbackView, nullptr);
    if(g_entityPbrFallbackImage) vkDestroyImage(g_device, g_entityPbrFallbackImage, nullptr);
    if(g_entityPbrFallbackMemory) vkFreeMemory(g_device, g_entityPbrFallbackMemory, nullptr);
    g_entityPbrFallbackSampler = VK_NULL_HANDLE;
    g_entityPbrFallbackView = VK_NULL_HANDLE;
    g_entityPbrFallbackImage = VK_NULL_HANDLE;
    g_entityPbrFallbackMemory = VK_NULL_HANDLE;
}

static bool g_thirdPersonPlayerSeenThisFrame = false;
static std::array<float, 3> g_entityCaptureOrigin{};

extern "C"
JNIEXPORT void JNICALL Java_com_example_vulkan_NativeVulkan_beginEntityFrameAt(
    JNIEnv*,
    jclass,
    jfloat captureX,
    jfloat captureY,
    jfloat captureZ
)
{
    std::lock_guard<std::timed_mutex> lock(g_chunkMutex);
    g_thirdPersonPlayerSeenThisFrame = false;
    g_entityCaptureOrigin = {captureX, captureY, captureZ};
    if(g_cameraUboMapped)
    {
        const CameraUBO* camera =
            static_cast<const CameraUBO*>(g_cameraUboMapped);
        g_dynamicCaptureCameraX = camera->viewInverse[12];
        g_dynamicCaptureCameraY = camera->viewInverse[13];
        g_dynamicCaptureCameraZ = camera->viewInverse[14];
    }
    else
    {
        g_dynamicCaptureCameraX = 0.0f;
        g_dynamicCaptureCameraY = 0.0f;
        g_dynamicCaptureCameraZ = 0.0f;
    }
    g_entityFrameVertices.clear();
    g_localPlayerFrameVertices.clear();
    g_handFrameVertices.clear();
    g_entityFrameMotion.clear();
    g_localPlayerFrameMotion.clear();
    g_handFrameMotion.clear();
    g_entityFrameOpen = true;
}

extern "C"
JNIEXPORT void JNICALL Java_com_example_vulkan_NativeVulkan_uploadEntityBatch(
    JNIEnv*,
    jclass,
    jint textureSlot,
    jlong vertexPointer,
    jint vertexCount,
    jint vertexStride,
    jlong motionPointer
)
{
    if(
        textureSlot < 1 ||
        textureSlot > static_cast<jint>(ENTITY_RT_TEXTURE_SLOT_COUNT) ||
        vertexPointer == 0 ||
        vertexCount <= 0 ||
        vertexStride != static_cast<jint>(sizeof(Vertex)) ||
        (vertexCount % 3) != 0
    )
    {
        return;
    }

    std::lock_guard<std::timed_mutex> lock(g_chunkMutex);
    if(!g_entityFrameOpen)
    {
        return;
    }

    const Vertex* source =
        reinterpret_cast<const Vertex*>(vertexPointer);

    const float* motionSource = motionPointer != 0
        ? reinterpret_cast<const float*>(motionPointer)
        : nullptr;

    // pad1 编码批次归属（Java 侧 EntityRtCapture.emit 写入）：
    //   0.0 = 普通实体 / -1.0 = 自发光 / +1.0 = 本地玩家代理 / +2.0 = 第一人称手部 /
    //   +3.0 = 第一人称自发光手部 / +4.0 = 第三人称本地玩家 / +5.0 = 第三人称自发光本地玩家
    const bool thirdPersonLocalPlayer = source[0].pad1 > 3.5f;
    const bool handBatch = !thirdPersonLocalPlayer && source[0].pad1 > 1.5f;
    const bool handEmissive = handBatch && source[0].pad1 > 2.5f;
    const bool localPlayerProxy =
        !thirdPersonLocalPlayer && !handBatch && source[0].pad1 > 0.5f;
    if(thirdPersonLocalPlayer)
    {
        g_thirdPersonPlayerSeenThisFrame = true;
    }
    std::vector<Vertex>& target = handBatch
        ? g_handFrameVertices
        : (localPlayerProxy ? g_localPlayerFrameVertices : g_entityFrameVertices);
    std::vector<float>& motionTarget = handBatch
        ? g_handFrameMotion
        : (localPlayerProxy ? g_localPlayerFrameMotion : g_entityFrameMotion);
    const size_t oldSize = target.size();
    target.resize(
        oldSize + static_cast<size_t>(vertexCount)
    );
    motionTarget.resize(
        (oldSize + static_cast<size_t>(vertexCount)) * 3u,
        0.0f
    );

    // Hand vertices are relative to the RT camera. World entities are relative to
    // Minecraft's capture origin and must stay anchored when the RT camera bobs.
    const float originX = handBatch ? g_dynamicCaptureCameraX : g_entityCaptureOrigin[0];
    const float originY = handBatch ? g_dynamicCaptureCameraY : g_entityCaptureOrigin[1];
    const float originZ = handBatch ? g_dynamicCaptureCameraZ : g_entityCaptureOrigin[2];
    for(int index = 0; index < vertexCount; ++index)
    {
        Vertex vertex = source[index];
        vertex.x += originX;
        vertex.y += originY;
        vertex.z += originZ;
        vertex.materialId = 0.0f;
        if(handBatch)
        {
            vertex.pad1 = handEmissive ? -1.0f : 0.0f;
        }
        else if(localPlayerProxy)
        {
            vertex.pad1 = 0.0f;
        }
        else if(thirdPersonLocalPlayer)
        {
            vertex.pad1 = (vertex.pad1 > 4.5f) ? -1.0f : 0.0f;
        }
        const float incomingPad2 = source[index].pad2;
        const float classFraction =
            incomingPad2 > 0.0f
                ? incomingPad2 - std::floor(incomingPad2)
                : 0.0f;
        // 2026-11-26：pad2 == 0 是 Java 侧显式声明的「图集材质」批次（掉落物/展示框物品/
        // 手持物/活塞方块等，Sampler0 = 方块图集）。保持 0 ⇒ rchit/rahit 的 encodedTextureSlot
        // 为 0 ⇒ 走地形材质路径（blockAtlas + LabPBR _n/_s + POM），资源包的物品 PBR 才生效；
        // 其余实体贴图照旧写成 textureSlot + class/32。
        vertex.pad2 = incomingPad2 > 0.0f
            ? static_cast<float>(textureSlot) + classFraction
            : 0.0f;
        target[oldSize + static_cast<size_t>(index)] = vertex;

        if(motionSource != nullptr)
        {
            const size_t motionIndex =
                (oldSize + static_cast<size_t>(index)) * 3u;
            motionTarget[motionIndex + 0u] = motionSource[index * 3 + 0];
            motionTarget[motionIndex + 1u] = motionSource[index * 3 + 1];
            motionTarget[motionIndex + 2u] = motionSource[index * 3 + 2];
        }
    }
}

// 2026-11-12：实体层分桶（ORION_ENTITY_LAYER_BUCKETS，默认 1 = 逐位保持旧行为）。
//
// 一个桶 = 一个独立的 g_chunkMeshes 条目 = 一个独立 BLAS。按 textureSlot 取模分桶，
// 这样"转动的那一件物品"只会脏自己那一桶。
namespace
{
uint32_t entityLayerBuckets()
{
    static const uint32_t value = []()
    {
        const char* raw = std::getenv("ORION_ENTITY_LAYER_BUCKETS");
        long parsed = raw ? std::strtol(raw, nullptr, 10) : 8L;

        if(parsed < 1L)
        {
            parsed = 1L;
        }
        if(parsed > static_cast<long>(ENTITY_RT_LAYER_MAX_BUCKETS))
        {
            parsed = static_cast<long>(ENTITY_RT_LAYER_MAX_BUCKETS);
        }

        return static_cast<uint32_t>(parsed);
    }();

    return value;
}

// 返回 true = 至少一个桶变了（调用方需要置 g_entityRebuildRequested）。
bool updateEntityLayerBucketed()
{
    const uint32_t buckets = entityLayerBuckets();

    static std::vector<std::vector<Vertex>> sVerts(ENTITY_RT_LAYER_MAX_BUCKETS);
    static std::vector<std::vector<float>> sMotion(ENTITY_RT_LAYER_MAX_BUCKETS);
    static uint64_t sHash[ENTITY_RT_LAYER_MAX_BUCKETS] = {};
    static bool sHashValid[ENTITY_RT_LAYER_MAX_BUCKETS] = {};
    static size_t sCount[ENTITY_RT_LAYER_MAX_BUCKETS] = {};

    for(uint32_t b = 0u; b < buckets; ++b)
    {
        sVerts[b].clear();
        sMotion[b].clear();
    }

    const size_t count = g_entityFrameVertices.size();
    const size_t motionCount = g_entityFrameMotion.size();
    const size_t triVertCount = (count / 3u) * 3u;

    for(size_t i = 0u; i < triVertCount; i += 3u)
    {
        const int slot = static_cast<int>(g_entityFrameVertices[i].pad2);
        const uint32_t bucket = slot > 0
            ? (static_cast<uint32_t>(slot) % buckets)
            : 0u;

        auto& dstVerts = sVerts[bucket];
        auto& dstMotion = sMotion[bucket];
        for(size_t v = 0u; v < 3u; ++v)
        {
            const size_t idx = i + v;
            dstVerts.push_back(g_entityFrameVertices[idx]);

            const size_t base = idx * 3u;
            if(base + 2u < motionCount)
            {
                dstMotion.push_back(g_entityFrameMotion[base + 0u]);
                dstMotion.push_back(g_entityFrameMotion[base + 1u]);
                dstMotion.push_back(g_entityFrameMotion[base + 2u]);
            }
            else
            {
                dstMotion.push_back(0.0f);
                dstMotion.push_back(0.0f);
                dstMotion.push_back(0.0f);
            }
        }
    }

    bool anyChanged = false;

    for(uint32_t b = 0u; b < buckets; ++b)
    {
        const uint64_t key = entityRtBucketKey(b);
        const uint64_t hash = hashVertexPayload(sVerts[b]);
        const size_t size = sVerts[b].size();

        const auto it = g_chunkMeshes.find(key);
        const bool changed =
            it == g_chunkMeshes.end()
                ? size != 0u
                : !(sHashValid[b] && sHash[b] == hash && sCount[b] == size &&
                    it->second.size() == size);

        if(changed)
        {
            anyChanged = true;

            if(size == 0u)
            {
                if(it != g_chunkMeshes.end())
                {
                    g_chunkMeshes.erase(it);
                }
                sHashValid[b] = false;
            }
            else
            {
                std::vector<Vertex>& cached = g_chunkMeshes[key];
                cached.swap(sVerts[b]);
                sHash[b] = hash;
                sHashValid[b] = true;
                sCount[b] = size;
            }
        }

        // motion 必须跟着桶一起发，否则 MV 会错层
        const bool motionReset =
            publishDynamicLayerMotion(key, sMotion[b], size, changed);
        if(changed || motionReset)
        {
            g_dirtyDynamicClassKeys.insert(key);
            g_dirtySectionKeys.insert(key & SPATIAL_SECTION_KEY_MASK);
        }
        anyChanged = anyChanged || motionReset;
    }

    g_entityFrameVertices.clear();
    g_entityFrameMotion.clear();

    return anyChanged;
}
}  // namespace

extern "C"
JNIEXPORT void JNICALL Java_com_example_vulkan_NativeVulkan_endEntityFrame(
    JNIEnv*,
    jclass
)
{
    std::lock_guard<std::timed_mutex> lock(g_chunkMutex);
    if(!g_entityFrameOpen)
    {
        return;
    }

    g_entityFrameOpen = false;

    // =====================================================
    // 2026-11-12 实例化第 2 步的**自检**：ORION_ENTITY_INSTANCE_TEST=N（N>=2）。
    //
    // 用现有实体层几何做端到端验证：登记 N 组"单位矩阵 + 沿 X 每 2 格偏移"的实例变换，
    // 实体应当被复制成 N 份。能复制 ⇒ 实例矩阵链路（C++ → TLAS → rchit 的
    // gl_ObjectToWorldEXT）整条是通的；否则问题就定位在这一段。
    // 默认不设 = 不注册 = 完全走原来的单实例单位矩阵路径。
    // =====================================================
    {
        static const int sInstanceTestCopies = []()
        {
            const char* raw = std::getenv("ORION_ENTITY_INSTANCE_TEST");
            int parsed = raw ? std::atoi(raw) : 0;

            if(parsed < 0)
            {
                parsed = 0;
            }
            if(parsed > 8)
            {
                parsed = 8;
            }

            return parsed;
        }();

        if(sInstanceTestCopies >= 2)
        {
            std::vector<float>& transforms =
                g_entityMeshInstances[ENTITY_RT_LAYER_KEY];

            if(transforms.size() != static_cast<size_t>(sInstanceTestCopies) * 12u)
            {
                transforms.clear();
                transforms.reserve(static_cast<size_t>(sInstanceTestCopies) * 12u);

                for(int copy = 0; copy < sInstanceTestCopies; ++copy)
                {
                    const float offsetX = static_cast<float>(copy) * 2.0f;

                    transforms.push_back(1.0f);
                    transforms.push_back(0.0f);
                    transforms.push_back(0.0f);
                    transforms.push_back(offsetX);

                    transforms.push_back(0.0f);
                    transforms.push_back(1.0f);
                    transforms.push_back(0.0f);
                    transforms.push_back(0.0f);

                    transforms.push_back(0.0f);
                    transforms.push_back(0.0f);
                    transforms.push_back(1.0f);
                    transforms.push_back(0.0f);
                }

                // ⚠ 必须同时置 worldGeometryDirty：Frame.cpp 只在
                // `g_worldGeometryDirty` 为真时才去看 entityRebuildRequested。
                // 只置后者 ⇒ 静态场景（实体哈希不变）下永远不重建 ⇒ 实例永远不生效。
                g_worldGeometryDirty.store(true, std::memory_order_release);
                g_entityRebuildRequested.store(true, std::memory_order_release);
                RTLog(
                    "[INSTANCE TEST] entity layer x" +
                    std::to_string(sInstanceTestCopies)
                );
            }

            // 注册可能早于实体层几何出现（进世界头几帧），所以前若干帧持续置脏，
            // 保证至少触发一次带实例的 TLAS 重建。仅自检路径。
            static int sInstanceTestBootFrames = 0;
            if(sInstanceTestBootFrames < 60)
            {
                ++sInstanceTestBootFrames;
                g_worldGeometryDirty.store(true, std::memory_order_release);
                g_entityRebuildRequested.store(true, std::memory_order_release);
            }
        }
    }

    // #16 探针：帧间隔 24-93ms 而 recordFrameCommand 只 1-12ms，怀疑点在
    // Java→JNI 每帧全量 FNV。此计时只在超过 3ms 时打 [PERF L10 STALL]，
    // 不超 = 该嫌疑排除。
    // 2026-11-12：分桶模式（>1）下实体层由 updateEntityLayerBucketed 全权处理：
    // 它自己按桶算哈希、按桶更新 g_chunkMeshes、按桶发 motion，所以这里跳过整层哈希。
    const bool useBuckets = entityLayerBuckets() > 1u;
    const bool bucketChanged = useBuckets ? updateEntityLayerBucketed() : false;

    uint64_t entityFrameHash = 0u;
    uint64_t localPlayerFrameHash = 0u;
    uint64_t handFrameHash = 0u;
    // 2026-11-23 CPU批①：开关打开时不再算整层哈希，改为与缓存层逐字节判等。
    bool entitySameByBytes = false;
    bool localPlayerSameByBytes = false;
    bool handSameByBytes = false;
    if constexpr(CPUPERF_ENTITY_MEMCMP_CHANGE)
    {
        PerfL10StallTimer compareTimer("entityFrameVertexCompare");
        (void)compareTimer;

        const auto cachedEntity = g_chunkMeshes.find(ENTITY_RT_LAYER_KEY);
        const auto cachedLocalPlayer = g_chunkMeshes.find(LOCAL_PLAYER_RT_LAYER_KEY);
        const auto cachedHand = g_chunkMeshes.find(HAND_RT_LAYER_KEY);

        entitySameByBytes =
            !useBuckets &&
            cachedEntity != g_chunkMeshes.end() &&
            sameVertexPayloadParallel(cachedEntity->second, g_entityFrameVertices);
        localPlayerSameByBytes =
            cachedLocalPlayer != g_chunkMeshes.end() &&
            sameVertexPayloadParallel(cachedLocalPlayer->second, g_localPlayerFrameVertices);
        handSameByBytes =
            cachedHand != g_chunkMeshes.end() &&
            sameVertexPayloadParallel(cachedHand->second, g_handFrameVertices);
    }
    else
    {
    PERF_L10_TIME_STALL("entityFrameVertexHash", {
        entityFrameHash = useBuckets ? 0u : hashVertexPayload(g_entityFrameVertices);
        localPlayerFrameHash = hashVertexPayload(g_localPlayerFrameVertices);
        handFrameHash = hashVertexPayload(g_handFrameVertices);
    });
    }

    const auto currentEntity = g_chunkMeshes.find(ENTITY_RT_LAYER_KEY);
    const auto currentLocalPlayer = g_chunkMeshes.find(LOCAL_PLAYER_RT_LAYER_KEY);
    const bool entityChanged = useBuckets
        ? false
        : (currentEntity == g_chunkMeshes.end()
            ? !g_entityFrameVertices.empty()
            : !(CPUPERF_ENTITY_MEMCMP_CHANGE
                ? entitySameByBytes
                : (g_entityCachedHashValid &&
                   g_entityCachedHash == entityFrameHash &&
                   currentEntity->second.size() == g_entityFrameVertices.size())));
    const bool localPlayerChanged = currentLocalPlayer == g_chunkMeshes.end()
        ? !g_localPlayerFrameVertices.empty()
        : !(CPUPERF_ENTITY_MEMCMP_CHANGE
            ? localPlayerSameByBytes
            : (g_localPlayerCachedHashValid &&
               g_localPlayerCachedHash == localPlayerFrameHash &&
               currentLocalPlayer->second.size() ==
                   g_localPlayerFrameVertices.size()));

    // 2026-11-06：手部层改为与实体层同口径的指纹判等。
    //
    // 旧写法是 `!g_handFrameVertices.empty()`（原注释称"顶点是相机相对的、每帧都在
    // 变"），但 uploadEntityBatch 在构造时已经把相机位置加回世界空间（见本文件的
    // `vertex.x += g_dynamicCaptureCameraX`），所以"相机不动 + 手部动画静止"（站立、
    // 看物品栏、AFK、暂停）时这一层的世界坐标逐位不变，指纹必然命中。
    // 而 handChanged 会把 g_entityRebuildRequested 置真（见下方 requestRebuild 段），
    // Frame.cpp 的帧首又让它**绕过** 10 帧静默窗直接 rebuildWorldGeometry(24) ⇒
    // 手里有东西时整轮世界几何重建退化成每帧执行（全部段遍历 + 全量 sort +
    // role 表重写 + TLAS 全量 BUILD）。判等成本：手部顶点只有几十~几百个，
    // FNV 8 字节步进 < 20µs。
    const auto currentHand = g_chunkMeshes.find(HAND_RT_LAYER_KEY);
    const bool handChanged = currentHand == g_chunkMeshes.end()
        ? !g_handFrameVertices.empty()
        : !(CPUPERF_ENTITY_MEMCMP_CHANGE
            ? handSameByBytes
            : (g_handCachedHashValid &&
               g_handCachedHash == handFrameHash &&
               currentHand->second.size() == g_handFrameVertices.size()));

    // 观测（2026-11-06）：每 300 次 endEntityFrame 打一行手部层判等命中率。
    // 走 RTLog（缓冲、不 flush、不 fprintf），稳态开销可忽略；只用来确认这次改动
    // 是否真的把"每帧全量重建"变成了"静止时跳过"。
    {
        static uint32_t sHandProbeFrames = 0u;
        static uint32_t sHandProbeChanged = 0u;

        ++sHandProbeFrames;
        if(handChanged)
        {
            ++sHandProbeChanged;
        }

        if(sHandProbeFrames >= 300u)
        {
            RTLog(
                "[HAND LAYER] frames=" + std::to_string(sHandProbeFrames) +
                " changed=" + std::to_string(sHandProbeChanged) +
                " unchanged=" +
                std::to_string(sHandProbeFrames - sHandProbeChanged));
            sHandProbeFrames = 0u;
            sHandProbeChanged = 0u;
        }
    }

    // 分桶模式下 motion 已由 updateEntityLayerBucketed 按桶发布
    const bool entityMotionReset = useBuckets
        ? false
        : publishDynamicLayerMotion(
            ENTITY_RT_LAYER_KEY,
            g_entityFrameMotion,
            g_entityFrameVertices.size(),
            entityChanged
        );
    const bool localPlayerMotionReset =
        publishDynamicLayerMotion(
            LOCAL_PLAYER_RT_LAYER_KEY,
            g_localPlayerFrameMotion,
            g_localPlayerFrameVertices.size(),
            localPlayerChanged
        );
    const bool handMotionReset =
        publishDynamicLayerMotion(
            HAND_RT_LAYER_KEY,
            g_handFrameMotion,
            g_handFrameVertices.size(),
            handChanged
        );

    const bool changed =
        bucketChanged ||
        entityChanged ||
        localPlayerChanged ||
        handChanged ||
        entityMotionReset ||
        localPlayerMotionReset ||
        handMotionReset;

    if(
        !changed &&
        !g_localPlayerASUpdatePending &&
        !g_dynamicRTASUpdatePending
    )
    {
        return;
    }

    if(entityChanged)
    {
        if(g_entityFrameVertices.empty())
        {
            g_chunkMeshes.erase(ENTITY_RT_LAYER_KEY);
            g_entityCachedHashValid = false;
        }
        else
        {
            std::vector<Vertex>& cached =
                g_chunkMeshes[ENTITY_RT_LAYER_KEY];
            cached.swap(g_entityFrameVertices);

            g_entityCachedHash = entityFrameHash;
            g_entityCachedHashValid = true;

            g_entityFrameVertices.clear();
        }
    }

    if(localPlayerChanged)
    {
        if(g_localPlayerFrameVertices.empty())
        {
            g_chunkMeshes.erase(LOCAL_PLAYER_RT_LAYER_KEY);
            g_localPlayerCachedHashValid = false;
        }
        else
        {
            std::vector<Vertex>& cached =
                g_chunkMeshes[LOCAL_PLAYER_RT_LAYER_KEY];
            cached.swap(g_localPlayerFrameVertices);

            g_localPlayerCachedHash = localPlayerFrameHash;
            g_localPlayerCachedHashValid = true;

            g_localPlayerFrameVertices.clear();
        }
    }

    if(handChanged)
    {
        if(g_handFrameVertices.empty())
        {
            // 手部层消失（切第三人称 / 打开物品栏）：旧写法会把上一次的几何永远
            // 留在表里，现在与实体层同口径地删掉。
            g_chunkMeshes.erase(HAND_RT_LAYER_KEY);
            g_handCachedHashValid = false;
        }
        else
        {
            std::vector<Vertex>& cached = g_chunkMeshes[HAND_RT_LAYER_KEY];
            cached.swap(g_handFrameVertices);

            g_handCachedHash = handFrameHash;
            g_handCachedHashValid = true;
        }

        g_handFrameVertices.clear();
    }

    if(!useBuckets && (entityChanged || entityMotionReset))
    {
        g_dirtyDynamicClassKeys.insert(ENTITY_RT_LAYER_KEY);
    }
    if(localPlayerChanged || localPlayerMotionReset)
    {
        g_dirtyDynamicClassKeys.insert(LOCAL_PLAYER_RT_LAYER_KEY);
    }
    if(handChanged || handMotionReset)
    {
        g_dirtyDynamicClassKeys.insert(HAND_RT_LAYER_KEY);
    }

    bool requestRebuild =
        requestDynamicRTASRebuild(bucketChanged || entityChanged || entityMotionReset);
    const bool handDirtyNow = handChanged || handMotionReset;
    const bool thirdPersonImmediate =
        g_thirdPersonPlayerSeenThisFrame &&
        (bucketChanged || entityChanged || entityMotionReset);

    if(handDirtyNow)
    {
        g_dirtySectionKeys.insert(ENTITY_RT_SPATIAL_KEY);
        markWorldGeometryDirty(false);
        g_handRebuildRequested.store(true, std::memory_order_release);
    }
    if(thirdPersonImmediate)
    {
        requestRebuild = true;
        g_thirdPersonImmediateRebuild.store(true, std::memory_order_release);
    }
    if(localPlayerChanged || localPlayerMotionReset)
    {
        g_localPlayerASUpdatePending = true;
    }

    bool localPlayerDueNow = false;
    if(g_localPlayerASUpdatePending)
    {
        const bool firstUpdate =
            g_lastLocalPlayerASUpdateFrame == UINT64_MAX;
        const bool updateDue =
            firstUpdate ||
            g_perfL10FrameSerial >=
                g_lastLocalPlayerASUpdateFrame +
                LOCAL_PLAYER_AS_UPDATE_INTERVAL;
        if(updateDue)
        {
            requestRebuild = true;
            localPlayerDueNow = true;
            g_localPlayerASUpdatePending = false;
            g_lastLocalPlayerASUpdateFrame = g_perfL10FrameSerial;
        }
    }

    if(requestRebuild &&
       (localPlayerChanged || g_localPlayerASUpdatePending))
    {
        localPlayerDueNow = true;
        g_localPlayerASUpdatePending = false;
        g_lastLocalPlayerASUpdateFrame = g_perfL10FrameSerial;
    }

    if(requestRebuild)
    {
        if(!useBuckets || localPlayerDueNow)
        {
            g_dirtySectionKeys.insert(ENTITY_RT_SPATIAL_KEY);
        }
        markWorldGeometryDirty(false);
        g_entityRebuildRequested.store(true, std::memory_order_release);
    }
}

extern "C"
JNIEXPORT void JNICALL Java_com_example_vulkan_NativeVulkan_updateEntityTexture(
    JNIEnv*,
    jclass,
    jint textureSlot,
    jlong imageView,
    jlong sampler
)
{
    if(
        textureSlot < 1 ||
        textureSlot > static_cast<jint>(ENTITY_RT_TEXTURE_SLOT_COUNT) ||
        imageView == 0 ||
        sampler == 0
    )
    {
        return;
    }

    const uint32_t slot = static_cast<uint32_t>(textureSlot - 1);
    const VkImageView newView = reinterpret_cast<VkImageView>(imageView);
    const VkSampler newSampler = reinterpret_cast<VkSampler>(sampler);

    if(
        g_entityTextureViews[slot] != newView ||
        g_entityTextureSamplers[slot] != newSampler
    )
    {
        g_entityTextureViews[slot] = newView;
        g_entityTextureSamplers[slot] = newSampler;
        g_entityTexturesDirty = true;
    }
}

extern "C"
JNIEXPORT void JNICALL Java_com_example_vulkan_NativeVulkan_updateEntityPbrTexture(
    JNIEnv*,
    jclass,
    jint textureSlot,
    jlong normalView,
    jlong normalSampler,
    jlong specularView,
    jlong specularSampler
)
{
    if(
        textureSlot < 1 ||
        textureSlot > static_cast<jint>(ENTITY_RT_TEXTURE_SLOT_COUNT)
    )
    {
        return;
    }

    const uint32_t slot = static_cast<uint32_t>(textureSlot - 1);
    const VkImageView newNormalView = reinterpret_cast<VkImageView>(normalView);
    const VkSampler newNormalSampler = reinterpret_cast<VkSampler>(normalSampler);
    const VkImageView newSpecularView = reinterpret_cast<VkImageView>(specularView);
    const VkSampler newSpecularSampler = reinterpret_cast<VkSampler>(specularSampler);

    if(
        g_entityNormalViews[slot] != newNormalView ||
        g_entityNormalSamplers[slot] != newNormalSampler ||
        g_entitySpecularViews[slot] != newSpecularView ||
        g_entitySpecularSamplers[slot] != newSpecularSampler
    )
    {
        g_entityNormalViews[slot] = newNormalView;
        g_entityNormalSamplers[slot] = newNormalSampler;
        g_entitySpecularViews[slot] = newSpecularView;
        g_entitySpecularSamplers[slot] = newSpecularSampler;
        g_entityPbrTexturesDirty = true;
    }
}
