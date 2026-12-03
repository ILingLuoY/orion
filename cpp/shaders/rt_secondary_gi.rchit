#version 460
#extension GL_EXT_ray_tracing : require
#extension GL_GOOGLE_include_directive : require
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_scalar_block_layout : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require
#extension GL_EXT_nonuniform_qualifier : require

// Batch AK-3: Ultra-slim closest-hit shader for secondary GI / SHaRC rays.
// Skips POM, tangent-space normal maps, rain ripples, Voxy LOD, and macro noise
// while preserving exact HitPayload contract, LabPBR emissive texel check, DH LOD
// materials/baked block light, Entity/Particle material classes, Water, and Glass/Portal.

#define GLASS_TINT_NO_DDA 1
#include "glass_tint_common.glsl"
#include "lod_coverage.glsl"
#include "hit_payload.glsl"
#include "rt_stage_counters.glsl"
#include "transparent_profile_common.glsl"

layout(location = 0) rayPayloadInEXT HitPayload payload;

const uint RT_STATE_PURPOSE_MASK     = 0x7u;
const uint RT_STATE_HIT_CLASS_SHIFT  = 3u;
const uint RT_STATE_WATER_EVENT_SHIFT = 5u;
const uint RT_STATE_GLASS_BIT        = (1u << 7);
const uint RT_STATE_GLASS_BOTTOM_BIT = (1u << 8);
const uint RT_STATE_PROFILE_SHIFT    = 9u;
const uint RT_STATE_CLEAR_GLASS_BIT  = (1u << 12u);
const uint RT_STATE_PARTICLE_BIT     = (1u << 16u);
const uint RT_STATE_HAND_BIT         = (1u << 20u);
const uint RT_STATE_EXACT_RECEIVER_BIT = (1u << 22u);

const uint RT_PURPOSE_DISTANCE_ONLY  = 2u;

const uint RT_HIT_OPAQUE             = 0u;
const uint RT_HIT_WATER              = 1u;
const uint RT_HIT_TRANSLUCENT        = 2u;

const uint RT_WATER_NONE             = 0u;
const uint RT_WATER_AIR_TO_WATER     = 1u;
const uint RT_WATER_WATER_TO_AIR     = 2u;

uint getRayPurpose(uint state)
{
    return state & RT_STATE_PURPOSE_MASK;
}

uint makeHitState(
    uint purpose,
    uint hitClass,
    uint waterEvent,
    bool glass,
    bool glassBottom,
    uint transparentProfile)
{
    return
        (purpose & RT_STATE_PURPOSE_MASK) |
        ((hitClass & 0x3u) << RT_STATE_HIT_CLASS_SHIFT) |
        ((waterEvent & 0x3u) << RT_STATE_WATER_EVENT_SHIFT) |
        (glass ? RT_STATE_GLASS_BIT : 0u) |
        (glassBottom ? RT_STATE_GLASS_BOTTOM_BIT : 0u) |
        ((transparentProfile & 0x7u) << RT_STATE_PROFILE_SHIFT);
}

hitAttributeEXT vec2 attribs;

struct Vertex {
    float x, y, z;
    float u, v;
    float r, g, b, a;
    float materialId;
    float pad1;
    float pad2;
};

layout(buffer_reference, scalar) buffer Vertices {
    Vertex v[];
};

vec3 rtObjectToWorld(vec3 localPosition)
{
    return gl_ObjectToWorldEXT * vec4(localPosition, 1.0);
}

#if SECTION_VERTEX_32B
struct SectionVertex32
{
    float x, y, z;
    float u, v;
    uint color;
    float materialId;
    float pad2;
};

layout(buffer_reference, scalar) buffer SectionVertices32 {
    SectionVertex32 v[];
};

