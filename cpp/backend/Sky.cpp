// Orion backend — Sky module (Full Physical Hillaire 2020 4-LUT System).
// 2026-12-01: Removed Bruneton; added runtime medium re-bake & 3D Aerial Perspective LUT.

#include "OrionInternal.h"
#include "TrackingHooks.h"

VkImage g_hilTransmittanceImage = VK_NULL_HANDLE;
VkDeviceMemory g_hilTransmittanceMemory = VK_NULL_HANDLE;
VkImageView g_hilTransmittanceView = VK_NULL_HANDLE;

VkImage g_hilMultiScatterImage = VK_NULL_HANDLE;
VkDeviceMemory g_hilMultiScatterMemory = VK_NULL_HANDLE;
VkImageView g_hilMultiScatterView = VK_NULL_HANDLE;

VkImage g_skyAerialImage = VK_NULL_HANDLE;
VkDeviceMemory g_skyAerialMemory = VK_NULL_HANDLE;
VkImageView g_skyAerialView = VK_NULL_HANDLE;
VkImageLayout g_skyAerialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

VkSampler g_hilLutSampler = VK_NULL_HANDLE;
VkDescriptorSetLayout g_hilLutSetLayout = VK_NULL_HANDLE;
VkDescriptorSetLayout g_skyAerialSetLayout = VK_NULL_HANDLE;
VkDescriptorPool g_hilLutDescriptorPool = VK_NULL_HANDLE;
VkDescriptorSet g_hilTransmittanceSet = VK_NULL_HANDLE;
VkDescriptorSet g_hilMultiScatterSet = VK_NULL_HANDLE;
VkDescriptorSet g_skyAerialSet = VK_NULL_HANDLE;
VkPipelineLayout g_hilTransmittancePipelineLayout = VK_NULL_HANDLE;
VkPipelineLayout g_hilMultiScatterPipelineLayout = VK_NULL_HANDLE;
VkPipelineLayout g_skyAerialPipelineLayout = VK_NULL_HANDLE;
VkPipeline g_hilTransmittancePipeline = VK_NULL_HANDLE;
VkPipeline g_hilMultiScatterPipeline = VK_NULL_HANDLE;
VkPipeline g_skyAerialPipeline = VK_NULL_HANDLE;

void updateSkyAtmosphereStarMapDescriptor()
{
    if(g_skyAtmosphereDescriptorSet == VK_NULL_HANDLE)
    {
        return;
    }
    VkDescriptorImageInfo starMapInfo{};
    starMapInfo.imageView = g_starMapTextureView != VK_NULL_HANDLE
        ? g_starMapTextureView : g_atlasImageView;
    starMapInfo.sampler = g_starMapTextureSampler != VK_NULL_HANDLE
        ? g_starMapTextureSampler : g_atlasSampler;
    starMapInfo.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

    VkWriteDescriptorSet write{ VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET };
    write.dstSet = g_skyAtmosphereDescriptorSet;
    write.dstBinding = 6u;
    write.descriptorCount = 1u;
    write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    write.pImageInfo = &starMapInfo;
    vkUpdateDescriptorSets(g_device, 1u, &write, 0u, nullptr);
}

void updateSkyAtmosphereEndSkyAtlasDescriptor()
{
    if(g_skyAtmosphereDescriptorSet == VK_NULL_HANDLE)
    {
        return;
    }
    VkDescriptorImageInfo endSkyAtlasInfo{};
    endSkyAtlasInfo.imageView = g_endSkyAtlasView != VK_NULL_HANDLE
        ? g_endSkyAtlasView : g_atlasImageView;
    endSkyAtlasInfo.sampler = g_endSkyAtlasSampler != VK_NULL_HANDLE
        ? g_endSkyAtlasSampler : g_atlasSampler;
    endSkyAtlasInfo.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

    VkWriteDescriptorSet write{ VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET };
    write.dstSet = g_skyAtmosphereDescriptorSet;
    write.dstBinding = 7u;
    write.descriptorCount = 1u;
    write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    write.pImageInfo = &endSkyAtlasInfo;
    vkUpdateDescriptorSets(g_device, 1u, &write, 0u, nullptr);
}

void updateSkyRayDescriptors()
{
    if(g_rayTracingDescriptorSet == VK_NULL_HANDLE ||
       g_skyScatteringView == VK_NULL_HANDLE ||
       g_hilTransmittanceView == VK_NULL_HANDLE ||
       g_skyAerialView == VK_NULL_HANDLE ||
       g_skyAtmosphereSampler == VK_NULL_HANDLE ||
       g_hilLutSampler == VK_NULL_HANDLE)
    {
        return;
    }

    VkDescriptorImageInfo infos[3]{};
    infos[0].sampler = g_skyAtmosphereSampler;
    infos[0].imageView = g_skyScatteringView;
    infos[0].imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    infos[1].sampler = g_hilLutSampler;
    infos[1].imageView = g_hilTransmittanceView;
    infos[1].imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    infos[2].sampler = g_hilLutSampler;
    infos[2].imageView = g_skyAerialView;
    infos[2].imageLayout = VK_IMAGE_LAYOUT_GENERAL;

    VkWriteDescriptorSet writes[3]{};
    const uint32_t dstBindings[3] = { 42u, 43u, 102u };
    for(uint32_t i = 0u; i < 3u; ++i)
    {
        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet = g_rayTracingDescriptorSet;
        writes[i].dstBinding = dstBindings[i];
        writes[i].descriptorCount = 1u;
        writes[i].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        writes[i].pImageInfo = &infos[i];
    }
    vkUpdateDescriptorSets(g_device, 3u, writes, 0u, nullptr);
}

