#version 460
#extension GL_EXT_ray_tracing : require
#extension GL_GOOGLE_include_directive : require

#include "hit_payload.glsl"

layout(location = 0) rayPayloadInEXT HitPayload payload;

void main()
{
    payload.hitDistance = gl_HitTEXT;
}