Vertex loadSectionVertex(uint64_t addr, uint stride, uint index)
{
    if(stride == 32u)
    {
        const SectionVertex32 packed = SectionVertices32(addr).v[index];
        Vertex unpacked;
        const vec3 world = rtObjectToWorld(vec3(packed.x, packed.y, packed.z));
        unpacked.x = world.x;
        unpacked.y = world.y;
        unpacked.z = world.z;
        unpacked.u = packed.u;
        unpacked.v = packed.v;
        unpacked.r = float(packed.color & 0xFFu) / 255.0;
        unpacked.g = float((packed.color >> 8) & 0xFFu) / 255.0;
        unpacked.b = float((packed.color >> 16) & 0xFFu) / 255.0;
        unpacked.a = float((packed.color >> 24) & 0xFFu) / 255.0;
        unpacked.materialId = packed.materialId;
        const bool rainPuddle = packed.pad2 >= 64.0;
        unpacked.pad1 = rainPuddle ? 0.25 : 0.0;
        unpacked.pad2 = rainPuddle ? (packed.pad2 - 64.0) : packed.pad2;
        return unpacked;
    }

    Vertex raw = Vertices(addr).v[index];
    const vec3 world = rtObjectToWorld(vec3(raw.x, raw.y, raw.z));
    raw.x = world.x;
    raw.y = world.y;
    raw.z = world.z;
    return raw;
}
#else
Vertex loadSectionVertex(uint64_t addr, uint /*stride*/, uint index)
{
    Vertex raw = Vertices(addr).v[index];
    const vec3 world = rtObjectToWorld(vec3(raw.x, raw.y, raw.z));
    raw.x = world.x;
    raw.y = world.y;
    raw.z = world.z;
    return raw;
}
#endif

layout(std430, binding = 21, set = 0) readonly buffer SectionVertexAddressBuffer {
    uvec4 vertexAddresses[];
} sectionVertexAddressBuffer;

layout(binding = 2, set = 0) uniform CameraProperties
{
    #include "camera_ubo.glsl"
} cam;

layout(binding = 3, set = 0) uniform sampler2D blockAtlas;
layout(binding = 5, set = 0) uniform sampler2D specularAtlas;
layout(binding = 36, set = 0) uniform sampler2D entityAtlases[128];
layout(binding = 63, set = 0) uniform sampler2D entityNormalAtlases[128];
layout(binding = 64, set = 0) uniform sampler2D entitySpecularAtlases[128];
layout(binding = 37, set = 0) uniform sampler2D particleAtlases[3];
layout(binding = 40, set = 0) uniform sampler2D rainStreakAtlas;
layout(binding = 45, set = 0) uniform sampler2D voxyLodAtlas;
layout(binding = 49, set = 0) uniform sampler2D dhBlockRatioAtlas;

float materialHitT = 0.0;
vec3 materialRayDirection = vec3(0.0, 0.0, -1.0);

#include "rchit_helpers_atlas.glsl"