namespace
{
constexpr uint32_t HIL_TRANSMITTANCE_W = 256u;
constexpr uint32_t HIL_TRANSMITTANCE_H = 64u;
constexpr uint32_t HIL_MULTISCATTER_W = 32u;
constexpr uint32_t HIL_MULTISCATTER_H = 32u;
constexpr uint32_t HIL_AERIAL_W = 32u;
constexpr uint32_t HIL_AERIAL_H = 32u;
constexpr uint32_t HIL_AERIAL_D = 32u;

void createHillaireLutImage(
    VkImage& image,
    VkDeviceMemory& memory,
    VkImageView& view,
    VkImageType imageType,
    VkImageViewType viewType,
    uint32_t width,
    uint32_t height,
    uint32_t depth,
    const char* label)
{
    VkImageCreateInfo imageInfo{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    imageInfo.imageType = imageType;
    imageInfo.format = VK_FORMAT_R16G16B16A16_SFLOAT;
    imageInfo.extent = { width, height, depth };
    imageInfo.mipLevels = 1u;
    imageInfo.arrayLayers = 1u;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    check(vkCreateImage(g_device, &imageInfo, nullptr, &image), label);

    VkMemoryRequirements requirements{};
    vkGetImageMemoryRequirements(g_device, image, &requirements);
    VkMemoryAllocateInfo allocation{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    allocation.allocationSize = requirements.size;
    allocation.memoryTypeIndex = findMemoryType(g_physicalDevice,
        requirements.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    check(vkAllocateMemory(g_device, &allocation, nullptr, &memory), label);
    check(vkBindImageMemory(g_device, image, memory, 0u), label);

    VkImageViewCreateInfo viewInfo{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    viewInfo.image = image;
    viewInfo.viewType = viewType;
    viewInfo.format = VK_FORMAT_R16G16B16A16_SFLOAT;
    viewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    viewInfo.subresourceRange.levelCount = 1u;
    viewInfo.subresourceRange.layerCount = 1u;
    check(vkCreateImageView(g_device, &viewInfo, nullptr, &view), label);
}

VkPipeline createHillaireLutPipeline(
    const char* spvPath,
    VkPipelineLayout layout,
    const char* label)
{
    const std::vector<uint8_t> code = loadSpv(spvPath);
    VkShaderModule shader = createShaderModule(g_device, code);
    VkPipeline pipeline = VK_NULL_HANDLE;
    try
    {
        VkPipelineShaderStageCreateInfo stage{
            VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO};
        stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        stage.module = shader;
        stage.pName = "main";
        VkComputePipelineCreateInfo pipelineInfo{
            VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
        pipelineInfo.stage = stage;
        pipelineInfo.layout = layout;
        check(vkCreateComputePipelines(g_device, getSharedPipelineCache(), 1u,
            &pipelineInfo, nullptr, &pipeline), label);
    }
    catch(...)
    {
        vkDestroyShaderModule(g_device, shader, nullptr);
        throw;
    }
    vkDestroyShaderModule(g_device, shader, nullptr);
    return pipeline;
}

void recordHillaireLutBakeInternal(VkCommandBuffer cmd, bool initialUndefined)
{
    VkImageMemoryBarrier toWrite[2]{};
    for(int i = 0; i < 2; ++i)
    {
        toWrite[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        toWrite[i].oldLayout = initialUndefined ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_GENERAL;
        toWrite[i].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        toWrite[i].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        toWrite[i].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        toWrite[i].srcAccessMask = initialUndefined ? 0u : VK_ACCESS_SHADER_READ_BIT;
        toWrite[i].dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        toWrite[i].subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u };
    }
    toWrite[0].image = g_hilTransmittanceImage;
    toWrite[1].image = g_hilMultiScatterImage;
    vkCmdPipelineBarrier(cmd,
        initialUndefined ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
            : (VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT),
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0u, 0u, nullptr, 0u, nullptr,
        2u, toWrite);

    // 1) Transmittance LUT (256x64)
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, g_hilTransmittancePipeline);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
        g_hilTransmittancePipelineLayout, 0u, 1u, &g_hilTransmittanceSet, 0u, nullptr);
    vkCmdDispatch(cmd,
        (HIL_TRANSMITTANCE_W + 7u) / 8u,
        (HIL_TRANSMITTANCE_H + 7u) / 8u, 1u);

    // 2) Barrier Transmittance -> MultiScatter
    VkImageMemoryBarrier msRead{};
    msRead.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    msRead.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    msRead.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    msRead.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    msRead.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    msRead.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    msRead.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    msRead.image = g_hilTransmittanceImage;
    msRead.subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0u, 0u, nullptr, 0u, nullptr,
        1u, &msRead);

    // 3) Multi-Scattering LUT (32x32 groups of 1x1x64 threads with LDS reduction)
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, g_hilMultiScatterPipeline);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
        g_hilMultiScatterPipelineLayout, 0u, 1u, &g_hilMultiScatterSet, 0u, nullptr);
    vkCmdDispatch(cmd, HIL_MULTISCATTER_W, HIL_MULTISCATTER_H, 1u);

    // 4) Final barrier for consumers (SkyView, Aerial, Clouds, RT)
    VkImageMemoryBarrier toSample[2]{};
    toSample[0].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    toSample[0].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    toSample[0].newLayout = VK_IMAGE_LAYOUT_GENERAL;
    toSample[0].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toSample[0].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toSample[0].srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    toSample[0].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    toSample[0].image = g_hilTransmittanceImage;
    toSample[0].subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u };
    toSample[1] = toSample[0];
    toSample[1].image = g_hilMultiScatterImage;
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
        0u, 0u, nullptr, 0u, nullptr, 2u, toSample);
}

