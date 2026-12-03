#version 460
#extension GL_GOOGLE_include_directive : require

// ============================================================================
// Orion Built-in Far-Field LOD Rasterizer - SSBO Vertex Pulling (Phase 1)
//
// Reads compact 8-byte (uvec2) OrionLodQuad records from binding 1 SSBO via
// gl_VertexIndex (6 vertices per quad, CCW outward winding).
// Projects with Orion's exact CameraUBO.viewProj + DLSS Halton jitter and
// Infinite Reverse-Z (clear=0.0, GREATER_OR_EQUAL).
// ============================================================================

layout(set = 0, binding = 0) uniform CameraProperties
{
    #include "camera_ubo.glsl"
} cam;

layout(set = 0, binding = 1, std430) readonly buffer OrionLodQuadPool
{
    uvec2 quads[];
} quadPool;

struct OrionLodSliceMeta
{
    vec4 originAndXzStep;   // xyz = slice world origin, w = float(xzStep)
    vec4 yStepLodFirstQuad; // x = float(yStep), y = float(lodLevel), z = uintBitsToFloat(firstQuad), w = pad
};

layout(set = 0, binding = 4, std430) readonly buffer OrionLodSliceTable
{
    OrionLodSliceMeta slices[];
} sliceTable;

layout(push_constant) uniform OrionLodPush
{
    vec4 jitterAndMeta;  // xy = DLSS Halton jitter in Vulkan NDC, z = uintBitsToFloat(hasAtlas), w = pad
    ivec4 maskCenterPad; // xy = maskCenterChunkXZ, zw = pad
} pc;

layout(location = 0) out vec2 vLocalUv;
layout(location = 1) out vec3 vWorldPos;
layout(location = 2) out vec3 vRelPos;
layout(location = 3) flat out vec3 vNormal;
layout(location = 4) flat out vec3 vTint;
layout(location = 5) flat out float vSkyAo;
layout(location = 6) flat out uint vAtlasTileId;
layout(location = 7) flat out uint vMatId;
layout(location = 8) flat out float vAux;

const uint kCornerMap[6] = uint[6](0u, 1u, 2u, 0u, 2u, 3u);