void main()
{
    #ifdef ORION_RT_STAGE_COUNTERS
    rtCntHitAccepted();
    #endif

    const uint purpose = getRayPurpose(payload.state);
    if(purpose == 5u || purpose == 3u)
    {
        payload.hitDistance = gl_HitTEXT;
        return;
    }

    if(purpose == RT_PURPOSE_DISTANCE_ONLY)
    {
        payload.hitDistance = gl_HitTEXT;
        payload.state = makeHitState(
            RT_PURPOSE_DISTANCE_ONLY,
            RT_HIT_OPAQUE,
            RT_WATER_NONE,
            false,
            false,
            0u
        );
        return;
    }

    const float hitT = gl_HitTEXT;
    const uint instanceIndex = uint(gl_InstanceCustomIndexEXT) + uint(gl_GeometryIndexEXT);
    const uint primitiveIndex = uint(gl_PrimitiveID);
    const vec3 barycentrics = vec3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);
    const vec3 rayOrigin = gl_WorldRayOriginEXT;
    const vec3 rayDirection = gl_WorldRayDirectionEXT;
    materialHitT = hitT;
    materialRayDirection = rayDirection;

    const uvec4 sectionAddressEntry =
        sectionVertexAddressBuffer.vertexAddresses[instanceIndex];
    const uint64_t rawAddr = packUint2x32(sectionAddressEntry.xy);
    if(rawAddr == 0ul)
    {
        payload.hitDistance = -1.0;
        payload.state = makeHitState(
            purpose, RT_HIT_OPAQUE, RT_WATER_NONE, false, false, 0u
        );
        payload.parallaxRayTravel = 0.0;
        payload.pomSelfShadow = 1.0;
        payload.pomMicroOcclusion = 1.0;
        payload.glassAlpha = 1.0;
        return;
    }

    const bool indexedQuads = (sectionAddressEntry.w & 1u) != 0u;
    const uint sectionStride = sectionAddressEntry.w & ~1u;
    uint i0;
    uint i1;
    uint i2;
    if(indexedQuads)
    {
        const uint quadBase = (primitiveIndex >> 1u) * 4u;
        i0 = quadBase;
        if((primitiveIndex & 1u) == 0u)
        {
            i1 = quadBase + 1u;
            i2 = quadBase + 2u;
        }
        else
        {
            i1 = quadBase + 2u;
            i2 = quadBase + 3u;
        }
    }
    else
    {
        i0 = primitiveIndex * 3u;
        i1 = i0 + 1u;
        i2 = i0 + 2u;
    }

    const Vertex v0 = loadSectionVertex(rawAddr, sectionStride, i0);
    const Vertex v1 = loadSectionVertex(rawAddr, sectionStride, i1);
    const Vertex v2 = loadSectionVertex(rawAddr, sectionStride, i2);

    vec2 texCoord = vec2(
        v0.u * barycentrics.x + v1.u * barycentrics.y + v2.u * barycentrics.z,
        v0.v * barycentrics.x + v1.v * barycentrics.y + v2.v * barycentrics.z
    );
    const float materialId =
        v0.materialId * barycentrics.x +
        v1.materialId * barycentrics.y +
        v2.materialId * barycentrics.z;
    const float voxyLodMarker =
        v0.pad1 * barycentrics.x +
        v1.pad1 * barycentrics.y +
        v2.pad1 * barycentrics.z;
    const vec4 interpColor =
        vec4(v0.r, v0.g, v0.b, v0.a) * barycentrics.x +
        vec4(v1.r, v1.g, v1.b, v1.a) * barycentrics.y +
        vec4(v2.r, v2.g, v2.b, v2.a) * barycentrics.z;

    const vec3 pos0 = vec3(v0.x, v0.y, v0.z);
    const vec3 pos1 = vec3(v1.x, v1.y, v1.z);
    const vec3 pos2 = vec3(v2.x, v2.y, v2.z);
    const vec3 geoNormal = normalize(cross(pos1 - pos0, pos2 - pos0));
    const bool hitBackFace = dot(geoNormal, rayDirection) > 0.0;
    const vec3 fixedNormal = hitBackFace ? -geoNormal : geoNormal;
    const vec3 hitPos = rayOrigin + rayDirection * hitT;

    const uint instanceRole = lodInstanceRole();
    const bool isDhLod = (instanceRole == LOD_ROLE_DH_FAR);
    const bool isVoxyLod = (instanceRole == LOD_ROLE_VOXY_LOD);
    const bool isVoxyEmissive = isVoxyLod && (voxyLodMarker < -1.5);
    const bool isGlassVertexMaterial =
        !isDhLod && !isVoxyLod && (materialId >= 1.5 && materialId < 2.5);
    const float encodedTextureSlot =
        (isDhLod || isVoxyLod || isGlassVertexMaterial) ? 0.0 :
        (v0.pad2 * barycentrics.x + v1.pad2 * barycentrics.y + v2.pad2 * barycentrics.z);
    const uint entityTextureSlot =
        encodedTextureSlot > 0.5 ? uint(round(encodedTextureSlot)) : 0u;
    const uint particleTextureSlot =
        encodedTextureSlot < -0.5 ? uint(round(-encodedTextureSlot)) : 0u;
    const bool isEntityMaterial = (entityTextureSlot != 0u);
    const bool isParticleMaterial = (particleTextureSlot != 0u);

    // Common invariant defaults
    payload.hitDistance = hitT;
    payload.parallaxRayTravel = 0.0;
    payload.pomSelfShadow = 1.0;
    payload.pomMicroOcclusion = 1.0;
    payload.normal = fixedNormal;

    // 0) Voxy / Built-in Tier-1 3D Voxel LOD
    if(isVoxyLod)
    {
        const bool isVoxyWater = materialId > 2.5 && materialId < 3.5;
        const bool isVoxyGlass = materialId > 1.5 && materialId < 2.5;
        const bool isVoxyLeaves = materialId > 3.5 && materialId < 4.5;
        const float voxyMipShade =
            v0.pad2 * barycentrics.x +
            v1.pad2 * barycentrics.y +
            v2.pad2 * barycentrics.z;
        const vec3 voxyAlbedo = voxyLodAlbedoTiled(
            voxyMipShade,
            texCoord,
            vec2(v0.u, v0.v),
            vec2(v1.u, v1.v),
            vec2(v2.u, v2.v),
            hitPos,
            geoNormal,
            voxyLodMip(pos0, pos1, geoNormal),
            interpColor.rgb
        );
        payload.albedoPacked = packAlbedoUnorm(voxyAlbedo);
        payload.glassAlpha = isVoxyGlass ? clamp(interpColor.a, 0.06, 0.72) : 1.0;
        payload.state = (isVoxyWater && abs(geoNormal.y) > 0.5)
            ? makeHitState(purpose, RT_HIT_WATER, RT_WATER_NONE, false, false, 0u)
            : makeHitState(purpose, isVoxyGlass ? RT_HIT_TRANSLUCENT : RT_HIT_OPAQUE,
                RT_WATER_NONE, isVoxyGlass, isVoxyGlass && geoNormal.y < -0.5, 0u);
        payload.roughness = (isVoxyWater && abs(geoNormal.y) > 0.5) ? 0.08 : (isVoxyLeaves ? 0.92 : 0.78);
        payload.f0Metal = 0.0;
        payload.emission = isVoxyEmissive ? voxyAlbedo * 4.0 : vec3(0.0);
        return;
    }

    // 1) DH Far-Field LOD
    if(isDhLod && !isParticleMaterial && !isEntityMaterial)
    {
        const float dhLodMaterial = clamp(round(-voxyLodMarker) - 3.0, 0.0, 15.0);
        const bool dhIsWater  = abs(dhLodMaterial - 12.0) < 0.5;
        const bool dhIsLava   = abs(dhLodMaterial - 6.0) < 0.5;
        const bool dhIsLit    = abs(dhLodMaterial - 15.0) < 0.5;
        const bool dhIsMetal  = abs(dhLodMaterial - 4.0) < 0.5;
        const bool dhIsLeaves = abs(dhLodMaterial - 1.0) < 0.5;
        const bool dhIsSnow   = abs(dhLodMaterial - 8.0) < 0.5;

        const vec3 dhAlbedo = dhLodAlbedo(
            floor(texCoord.x + 0.5),
            floor(texCoord.y + 0.5),
            hitPos,
            geoNormal,
            interpColor.rgb
        );

        payload.albedoPacked = packAlbedoUnorm(dhAlbedo);
        payload.glassAlpha = 1.0;
        payload.state = dhIsWater
            ? makeHitState(
                purpose, RT_HIT_WATER,
                hitBackFace ? RT_WATER_WATER_TO_AIR : RT_WATER_AIR_TO_WATER,
                false, false, 0u
            )
            : makeHitState(
                purpose, RT_HIT_OPAQUE, RT_WATER_NONE, false, false, 0u
            );

        float dhRoughness = 0.78;
        float dhF0 = 0.0;
        vec3 dhEmission = vec3(0.0);
        if(dhIsWater)
        {
            dhRoughness = 0.08;
        }
        else if(dhIsLava)
        {
            dhRoughness = 0.92;
            dhEmission = dhAlbedo * 4.0;
        }
        else if(dhIsLit)
        {
            dhRoughness = 0.86;
            dhEmission = dhAlbedo * 4.0;
        }
        else if(dhIsMetal)
        {
            dhRoughness = 0.35;
            dhF0 = 230.0 / 255.0;
        }
        else if(dhIsLeaves)
        {
            dhRoughness = 0.92;
        }
        else if(dhIsSnow)
        {
            dhRoughness = 0.45;
        }

        payload.roughness = dhRoughness;
        payload.f0Metal = dhF0;
        payload.emission = dhEmission + dhBakedBlockLight(dhAlbedo, interpColor.a);
        return;
    }

    // 2) Entity / Particle / Weather Rain
    if(isEntityMaterial || isParticleMaterial)
    {
        const bool isRtWeatherRain = isParticleMaterial && (voxyLodMarker < -1.5);
        const vec4 entityAlbedo =
            (isRtWeatherRain
                ? vec4(
                    mix(
                        vec3(0.58, 0.68, 0.78),
                        sampleRainStreakAtlas(texCoord).rgb,
                        0.35
                    ) * RAIN_VISIBILITY_GAIN,
                    1.0
                )
                : isParticleMaterial
                    ? sampleParticleAtlas(particleTextureSlot, texCoord)
                    : sampleRTAlbedo(entityTextureSlot, texCoord)) *
            interpColor;

        payload.albedoPacked = packAlbedoUnorm(entityAlbedo.rgb);
        payload.glassAlpha = 1.0;
        payload.state = makeHitState(
            purpose, RT_HIT_OPAQUE, RT_WATER_NONE, false, false, 0u
        );
        if(isParticleMaterial)
        {
            payload.state |= RT_STATE_PARTICLE_BIT;
        }
        if(instanceRole == LOD_ROLE_HAND)
        {
            payload.state |= RT_STATE_HAND_BIT;
        }

        float entityRoughness = 0.72;
        float entityF0 = 0.0;
        if(isEntityMaterial)
        {
            const float entityMaterialClass = floor(fract(encodedTextureSlot) * 32.0 + 0.5);
            if(entityMaterialClass > 0.5)
            {
                if(entityMaterialClass < 1.5)
                {
                    entityRoughness = 0.35;
                    entityF0 = 230.0 / 255.0;
                }
                else if(entityMaterialClass < 2.5)
                {
                    entityRoughness = 0.25;
                    entityF0 = 230.0 / 255.0;
                }
                else if(entityMaterialClass < 3.5)
                {
                    entityRoughness = 0.22;
                    entityF0 = 230.0 / 255.0;
                }
                else if(entityMaterialClass < 4.5)
                {
                    entityRoughness = 0.42;
                    entityF0 = 230.0 / 255.0;
                }
                else if(entityMaterialClass < 5.5)
                {
                    entityRoughness = 0.30;
                    entityF0 = 230.0 / 255.0;
                }
                else
                {
                    entityRoughness = 0.62;
                    entityF0 = 10.0 / 255.0;
                }
            }
        }

        payload.roughness = entityRoughness;
        payload.f0Metal = entityF0;
        payload.emission =
            ((isParticleMaterial && voxyLodMarker > 0.5) ||
             (isEntityMaterial && voxyLodMarker < -0.5))
                ? entityAlbedo.rgb * 10.0
                : vec3(0.0);
        return;
    }

    // 3) Near-field Terrain / Water / Glass / Portal
    const vec2 uv0 = vec2(v0.u, v0.v);
    const vec2 uv1 = vec2(v1.u, v1.v);
    const vec2 uv2 = vec2(v2.u, v2.v);
    const vec2 spriteMin = min(uv0, min(uv1, uv2));
    const vec2 spriteMax = max(uv0, max(uv1, uv2));
    const vec2 atlasSize = vec2(textureSize(blockAtlas, 0));
    const vec2 atlasTexel = 1.0 / max(atlasSize, vec2(1.0));
    const vec2 spriteRawSpan = max(spriteMax - spriteMin, vec2(0.0));
    const vec2 spriteSpan = max(spriteRawSpan, atlasTexel);
    const vec2 spriteCenter = (spriteMin + spriteMax) * 0.5;
    const bool hasSpriteBounds = (spriteRawSpan.x > 0.0) && (spriteRawSpan.y > 0.0);

    const vec2 safeMin = min(spriteMin + atlasTexel * 0.5, spriteCenter);
    const vec2 safeMax = max(spriteMax - atlasTexel * 0.5, spriteCenter);

    const bool isExactReceiver = (payload.state & RT_STATE_EXACT_RECEIVER_BIT) != 0u;
    const float spriteTexels = max(spriteSpan.x * atlasSize.x, 1.0);
    const float maxLod = max(0.0, min(4.0, log2(spriteTexels) - 1.0));