void recordAerialLutInternal(VkCommandBuffer cmd)
{
    if(g_skyAerialPipeline == VK_NULL_HANDLE || g_skyAerialImage == VK_NULL_HANDLE)
    {
        return;
    }

    VkImageMemoryBarrier toWrite{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    toWrite.oldLayout = g_skyAerialLayout;
    toWrite.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    toWrite.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toWrite.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toWrite.srcAccessMask = (g_skyAerialLayout == VK_IMAGE_LAYOUT_UNDEFINED)
        ? 0u : VK_ACCESS_SHADER_READ_BIT;
    toWrite.dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    toWrite.image = g_skyAerialImage;
    toWrite.subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u };
    vkCmdPipelineBarrier(cmd,
        (g_skyAerialLayout == VK_IMAGE_LAYOUT_UNDEFINED)
            ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
            : (VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT),
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0u, 0u, nullptr, 0u, nullptr, 1u, &toWrite);
    g_skyAerialLayout = VK_IMAGE_LAYOUT_GENERAL;

    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, g_skyAerialPipeline);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
        g_skyAerialPipelineLayout, 0u, 1u, &g_skyAerialSet, 0u, nullptr);
    vkCmdDispatch(cmd, (HIL_AERIAL_W + 7u) / 8u, (HIL_AERIAL_H + 7u) / 8u, 1u);

    VkImageMemoryBarrier toRead{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    toRead.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    toRead.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    toRead.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toRead.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toRead.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    toRead.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    toRead.image = g_skyAerialImage;
    toRead.subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 1u, 0u, 1u };
    vkCmdPipelineBarrier(cmd,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0u, 0u, nullptr, 0u, nullptr, 1u, &toRead);
}

// Dirty-tracking state for runtime LUTs
constexpr float SKY_LUT_PHASE_EPS = 3.2e-4f;
constexpr uint32_t SKY_LUT_MAX_STALE_FRAMES = 6u;

bool g_skyLutValid = false;
float g_skyLutPhase = 0.0f;
uint64_t g_skyLutParamHash = 0ull;
uint32_t g_skyLutStaleFrames = 0u;

bool g_atmoMediumValid = false;
uint64_t g_atmoMediumHash = 0ull;

uint64_t fnvFoldBytes(uint64_t hash, const void* data, size_t size)
{
    const unsigned char* bytes = static_cast<const unsigned char*>(data);
    for(size_t i = 0; i < size; ++i)
    {
        hash ^= static_cast<uint64_t>(bytes[i]);
        hash *= 1099511628211ull;
    }
    return hash;
}

uint64_t atmoMediumParamHash(const CameraUBO* ubo)
{
    uint64_t hash = 1469598103934665603ull;
    // Transmittance & MultiScatter depend on rayleigh, mieDensity, ozone, mieAbsRatio, groundAlbedo
    hash = fnvFoldBytes(hash, &ubo->atmoParams0[0], sizeof(float) * 2u);
    hash = fnvFoldBytes(hash, &ubo->atmoParams0[3], sizeof(float));
    hash = fnvFoldBytes(hash, &ubo->atmoParams2[0], sizeof(float) * 2u);
    return hash;
}

uint64_t skyLutParamHash(const CameraUBO* ubo)
{
    uint64_t hash = 1469598103934665603ull;
    hash = fnvFoldBytes(hash, ubo->skyParams, sizeof(ubo->skyParams));
    hash = fnvFoldBytes(hash, ubo->skyModelParams, sizeof(ubo->skyModelParams));
    hash = fnvFoldBytes(hash, ubo->weatherParams, sizeof(ubo->weatherParams));
    hash = fnvFoldBytes(hash, ubo->auroraParams, sizeof(ubo->auroraParams));
    hash = fnvFoldBytes(hash, ubo->moonParams, sizeof(ubo->moonParams));
    hash = fnvFoldBytes(hash, ubo->atmoParams0, sizeof(ubo->atmoParams0));
    hash = fnvFoldBytes(hash, ubo->atmoParams1, sizeof(ubo->atmoParams1));
    hash = fnvFoldBytes(hash, ubo->atmoParams2, sizeof(ubo->atmoParams2));
    return hash;
}

bool skyLutNeedsRebuild(const CameraUBO* ubo)
{
    if(!g_skyLutValid)
    {
        return true;
    }
    float phaseDelta = ubo->historyParamsPadding1 - g_skyLutPhase;
    phaseDelta -= std::floor(phaseDelta + 0.5f);
    if(std::fabs(phaseDelta) > SKY_LUT_PHASE_EPS)
    {
        return true;
    }
    if(skyLutParamHash(ubo) != g_skyLutParamHash)
    {
        return true;
    }
    const float rainAmount = std::fabs(ubo->weatherParams[0]);
    const float thunderAmount = std::fabs(ubo->weatherParams[1]);
    float auroraAmount = 0.0f;
    for(int i = 0; i < 4; ++i)
    {
        auroraAmount += std::fabs(ubo->auroraParams[i]);
    }
    if(rainAmount > 1.0e-3f || thunderAmount > 1.0e-3f || auroraAmount > 1.0e-3f)
    {
        return true;
    }
    if(g_skyLutStaleFrames + 1u >= SKY_LUT_MAX_STALE_FRAMES)
    {
        return true;
    }
    return false;
}
} // namespace