void main()
{
    OrionLodSliceMeta sm = sliceTable.slices[uint(gl_InstanceIndex)];
    uint firstQuad = floatBitsToUint(sm.yStepLodFirstQuad.z);

    uint vIdx = uint(gl_VertexIndex);
    uint quadIdx = firstQuad + (vIdx / 6u);
    uint corner = kCornerMap[vIdx % 6u];

    uvec2 q = quadPool.quads[quadIdx];
    uint w0 = q.x;
    uint w1 = q.y;

    float lx = float(w0 & 31u);
    float ly = float((w0 >> 5u) & 31u);
    float lz = float((w0 >> 10u) & 31u);
    float gw = float(((w0 >> 15u) & 31u) + 1u);
    float gh = float(((w0 >> 20u) & 31u) + 1u);
    uint faceDir = (w0 >> 25u) & 7u;
    float skyAo = float((w0 >> 28u) & 15u) * (1.0 / 15.0);

    uint tileId = w1 & 0xFFFu;
    vec3 tint = vec3(
        float((w1 >> 12u) & 15u),
        float((w1 >> 16u) & 15u),
        float((w1 >> 20u) & 15u)
    ) * (1.0 / 15.0);
    uint matId = (w1 >> 24u) & 7u;
    float aux = float((w1 >> 27u) & 15u) * (1.0 / 15.0);

    float xzStep = sm.originAndXzStep.w;
    float yStep = sm.yStepLodFirstQuad.x;

    float x0 = lx * xzStep;
    float y0 = ly * yStep;
    float z0 = lz * xzStep;
    float dx = gw * xzStep;
    float dy = gh * yStep;
    float dz = gw * xzStep;

    vec3 localPos = vec3(0.0);
    vec3 nrm = vec3(0.0, 1.0, 0.0);
    vec2 uv = vec2(0.0);

    if (faceDir == 0u) // +X: u=+Z (gw), v=-Y (gh)
    {
        float x = x0 + xzStep;
        float top = y0 + dy;
        float z1 = z0 + dz;
        nrm = vec3(1.0, 0.0, 0.0);
        if (corner == 0u)      { localPos = vec3(x, top, z0); uv = vec2(0.0, 0.0); }
        else if (corner == 1u) { localPos = vec3(x, top, z1); uv = vec2(dz,  0.0); }
        else if (corner == 2u) { localPos = vec3(x, y0,  z1); uv = vec2(dz,  dy);  }
        else                   { localPos = vec3(x, y0,  z0); uv = vec2(0.0, dy);  }
    }
    else if (faceDir == 1u) // -X: u=-Z (gw), v=-Y (gh)
    {
        float top = y0 + dy;
        float z1 = z0 + dz;
        nrm = vec3(-1.0, 0.0, 0.0);
        if (corner == 0u)      { localPos = vec3(x0, top, z1); uv = vec2(0.0, 0.0); }
        else if (corner == 1u) { localPos = vec3(x0, top, z0); uv = vec2(dz,  0.0); }
        else if (corner == 2u) { localPos = vec3(x0, y0,  z0); uv = vec2(dz,  dy);  }
        else                   { localPos = vec3(x0, y0,  z1); uv = vec2(0.0, dy);  }
    }
    else if (faceDir == 2u) // +Y: u=+X (gw), v=+Z (gh)
    {
        float y = y0 + yStep - (matId == 1u ? 0.06 : 0.0);
        float x1 = x0 + dx;
        float z1 = z0 + gh * xzStep;
        float vz = gh * xzStep;
        nrm = vec3(0.0, 1.0, 0.0);
        if (corner == 0u)      { localPos = vec3(x0, y, z0); uv = vec2(0.0, 0.0); }
        else if (corner == 1u) { localPos = vec3(x0, y, z1); uv = vec2(0.0, vz);  }
        else if (corner == 2u) { localPos = vec3(x1, y, z1); uv = vec2(dx,  vz);  }
        else                   { localPos = vec3(x1, y, z0); uv = vec2(dx,  0.0); }
    }
    else if (faceDir == 3u) // -Y: u=+X (gw), v=+Z (gh)
    {
        float x1 = x0 + dx;
        float z1 = z0 + gh * xzStep;
        float vz = gh * xzStep;
        nrm = vec3(0.0, -1.0, 0.0);
        if (corner == 0u)      { localPos = vec3(x0, y0, z0); uv = vec2(0.0, 0.0); }
        else if (corner == 1u) { localPos = vec3(x1, y0, z0); uv = vec2(dx,  0.0); }
        else if (corner == 2u) { localPos = vec3(x1, y0, z1); uv = vec2(dx,  vz);  }
        else                   { localPos = vec3(x0, y0, z1); uv = vec2(0.0, vz);  }
    }
    else if (faceDir == 4u) // +Z: u=-X (gw), v=-Y (gh)
    {
        float z = z0 + xzStep;
        float x1 = x0 + dx;
        float top = y0 + dy;
        nrm = vec3(0.0, 0.0, 1.0);
        if (corner == 0u)      { localPos = vec3(x1, top, z); uv = vec2(0.0, 0.0); }
        else if (corner == 1u) { localPos = vec3(x0, top, z); uv = vec2(dx,  0.0); }
        else if (corner == 2u) { localPos = vec3(x0, y0,  z); uv = vec2(dx,  dy);  }
        else                   { localPos = vec3(x1, y0,  z); uv = vec2(0.0, dy);  }
    }
    else // 5u (-Z): u=+X (gw), v=-Y (gh)
    {
        float x1 = x0 + dx;
        float top = y0 + dy;
        nrm = vec3(0.0, 0.0, -1.0);
        if (corner == 0u)      { localPos = vec3(x0, top, z0); uv = vec2(0.0, 0.0); }
        else if (corner == 1u) { localPos = vec3(x1, top, z0); uv = vec2(dx,  0.0); }
        else if (corner == 2u) { localPos = vec3(x1, y0,  z0); uv = vec2(dx,  dy);  }
        else                   { localPos = vec3(x0, y0,  z0); uv = vec2(0.0, dy);  }
    }

    vec3 camPos = cam.viewInverse[3].xyz;
    vec3 worldPos = sm.originAndXzStep.xyz + localPos;
    vWorldPos = worldPos;
    vRelPos = worldPos - camPos;
    vLocalUv = uv;
    vNormal = nrm;
    vTint = tint;
    vSkyAo = clamp(skyAo, 0.12, 1.0);
    vAtlasTileId = tileId;
    vMatId = matId;
    vAux = aux;

    vec4 origClip = cam.viewProj * vec4(worldPos, 1.0);
    float lodNearZ = 0.5;
    gl_Position = vec4(
        origClip.x + pc.jitterAndMeta.x * origClip.w,
        -origClip.y + pc.jitterAndMeta.y * origClip.w,
        lodNearZ,
        origClip.w
    );
}