#ifndef ORION_RAY_CONE_LOD
#define ORION_RAY_CONE_LOD 1
#endif
#if ORION_RAY_CONE_LOD
    const float coneNoV = max(abs(dot(geoNormal, gl_WorldRayDirectionEXT)), 0.2);
    const float coneWidth = max(gl_HitTEXT * 0.25 / coneNoV, 1.0e-3);
    const float rayConeLod = clamp(log2(max(coneWidth * spriteTexels, 1.0e-4)), 0.0, maxLod);
    const float albedoLod = rayConeLod;
    const float specLod = min(rayConeLod + 0.5, maxLod);
#else
    const float albedoLod = min(1.0, maxLod);
    const float specLod = min(2.0, maxLod);
#endif

    const vec2 albedoInset = min(0.5 * exp2(ceil(albedoLod)) * atlasTexel, spriteRawSpan * 0.499);
    const vec2 albedoSafeMin = min(spriteMin + albedoInset, spriteCenter);
    const vec2 albedoSafeMax = max(spriteMax - albedoInset, spriteCenter);

    const vec2 specInset = min(0.5 * exp2(ceil(specLod)) * atlasTexel, spriteRawSpan * 0.499);
    const vec2 specSafeMin = min(spriteMin + specInset, spriteCenter);
    const vec2 specSafeMax = max(spriteMax - specInset, spriteCenter);

    const bool t12IsWater = (materialId > 0.5 && materialId < 1.5);
    const bool t12IsPortal = (materialId > 5.5 && materialId < 6.5);
    const bool t12IsGlass = isGlassVertexMaterial || t12IsPortal;

    vec4 blockSample;
    if(isExactReceiver)
    {
        const vec2 exactUv = hasSpriteBounds ? clamp(texCoord, safeMin, safeMax) : texCoord;
        const ivec2 exactTexel = ivec2(
            clamp(floor(exactUv * atlasSize), vec2(0.0), atlasSize - vec2(1.0))
        );
        blockSample = texelFetch(blockAtlas, exactTexel, 0);
    }
    else
    {
        blockSample = textureLod(
            blockAtlas,
            hasSpriteBounds ? clamp(texCoord, albedoSafeMin, albedoSafeMax) : texCoord,
            albedoLod
        );
    }
    const vec4 albedoColor = blockSample * interpColor;
    payload.albedoPacked = packAlbedoUnorm(albedoColor.rgb);

    if(t12IsWater)
    {
        payload.glassAlpha = 1.0;
        payload.state = makeHitState(
            purpose, RT_HIT_WATER,
            hitBackFace ? RT_WATER_WATER_TO_AIR : RT_WATER_AIR_TO_WATER,
            false, false, 0u
        );
        payload.roughness = 0.08;
        payload.f0Metal = 0.0;
        payload.emission = vec3(0.0);
        return;
    }

    const vec4 specularSample = isExactReceiver
        ? textureLod(
            specularAtlas,
            hasSpriteBounds ? clamp(texCoord, safeMin, safeMax) : texCoord,
            0.0
        )
        : textureLod(
            specularAtlas,
            hasSpriteBounds ? clamp(texCoord, specSafeMin, specSafeMax) : texCoord,
            specLod
        );
    float roughness = pow(1.0 - clamp(specularSample.r, 0.0, 1.0), 2.0);
    const float f0Metal = clamp(specularSample.g, 0.0, 1.0);

    if(t12IsGlass)
    {
#ifndef VPT_GLASS_CLEAR_PURE_TRANSMISSION
#define VPT_GLASS_CLEAR_PURE_TRANSMISSION 1
#endif
#ifndef VPT_GLASS_CUTOUT_BORDER
#define VPT_GLASS_CUTOUT_BORDER 0
#endif
        const int glassVertexFlags = int(
            v0.pad2 * barycentrics.x + v1.pad2 * barycentrics.y + v2.pad2 * barycentrics.z + 0.5
        );
        const bool isFlatGlassWindow = ((glassVertexFlags & 16) != 0);
        const bool isClearGlassSurface =
            isGlassVertexMaterial &&
            (materialId < 2.05) &&
            glassVertexFactorIsFaceShade(interpColor.rgb);
        const bool glassCutoutBorder =
            (VPT_GLASS_CUTOUT_BORDER != 0) &&
            isClearGlassSurface &&
            (blockSample.a >= 0.85);

        if(glassCutoutBorder)
        {
            payload.state = makeHitState(
                purpose, RT_HIT_OPAQUE, RT_WATER_NONE, false, false, 0u
            );
            payload.glassAlpha = 1.0;
            if(isFlatGlassWindow)
            {
                roughness = max(roughness, 0.55);
            }
        }
        else
        {
            if(isClearGlassSurface && (VPT_GLASS_CLEAR_PURE_TRANSMISSION != 0))
            {
                payload.albedoPacked = packAlbedoUnorm(vec3(1.0));
            }
            payload.glassAlpha = clamp(albedoColor.a, 0.0, 1.0);
            payload.state = makeHitState(
                purpose, RT_HIT_TRANSLUCENT,
                hitBackFace ? RT_WATER_WATER_TO_AIR : RT_WATER_AIR_TO_WATER,
                true, geoNormal.y < -0.5,
                uint(getTransparentProfileFromRawMaterialId(materialId))
            );
            if(isClearGlassSurface)
            {
                payload.state |= RT_STATE_CLEAR_GLASS_BIT;
            }
        }
        payload.roughness = roughness;
        payload.f0Metal = f0Metal;
        payload.emission = t12IsPortal ? (albedoColor.rgb * 4.0) : vec3(0.0);
        return;
    }

    payload.glassAlpha = 1.0;
    payload.state = makeHitState(
        purpose, RT_HIT_OPAQUE, RT_WATER_NONE, false, false, 0u
    );
    if(instanceRole == LOD_ROLE_HAND)
    {
        payload.state |= RT_STATE_HAND_BIT;
    }

    // specularAtlas.a stores inverted linear LabPBR emission (255 = 0%, 0 = 100%).
    // specularSample.a >= 1.0 is strictly lossless non-emissive across all mips;
    // for distant diffuse GI hits (specLod >= 1.0), filtered mip emission conserves
    // energy without mip-0 point-sampling fireflies or distance dropout.
    float emission = 0.0;
    if(specularSample.a < 1.0)
    {
        const float filteredEmission = clamp(1.0 - specularSample.a, 0.0, 1.0);
        if(isExactReceiver || specLod < 1.0)
        {
            const ivec2 specularSize = textureSize(specularAtlas, 0);
            const vec2 emissiveUV = clamp(texCoord, safeMin, safeMax);
            const ivec2 emissiveTexel = ivec2(
                clamp(
                    floor(emissiveUV * vec2(specularSize)),
                    vec2(0.0),
                    vec2(specularSize) - vec2(1.0)
                )
            );
            const float exactEmission = clamp(
                1.0 - texelFetch(specularAtlas, emissiveTexel, 0).a,
                0.0,
                1.0
            );
            const float filterBlend = isExactReceiver ? 0.0 : smoothstep(0.25, 1.0, specLod);
            emission = mix(exactEmission, filteredEmission, filterBlend);
        }
        else
        {
            emission = filteredEmission;
        }
    }

    payload.roughness = roughness;
    payload.f0Metal = f0Metal;
    payload.emission = albedoColor.rgb * (emission * 10.0);
}