void createHillaireLutResources()
{
    if(g_hilTransmittanceImage != VK_NULL_HANDLE)
    {
        return;
    }

    createHillaireLutImage(g_hilTransmittanceImage, g_hilTransmittanceMemory,
        g_hilTransmittanceView, VK_IMAGE_TYPE_2D, VK_IMAGE_VIEW_TYPE_2D,
        HIL_TRANSMITTANCE_W, HIL_TRANSMITTANCE_H, 1u,
        "hillaire transmittance lut");
    createHillaireLutImage(g_hilMultiScatterImage, g_hilMultiScatterMemory,
        g_hilMultiScatterView, VK_IMAGE_TYPE_2D, VK_IMAGE_VIEW_TYPE_2D,
        HIL_MULTISCATTER_W, HIL_MULTISCATTER_H, 1u,
        "hillaire multiscatter lut");
    createHillaireLutImage(g_skyAerialImage, g_skyAerialMemory,
        g_skyAerialView, VK_IMAGE_TYPE_3D, VK_IMAGE_VIEW_TYPE_3D,
        HIL_AERIAL_W, HIL_AERIAL_H, HIL_AERIAL_D,
        "hillaire aerial perspective 3d lut");
    g_skyAerialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    VkSamplerCreateInfo samplerInfo{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    samplerInfo.magFilter = VK_FILTER_LINEAR;
    samplerInfo.minFilter = VK_FILTER_LINEAR;
    samplerInfo.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    samplerInfo.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.maxLod = 0.0f;
    check(vkCreateSampler(g_device, &samplerInfo, nullptr, &g_hilLutSampler),
        "hillaire lut sampler");

    // Layout 1: Transmittance & MultiScatter (0: storage out, 1: sampler trans, 2: CameraUBO)
    VkDescriptorSetLayoutBinding bindings[3]{};
    bindings[0] = { 0u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[1] = { 1u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[2] = { 2u, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    VkDescriptorSetLayoutCreateInfo layoutInfo{
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    layoutInfo.bindingCount = 3u;
    layoutInfo.pBindings = bindings;
    check(vkCreateDescriptorSetLayout(g_device, &layoutInfo, nullptr,
        &g_hilLutSetLayout), "hillaire lut set layout");

    // Layout 2: Aerial Perspective 3D (0: CameraUBO, 1: storage 3D, 2: trans, 3: multiscatter)
    VkDescriptorSetLayoutBinding aerialBindings[4]{};
    aerialBindings[0] = { 0u, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    aerialBindings[1] = { 1u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    aerialBindings[2] = { 2u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    aerialBindings[3] = { 3u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    VkDescriptorSetLayoutCreateInfo aerialLayoutInfo{
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    aerialLayoutInfo.bindingCount = 4u;
    aerialLayoutInfo.pBindings = aerialBindings;
    check(vkCreateDescriptorSetLayout(g_device, &aerialLayoutInfo, nullptr,
        &g_skyAerialSetLayout), "hillaire aerial set layout");

    VkDescriptorPoolSize poolSizes[3] = {
        { VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 3u },
        { VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 4u },
        { VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 3u }
    };
    VkDescriptorPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    poolInfo.maxSets = 3u;
    poolInfo.poolSizeCount = 3u;
    poolInfo.pPoolSizes = poolSizes;
    check(vkCreateDescriptorPool(g_device, &poolInfo, nullptr,
        &g_hilLutDescriptorPool), "hillaire lut descriptor pool");

    VkDescriptorSetLayout setLayouts[3] = {
        g_hilLutSetLayout, g_hilLutSetLayout, g_skyAerialSetLayout
    };
    VkDescriptorSet sets[3] = { VK_NULL_HANDLE, VK_NULL_HANDLE, VK_NULL_HANDLE };
    VkDescriptorSetAllocateInfo setAllocation{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    setAllocation.descriptorPool = g_hilLutDescriptorPool;
    setAllocation.descriptorSetCount = 3u;
    setAllocation.pSetLayouts = setLayouts;
    check(vkAllocateDescriptorSets(g_device, &setAllocation, sets),
        "hillaire lut descriptor sets");
    g_hilTransmittanceSet = sets[0];
    g_hilMultiScatterSet = sets[1];
    g_skyAerialSet = sets[2];

    VkDescriptorBufferInfo cameraInfo{};
    cameraInfo.buffer = g_cameraUboBuffer;
    cameraInfo.range = sizeof(CameraUBO);

    VkDescriptorImageInfo transStorage{};
    transStorage.imageView = g_hilTransmittanceView;
    transStorage.imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    VkDescriptorImageInfo transSampled{};
    transSampled.sampler = g_hilLutSampler;
    transSampled.imageView = g_hilTransmittanceView;
    transSampled.imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    VkDescriptorImageInfo msStorage{};
    msStorage.imageView = g_hilMultiScatterView;
    msStorage.imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    VkDescriptorImageInfo msSampled{};
    msSampled.sampler = g_hilLutSampler;
    msSampled.imageView = g_hilMultiScatterView;
    msSampled.imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    VkDescriptorImageInfo aerialStorage{};
    aerialStorage.imageView = g_skyAerialView;
    aerialStorage.imageLayout = VK_IMAGE_LAYOUT_GENERAL;

    VkWriteDescriptorSet writes[9] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_hilTransmittanceSet,
            0u, 0u, 1u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &transStorage, nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_hilTransmittanceSet,
            2u, 0u, 1u, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &cameraInfo, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_hilMultiScatterSet,
            0u, 0u, 1u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &msStorage, nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_hilMultiScatterSet,
            1u, 0u, 1u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &transSampled, nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_hilMultiScatterSet,
            2u, 0u, 1u, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &cameraInfo, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_skyAerialSet,
            0u, 0u, 1u, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &cameraInfo, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_skyAerialSet,
            1u, 0u, 1u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &aerialStorage, nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_skyAerialSet,
            2u, 0u, 1u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &transSampled, nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, g_skyAerialSet,
            3u, 0u, 1u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &msSampled, nullptr, nullptr }
    };
    vkUpdateDescriptorSets(g_device, 9u, writes, 0u, nullptr);

    VkPipelineLayoutCreateInfo pipelineLayoutInfo{
        VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    pipelineLayoutInfo.setLayoutCount = 1u;
    pipelineLayoutInfo.pSetLayouts = &g_hilLutSetLayout;
    check(vkCreatePipelineLayout(g_device, &pipelineLayoutInfo, nullptr,
        &g_hilTransmittancePipelineLayout), "hillaire transmittance pipeline layout");
    check(vkCreatePipelineLayout(g_device, &pipelineLayoutInfo, nullptr,
        &g_hilMultiScatterPipelineLayout), "hillaire multiscatter pipeline layout");

    pipelineLayoutInfo.pSetLayouts = &g_skyAerialSetLayout;
    check(vkCreatePipelineLayout(g_device, &pipelineLayoutInfo, nullptr,
        &g_skyAerialPipelineLayout), "hillaire aerial pipeline layout");

    g_hilTransmittancePipeline = createHillaireLutPipeline(
        "shaders/sky_hil_transmittance.comp.spv", g_hilTransmittancePipelineLayout,
        "hillaire transmittance pipeline");
    g_hilMultiScatterPipeline = createHillaireLutPipeline(
        "shaders/sky_hil_multiscatter.comp.spv", g_hilMultiScatterPipelineLayout,
        "hillaire multiscatter pipeline");
    g_skyAerialPipeline = createHillaireLutPipeline(
        "shaders/sky_aerial_lut.comp.spv", g_skyAerialPipelineLayout,
        "hillaire aerial pipeline");

    VkCommandBufferAllocateInfo allocation{
        VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    allocation.commandPool = g_rtCommandPool;
    allocation.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    allocation.commandBufferCount = 1u;
    VkCommandBuffer commandBuffer = VK_NULL_HANDLE;
    check(vkAllocateCommandBuffers(g_device, &allocation, &commandBuffer),
        "hillaire lut bake command buffer");
    VkCommandBufferBeginInfo beginInfo{
        VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    check(vkBeginCommandBuffer(commandBuffer, &beginInfo), "hillaire lut bake begin");
    recordHillaireLutBakeInternal(commandBuffer, true);
    recordAerialLutInternal(commandBuffer);
    check(vkEndCommandBuffer(commandBuffer), "hillaire lut bake end");
    VkSubmitInfo submitInfo{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submitInfo.commandBufferCount = 1u;
    submitInfo.pCommandBuffers = &commandBuffer;
    check(vkQueueSubmit(g_queue, 1u, &submitInfo, VK_NULL_HANDLE),
        "hillaire lut bake submit");
    check(vkQueueWaitIdle(g_queue), "hillaire lut bake wait");
    vkFreeCommandBuffers(g_device, g_rtCommandPool, 1u, &commandBuffer);

    const CameraUBO* ubo = static_cast<const CameraUBO*>(g_cameraUboMapped);
    if(ubo != nullptr)
    {
        g_atmoMediumHash = atmoMediumParamHash(ubo);
        g_atmoMediumValid = true;
    }

    RTLog("[SKY] Hillaire 4-LUT baked: trans 256x64, ms 32x32(LDS), aerial 32x32x32");
}

void destroyHillaireLutResources()
{
    if(g_skyAerialPipeline) vkDestroyPipeline(g_device, g_skyAerialPipeline, nullptr);
    if(g_hilTransmittancePipeline) vkDestroyPipeline(g_device, g_hilTransmittancePipeline, nullptr);
    if(g_hilMultiScatterPipeline) vkDestroyPipeline(g_device, g_hilMultiScatterPipeline, nullptr);
    if(g_skyAerialPipelineLayout) vkDestroyPipelineLayout(g_device, g_skyAerialPipelineLayout, nullptr);
    if(g_hilTransmittancePipelineLayout) vkDestroyPipelineLayout(g_device, g_hilTransmittancePipelineLayout, nullptr);
    if(g_hilMultiScatterPipelineLayout) vkDestroyPipelineLayout(g_device, g_hilMultiScatterPipelineLayout, nullptr);
    if(g_hilLutDescriptorPool) vkDestroyDescriptorPool(g_device, g_hilLutDescriptorPool, nullptr);
    if(g_skyAerialSetLayout) vkDestroyDescriptorSetLayout(g_device, g_skyAerialSetLayout, nullptr);
    if(g_hilLutSetLayout) vkDestroyDescriptorSetLayout(g_device, g_hilLutSetLayout, nullptr);
    if(g_hilLutSampler) vkDestroySampler(g_device, g_hilLutSampler, nullptr);
    if(g_skyAerialView) vkDestroyImageView(g_device, g_skyAerialView, nullptr);
    if(g_skyAerialImage) vkDestroyImage(g_device, g_skyAerialImage, nullptr);
    if(g_skyAerialMemory) vkFreeMemory(g_device, g_skyAerialMemory, nullptr);
    if(g_hilTransmittanceView) vkDestroyImageView(g_device, g_hilTransmittanceView, nullptr);
    if(g_hilMultiScatterView) vkDestroyImageView(g_device, g_hilMultiScatterView, nullptr);
    if(g_hilTransmittanceImage) vkDestroyImage(g_device, g_hilTransmittanceImage, nullptr);
    if(g_hilMultiScatterImage) vkDestroyImage(g_device, g_hilMultiScatterImage, nullptr);
    if(g_hilTransmittanceMemory) vkFreeMemory(g_device, g_hilTransmittanceMemory, nullptr);
    if(g_hilMultiScatterMemory) vkFreeMemory(g_device, g_hilMultiScatterMemory, nullptr);

    g_skyAerialImage = VK_NULL_HANDLE;
    g_skyAerialMemory = VK_NULL_HANDLE;
    g_skyAerialView = VK_NULL_HANDLE;
    g_skyAerialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    g_hilTransmittanceImage = VK_NULL_HANDLE;
    g_hilMultiScatterImage = VK_NULL_HANDLE;
    g_hilTransmittanceMemory = VK_NULL_HANDLE;
    g_hilMultiScatterMemory = VK_NULL_HANDLE;
    g_hilTransmittanceView = VK_NULL_HANDLE;
    g_hilMultiScatterView = VK_NULL_HANDLE;
    g_hilLutSampler = VK_NULL_HANDLE;
    g_hilLutSetLayout = VK_NULL_HANDLE;
    g_skyAerialSetLayout = VK_NULL_HANDLE;
    g_hilLutDescriptorPool = VK_NULL_HANDLE;
    g_hilTransmittanceSet = VK_NULL_HANDLE;
    g_hilMultiScatterSet = VK_NULL_HANDLE;
    g_skyAerialSet = VK_NULL_HANDLE;
    g_hilTransmittancePipelineLayout = VK_NULL_HANDLE;
    g_hilMultiScatterPipelineLayout = VK_NULL_HANDLE;
    g_skyAerialPipelineLayout = VK_NULL_HANDLE;
    g_hilTransmittancePipeline = VK_NULL_HANDLE;
    g_hilMultiScatterPipeline = VK_NULL_HANDLE;
    g_skyAerialPipeline = VK_NULL_HANDLE;
    g_atmoMediumValid = false;
    g_atmoMediumHash = 0ull;
}

void createSkyAtmosphereResources()
{
    if(g_skyScatteringImage != VK_NULL_HANDLE)
    {
        return;
    }

    VkFormatProperties formatProperties{};
    vkGetPhysicalDeviceFormatProperties(
        g_physicalDevice, VK_FORMAT_R16G16B16A16_SFLOAT, &formatProperties
    );
    const VkFormatFeatureFlags requiredFeatures =
        VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
    if((formatProperties.optimalTilingFeatures & requiredFeatures) != requiredFeatures)
    {
        throw std::runtime_error(
            "VK_FORMAT_R16G16B16A16_SFLOAT cannot be sampled and stored for the sky atmosphere"
        );
    }

    VkImageCreateInfo imageInfo{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = VK_FORMAT_R16G16B16A16_SFLOAT;
    imageInfo.extent = { SKY_SCATTER_RESOLUTION_X, SKY_SCATTER_RESOLUTION_Y, 1u };
    imageInfo.mipLevels = 1u;
    imageInfo.arrayLayers = 1u;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    auto createImage = [&](VkImage& image, VkDeviceMemory& memory, VkImageView& view,
                           const char* imageError, const char* allocateError, const char* viewError)
    {
        check(vkCreateImage(g_device, &imageInfo, nullptr, &image), imageError);
        VkMemoryRequirements requirements{};
        vkGetImageMemoryRequirements(g_device, image, &requirements);
        VkMemoryAllocateInfo allocation{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        allocation.allocationSize = requirements.size;
        allocation.memoryTypeIndex = findMemoryType(g_physicalDevice,
            requirements.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        check(vkAllocateMemory(g_device, &allocation, nullptr, &memory), allocateError);
        check(vkBindImageMemory(g_device, image, memory, 0u), allocateError);
        VkImageViewCreateInfo viewInfo{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        viewInfo.image = image;
        viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
        viewInfo.format = VK_FORMAT_R16G16B16A16_SFLOAT;
        viewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        viewInfo.subresourceRange.levelCount = 1u;
        viewInfo.subresourceRange.layerCount = 1u;
        check(vkCreateImageView(g_device, &viewInfo, nullptr, &view), viewError);
    };
    createImage(g_skyScatteringImage, g_skyScatteringMemory, g_skyScatteringView,
        "sky scattering image create failed", "sky scattering image allocate failed",
        "sky scattering view create failed");
    createImage(g_skyTransmittanceImage, g_skyTransmittanceMemory, g_skyTransmittanceView,
        "sky transmittance image create failed", "sky transmittance image allocate failed",
        "sky transmittance view create failed");

    VkSamplerCreateInfo samplerInfo{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    samplerInfo.magFilter = VK_FILTER_LINEAR;
    samplerInfo.minFilter = VK_FILTER_LINEAR;
    samplerInfo.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    samplerInfo.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    samplerInfo.maxLod = 0.0f;
    check(vkCreateSampler(g_device, &samplerInfo, nullptr, &g_skyAtmosphereSampler),
        "sky atmosphere sampler create failed");

    VkDescriptorSetLayoutBinding bindings[8]{};
    bindings[0] = { 0u, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[1] = { 1u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[2] = { 2u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[3] = { 3u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[4] = { 4u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[5] = { 5u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[6] = { 6u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    bindings[7] = { 7u, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1u,
        VK_SHADER_STAGE_COMPUTE_BIT, nullptr };
    static_assert(
        sizeof(bindings) / sizeof(bindings[0]) == 8u,
        "sky atmosphere set layout: update this assert with bindings[]"
    );
    VkDescriptorSetLayoutCreateInfo layoutInfo{
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO
    };
    layoutInfo.bindingCount = 8u;
    layoutInfo.pBindings = bindings;
    check(vkCreateDescriptorSetLayout(g_device, &layoutInfo, nullptr,
        &g_skyAtmosphereSetLayout), "sky atmosphere set layout failed");

    VkDescriptorPoolSize poolSizes[3] = {
        { VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1u },
        { VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 2u },
        { VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 5u }
    };
    VkDescriptorPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    poolInfo.maxSets = 1u;
    poolInfo.poolSizeCount = 3u;
    poolInfo.pPoolSizes = poolSizes;
    check(vkCreateDescriptorPool(g_device, &poolInfo, nullptr,
        &g_skyAtmosphereDescriptorPool), "sky atmosphere descriptor pool failed");

    VkDescriptorSetAllocateInfo setAllocation{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    setAllocation.descriptorPool = g_skyAtmosphereDescriptorPool;
    setAllocation.descriptorSetCount = 1u;
    setAllocation.pSetLayouts = &g_skyAtmosphereSetLayout;
    check(vkAllocateDescriptorSets(g_device, &setAllocation, &g_skyAtmosphereDescriptorSet),
        "sky atmosphere descriptor set allocation failed");

    VkDescriptorBufferInfo cameraInfo{};
    cameraInfo.buffer = g_cameraUboBuffer;
    cameraInfo.range = sizeof(CameraUBO);

    createHillaireLutResources();

    VkDescriptorImageInfo scatteringInfo{};
    scatteringInfo.imageView = g_skyScatteringView;
    scatteringInfo.imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    VkDescriptorImageInfo transmittanceInfo{};
    transmittanceInfo.imageView = g_skyTransmittanceView;
    transmittanceInfo.imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    VkDescriptorImageInfo hilInfos[3]{};
    hilInfos[0].sampler = g_hilLutSampler;
    hilInfos[0].imageView = g_hilTransmittanceView;
    hilInfos[0].imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    hilInfos[1].sampler = g_hilLutSampler;
    hilInfos[1].imageView = g_hilMultiScatterView;
    hilInfos[1].imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    hilInfos[2].sampler = g_hilLutSampler;
    hilInfos[2].imageView = g_hilMultiScatterView;
    hilInfos[2].imageLayout = VK_IMAGE_LAYOUT_GENERAL;
    VkDescriptorImageInfo starMapInfo{};
    starMapInfo.imageView = g_starMapTextureView != VK_NULL_HANDLE
        ? g_starMapTextureView : g_atlasImageView;
    starMapInfo.sampler = g_starMapTextureSampler != VK_NULL_HANDLE
        ? g_starMapTextureSampler : g_atlasSampler;
    starMapInfo.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    VkDescriptorImageInfo endSkyAtlasInfo{};
    endSkyAtlasInfo.imageView = g_endSkyAtlasView != VK_NULL_HANDLE
        ? g_endSkyAtlasView : g_atlasImageView;
    endSkyAtlasInfo.sampler = g_endSkyAtlasSampler != VK_NULL_HANDLE
        ? g_endSkyAtlasSampler : g_atlasSampler;
    endSkyAtlasInfo.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    VkWriteDescriptorSet writes[8] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr,
            g_skyAtmosphereDescriptorSet, 0u, 0u, 1u,
            VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &cameraInfo, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr,
            g_skyAtmosphereDescriptorSet, 1u, 0u, 1u,
            VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &scatteringInfo, nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr,
            g_skyAtmosphereDescriptorSet, 2u, 0u, 1u,
            VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &transmittanceInfo, nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr,
            g_skyAtmosphereDescriptorSet, 3u, 0u, 1u,
            VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &hilInfos[0], nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr,
            g_skyAtmosphereDescriptorSet, 4u, 0u, 1u,
            VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &hilInfos[1], nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr,
            g_skyAtmosphereDescriptorSet, 5u, 0u, 1u,
            VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &hilInfos[2], nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr,
            g_skyAtmosphereDescriptorSet, 6u, 0u, 1u,
            VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &starMapInfo, nullptr, nullptr },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr,
            g_skyAtmosphereDescriptorSet, 7u, 0u, 1u,
            VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &endSkyAtlasInfo, nullptr, nullptr }
    };
    vkUpdateDescriptorSets(g_device, 8u, writes, 0u, nullptr);

    updateSkyRayDescriptors();
    RTLog("[SKY] equirectangular SkyView targets created (256x128)");
}

void createSkyAtmospherePipeline()
{
    if(g_skyAtmospherePipeline != VK_NULL_HANDLE)
    {
        return;
    }
    createSkyAtmosphereResources();
    const std::vector<uint8_t> code = loadSpv("shaders/sky_atmosphere.comp.spv");
    VkShaderModule shader = createShaderModule(g_device, code);
    try
    {
        VkPipelineLayoutCreateInfo layoutInfo{
            VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO
        };
        layoutInfo.setLayoutCount = 1u;
        layoutInfo.pSetLayouts = &g_skyAtmosphereSetLayout;
        check(vkCreatePipelineLayout(g_device, &layoutInfo, nullptr,
            &g_skyAtmospherePipelineLayout), "sky atmosphere pipeline layout failed");
        VkPipelineShaderStageCreateInfo stage{
            VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO
        };
        stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        stage.module = shader;
        stage.pName = "main";
        VkComputePipelineCreateInfo pipelineInfo{
            VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO
        };
        pipelineInfo.stage = stage;
        pipelineInfo.layout = g_skyAtmospherePipelineLayout;
        check(vkCreateComputePipelines(g_device, getSharedPipelineCache(), 1u, &pipelineInfo,
            nullptr, &g_skyAtmospherePipeline), "sky atmosphere pipeline failed");
    }
    catch(...)
    {
        vkDestroyShaderModule(g_device, shader, nullptr);
        destroySkyAtmosphereResources();
        throw;
    }
    vkDestroyShaderModule(g_device, shader, nullptr);
    updateSkyRayDescriptors();
    RTLog("[SKY] atmosphere SkyView pipeline created");
}

void recordSkyAtmosphere(VkCommandBuffer cmd)
{
    if(cmd == VK_NULL_HANDLE || g_skyAtmospherePipeline == VK_NULL_HANDLE)
    {
        return;
    }

    const CameraUBO* skyLutUbo = static_cast<const CameraUBO*>(g_cameraUboMapped);

    if(skyLutUbo != nullptr)
    {
        const uint64_t medHash = atmoMediumParamHash(skyLutUbo);
        if(!g_atmoMediumValid || medHash != g_atmoMediumHash)
        {
            recordHillaireLutBakeInternal(cmd, false);
            g_atmoMediumHash = medHash;
            g_atmoMediumValid = true;
            g_skyLutValid = false;
        }
    }

    if(skyLutUbo == nullptr || skyLutNeedsRebuild(skyLutUbo))
    {
        VkImageMemoryBarrier barriers[2]{};
        barriers[0].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        barriers[0].oldLayout = g_skyScatteringLayout;
        barriers[0].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        barriers[0].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        barriers[0].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        barriers[0].srcAccessMask = g_skyScatteringLayout == VK_IMAGE_LAYOUT_UNDEFINED
            ? 0u : VK_ACCESS_SHADER_READ_BIT;
        barriers[0].dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        barriers[0].image = g_skyScatteringImage;
        barriers[0].subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        barriers[0].subresourceRange.levelCount = 1u;
        barriers[0].subresourceRange.layerCount = 1u;
        barriers[1] = barriers[0];
        barriers[1].oldLayout = g_skyTransmittanceLayout;
        barriers[1].srcAccessMask = g_skyTransmittanceLayout == VK_IMAGE_LAYOUT_UNDEFINED
            ? 0u : VK_ACCESS_SHADER_READ_BIT;
        barriers[1].image = g_skyTransmittanceImage;
        vkCmdPipelineBarrier(cmd,
            g_skyScatteringLayout == VK_IMAGE_LAYOUT_UNDEFINED &&
                g_skyTransmittanceLayout == VK_IMAGE_LAYOUT_UNDEFINED
                ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
                : (VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR |
                   VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT),
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0u, 0u, nullptr, 0u, nullptr, 2u, barriers);
        g_skyScatteringLayout = VK_IMAGE_LAYOUT_GENERAL;
        g_skyTransmittanceLayout = VK_IMAGE_LAYOUT_GENERAL;

        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, g_skyAtmospherePipeline);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
            g_skyAtmospherePipelineLayout, 0u, 1u, &g_skyAtmosphereDescriptorSet,
            0u, nullptr);
        vkCmdDispatch(cmd, (SKY_SCATTER_RESOLUTION_X + 7u) / 8u,
            (SKY_SCATTER_RESOLUTION_Y + 7u) / 8u, 1u);

        for(uint32_t i = 0u; i < 2u; ++i)
        {
            barriers[i].srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
            barriers[i].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        }
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR |
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            0u, 0u, nullptr, 0u, nullptr, 2u, barriers);

        if(skyLutUbo != nullptr)
        {
            g_skyLutPhase = skyLutUbo->historyParamsPadding1;
            g_skyLutParamHash = skyLutParamHash(skyLutUbo);
            g_skyLutStaleFrames = 0u;
            g_skyLutValid = true;
        }
    }
    else
    {
        ++g_skyLutStaleFrames;
    }

    // Aerial Perspective 3D LUT depends on camera orientation/position every frame
    recordAerialLutInternal(cmd);
}

void destroySkyAtmosphereResources()
{
    destroyHillaireLutResources();
    if(g_skyAtmospherePipeline) vkDestroyPipeline(g_device, g_skyAtmospherePipeline, nullptr);
    if(g_skyAtmospherePipelineLayout) vkDestroyPipelineLayout(g_device, g_skyAtmospherePipelineLayout, nullptr);
    if(g_skyAtmosphereDescriptorPool) vkDestroyDescriptorPool(g_device, g_skyAtmosphereDescriptorPool, nullptr);
    if(g_skyAtmosphereSetLayout) vkDestroyDescriptorSetLayout(g_device, g_skyAtmosphereSetLayout, nullptr);
    if(g_skyAtmosphereSampler) vkDestroySampler(g_device, g_skyAtmosphereSampler, nullptr);
    if(g_skyScatteringView) vkDestroyImageView(g_device, g_skyScatteringView, nullptr);
    if(g_skyScatteringImage) vkDestroyImage(g_device, g_skyScatteringImage, nullptr);
    if(g_skyScatteringMemory) vkFreeMemory(g_device, g_skyScatteringMemory, nullptr);
    if(g_skyTransmittanceView) vkDestroyImageView(g_device, g_skyTransmittanceView, nullptr);
    if(g_skyTransmittanceImage) vkDestroyImage(g_device, g_skyTransmittanceImage, nullptr);
    if(g_skyTransmittanceMemory) vkFreeMemory(g_device, g_skyTransmittanceMemory, nullptr);
    g_skyAtmospherePipeline = VK_NULL_HANDLE;
    g_skyAtmospherePipelineLayout = VK_NULL_HANDLE;
    g_skyAtmosphereDescriptorPool = VK_NULL_HANDLE;
    g_skyAtmosphereSetLayout = VK_NULL_HANDLE;
    g_skyAtmosphereDescriptorSet = VK_NULL_HANDLE;
    g_skyAtmosphereSampler = VK_NULL_HANDLE;
    g_skyScatteringView = VK_NULL_HANDLE;
    g_skyScatteringImage = VK_NULL_HANDLE;
    g_skyScatteringMemory = VK_NULL_HANDLE;
    g_skyTransmittanceView = VK_NULL_HANDLE;
    g_skyTransmittanceImage = VK_NULL_HANDLE;
    g_skyTransmittanceMemory = VK_NULL_HANDLE;
    g_skyScatteringLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    g_skyTransmittanceLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    g_skyLutValid = false;
    g_skyLutParamHash = 0ull;
    g_skyLutStaleFrames = 0u;
}

extern "C"
JNIEXPORT void JNICALL Java_com_example_vulkan_NativeVulkan_updateStarMapTexture(
    JNIEnv*,
    jclass,
    jlong imageView,
    jlong sampler
)
{
    if(imageView == 0 || sampler == 0)
    {
        return;
    }
    const VkImageView newView = reinterpret_cast<VkImageView>(imageView);
    const VkSampler newSampler = reinterpret_cast<VkSampler>(sampler);
    if(g_starMapTextureView != newView || g_starMapTextureSampler != newSampler)
    {
        g_starMapTextureView = newView;
        g_starMapTextureSampler = newSampler;
        g_starMapTextureDirty = true;
    }
}

extern "C"
JNIEXPORT void JNICALL Java_com_example_vulkan_NativeVulkan_updateEndSkyAtlasTexture(
    JNIEnv*,
    jclass,
    jlong imageView,
    jlong sampler
)
{
    if(imageView == 0 || sampler == 0)
    {
        return;
    }
    const VkImageView newView = reinterpret_cast<VkImageView>(imageView);
    const VkSampler newSampler = reinterpret_cast<VkSampler>(sampler);
    if(g_endSkyAtlasView != newView || g_endSkyAtlasSampler != newSampler)
    {
        g_endSkyAtlasView = newView;
        g_endSkyAtlasSampler = newSampler;
        g_endSkyAtlasDirty = true;
    }
}
