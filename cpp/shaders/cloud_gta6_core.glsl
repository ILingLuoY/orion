#ifndef CLOUD_GTA6_CORE_GLSL
#define CLOUD_GTA6_CORE_GLSL

// Orion v5 Froxel Neural Light Field Cloud Core (2026-12-02).
// Advisor P0-2 photorealistic density field + Frustum-Aligned Froxel mapping.
// Requires camera_ubo.glsl (`cam`) and wind_common.glsl to be included prior.
// ZERO local arrays (`funcArr=0`).

const float GTA6_PI = 3.14159265359;
const float GTA6_INV_4PI = 0.07957747155;
const float GTA6_PLANET_RADIUS = 6360000.0;
const float GTA6_WEATHER_TILE = 40000.0;
const float GTA6_BASE_TILE = 4600.0;
const float GTA6_DETAIL_TILE = 520.0;
const int GTA6_CLIP_XZ = 96;
const int GTA6_CLIP_Y  = 24;
const float GTA6_CLIP_V0 = 160.0; // Cascade 0: 96*160 = 15360 m (+/- 7.68 km)
const float GTA6_CLIP_V1 = 640.0; // Cascade 1: 96*640 = 61440 m (+/- 30.72 km)
const int GTA6_RES_XZ = 48;
const int GTA6_RES_Y  = 12;
const float GTA6_RES_V0 = 320.0;  // 48*320 = 15360 m
const float GTA6_RES_V1 = 1280.0; // 48*1280 = 61440 m
const float GTA6_WIND_BASE_SPEED = 12.0;

vec2 gta6WindOffsetXZ(float timeSec)
{
    float driftMul = clamp(cam.cloudShape2Params.w, 0.0, 3.0);
    return windDirXZ() * (GTA6_WIND_BASE_SPEED * driftMul * windStrength() * timeSec);
}

struct Gta6CloudParams
{
    float bottomHeight;
    float thickness;
    float topHeight;
    float rain;
    float thunder;
    float weatherCoupling;
    float stormBuild;
    float coverage;
    float sigmaT;
    float noiseScale;
    float cloudType;
    float erosionStrength;
    float baseErosion;
    float msStrength;
    float silverSpread;
    float silverStrength;
    float stormDarkness;
    float lightningStrength;
    float sunsetWarmth;
    float viewDistance;
    float clusterBreakup;
    float onlineResidual;
    float weatherScale;
    float profileCurve;
    float wispyStrength;
    float powderEffect;
    float virgaStrength;
    float alpenglowContrast;
    float driftSpeedMul;
    float convectionSpeed;
    vec2 anchorXZ;
    float timeSec;
    int viewSteps;
};

Gta6CloudParams gta6LoadCloudParams()
{
    Gta6CloudParams p;
    p.bottomHeight = max(cam.cloudParams0.x, 96.0);
    p.thickness = max(cam.cloudParams0.y, 256.0);
    p.topHeight = p.bottomHeight + p.thickness;
    p.rain = clamp(cam.weatherParams.x, 0.0, 1.0);
    p.thunder = clamp(cam.weatherParams.y, 0.0, 1.0);
    p.weatherCoupling = clamp(cam.cloudSkyHueParams.w, 0.0, 2.0);
    p.stormBuild = clamp((p.rain * 0.85 + p.thunder * 0.70) * p.weatherCoupling, 0.0, 1.35);
    p.coverage = clamp(mix(cam.cloudParams0.z, 0.94, clamp(p.stormBuild * 0.85, 0.0, 1.0)), 0.05, 0.96);
    p.sigmaT = 0.026 * (clamp(cam.cloudParams0.w, 0.25, 5.0) / 1.80) * (1.0 + p.stormBuild * 0.35);
    p.noiseScale = clamp(cam.cloudParams3.z / 0.55, 0.45, 2.5);
    p.cloudType = clamp(cam.cloudParams5.x + p.stormBuild * 0.30, 0.0, 1.0);
    p.erosionStrength = clamp(cam.cloudParams5.y, 0.0, 2.0);
    p.baseErosion = clamp(cam.cloudLightParams2.w, 0.0, 1.5);
    p.msStrength = clamp(cam.cloudParams6.x > 0.001 ? cam.cloudParams6.x : 0.85, 0.0, 1.5);
    p.silverSpread = clamp(cam.cloudLightParams2.y, 0.0, 2.0);
    p.silverStrength = clamp(cam.cloudParams2.z, 0.0, 1.0);
    p.stormDarkness = clamp(cam.cloudSkyHueParams.x, 0.0, 2.0);
    p.lightningStrength = clamp(cam.cloudSkyHueParams.y, 0.0, 3.0);
    p.sunsetWarmth = clamp(cam.cloudSkyHueParams.z, 0.0, 2.0);
    p.viewDistance = clamp(cam.cloudParams1.z, 4000.0, 60000.0);
    p.clusterBreakup = clamp(cam.cloudTemporalParams.w, 0.0, 1.5);
    p.onlineResidual = clamp(cam.cloudAerialParams.w, 0.0, 1.0);
    p.weatherScale = mix(0.65, 1.85, clamp(cam.cloudParams1.y, 0.0, 1.0));
    p.profileCurve = clamp(cam.cloudShape2Params.z > 0.05 ? cam.cloudShape2Params.z : 1.15, 0.35, 2.5);
    p.wispyStrength = clamp(cam.cloudDetailParams.x, 0.0, 2.0);
    p.powderEffect = clamp(cam.cloudLightParams2.x, 0.0, 2.0);
    p.virgaStrength = clamp(cam.cloudMoonParams.z, 0.0, 2.0);
    p.alpenglowContrast = clamp(cam.cloudMoonParams.w, 0.0, 2.0);
    p.driftSpeedMul = clamp(cam.cloudShape2Params.w, 0.0, 3.0);
    p.convectionSpeed = clamp(cam.cloudDetailParams.y, 0.0, 3.0);
    p.anchorXZ = cam.cloudParams3.xy;
    p.timeSec = max(uintBitsToFloat(cam.padding), 0.0);
    p.viewSteps = int(clamp(cam.cloudParams2.x, 32.0, 96.0));
    return p;
}

float gta6Remap01(float v, float lo, float hi)
{
    return clamp((v - lo) / max(hi - lo, 1.0e-4), 0.0, 1.0);
}

// Exact mathematical positive modulo in [0, m-1] using unsigned OpUMod (zero GLSL signed '%' UB).
int gta6PosMod(int a, int m)
{
    uint u = uint(a + m * 1048576);
    return int(u % uint(m));
}

// Numerically stable spherical shell intersection.
float gta6IntersectShell(float originR, float rayDirY, float sphereR)
{
    float b = originR * rayDirY;
    float c0 = originR * originR - sphereR * sphereR;
    float d = b * b - c0;
    if(d < 0.0)
    {
        return -1.0;
    }
    float s = sqrt(d);
    float q = -(b + (b >= 0.0 ? s : -s));
    if(abs(q) < 1.0e-9)
    {
        return 0.0;
    }
    return c0 / q;
}

float gta6Height01(vec3 posAlt, Gta6CloudParams p)
{
    float r = length(posAlt + vec3(0.0, GTA6_PLANET_RADIUS, 0.0));
    return (r - (GTA6_PLANET_RADIUS + p.bottomHeight)) / max(p.thickness, 1.0);
}

float gta6HeightProfile(float h, float ct, float profileCurve)
{
    float bot = smoothstep(0.0, 0.12, h);
    float curveT = clamp((profileCurve - 0.4) / 1.8, 0.0, 1.0);
    float topH = clamp(mix(0.42, 0.96, ct) * mix(0.76, 1.12, curveT), 0.35, 0.98);
    float topSoft = mix(0.55, 0.72, curveT);
    float top = 1.0 - smoothstep(topH * topSoft, topH, h);
    return bot * top;
}

// Advisor P0-2 photorealistic cloud density (zero-domain-gap parity with train_v5.cpp)
float gta6SampleDensity(
    vec3 posAlt,
    vec3 camAlt,
    float detailMip,
    bool simpleMode,
    Gta6CloudParams p,
    sampler2D cloudMapTex,
    sampler3D baseTex,
    sampler3D detailTex,
    out float outH01)
{
    outH01 = gta6Height01(posAlt, p);
    if(outH01 <= 0.0 || outH01 >= 1.0)
    {
        return 0.0;
    }

    vec2 windDir = windDirXZ();
    vec2 windUV = gta6WindOffsetXZ(p.timeSec);
    vec2 pXZ = posAlt.xz - windUV - windDir * (outH01 * 260.0);

    vec4 cmap = textureLod(cloudMapTex, pXZ / (GTA6_WEATHER_TILE * p.weatherScale) + 0.5, 0.0);
    float cov = clamp(cmap.r, 0.0, 1.0);
    if(cov <= 0.05)
    {
        return 0.0;
    }

    float topMod = max(cmap.b, 0.35);
    float hMeters = outH01 * p.thickness;
    vec3 bUvw = vec3(pXZ.x, hMeters, pXZ.y) / (GTA6_BASE_TILE / p.noiseScale);
    vec4 b = textureLod(baseTex, bUvw, simpleMode ? 1.5 : 0.0);

    // Base undulation (p.baseErosion) + per-tower topMod height modulation
    float baseUndulate = (1.0 - b.g) * (0.14 * p.baseErosion) * (1.0 - smoothstep(0.0, 0.32, outH01));
    float effH01 = clamp((outH01 - baseUndulate) / topMod, 0.0, 1.0);
    float hg = gta6HeightProfile(effH01, cmap.g, p.profileCurve);
    if(hg <= 0.002)
    {
        return 0.0;
    }

    // Height-stratified billowing cauliflower domes (base.b) + anvil/wispy tops (base.a)
    float billowHeight = smoothstep(0.10, 0.34, outH01) * (1.0 - smoothstep(0.76, 0.98, outH01));
    float anvilHeight = smoothstep(0.60, 0.94, outH01) * smoothstep(0.32, 0.85, cmap.g);
    float billowPuff = mix(b.g, max(b.g, b.b * 1.08), 0.58 * billowHeight);
    float bodyNoise = mix(b.r, b.a, 0.34 * anvilHeight);

    float baseShape = gta6Remap01(bodyNoise, (1.0 - billowPuff) * 0.46, 0.92) * hg;
    float shaped = gta6Remap01(baseShape, 1.0 - cov * 0.92, 1.0);
    if(shaped <= 0.005)
    {
        return 0.0;
    }

    float density = shaped;
    if(!simpleMode && p.erosionStrength > 0.01)
    {
        float convectY = p.timeSec * (2.5 * p.convectionSpeed);
        vec3 dPos = vec3(pXZ.x, hMeters - convectY, pXZ.y);
        float dTile = GTA6_DETAIL_TILE / p.noiseScale;
        vec4 dn = textureLod(detailTex, dPos / dTile, max(detailMip, 0.0));
        float curlAmp = (38.0 + 72.0 * p.wispyStrength) * mix(0.75, 1.35, smoothstep(0.55, 0.95, outH01));
        vec3 curl = (dn.gba - 0.5) * curlAmp;
        float hf = textureLod(detailTex, (dPos + curl) / dTile, max(detailMip, 0.0)).r;
        float hfRounded = mix(hf, pow(max(hf, 1.0e-4), 0.78), billowHeight * 0.65);
        float erodeMask = smoothstep(0.05, 0.24, outH01) * (1.0 - shaped * mix(0.62, 0.44, clamp(p.wispyStrength * 0.5, 0.0, 1.0)));
        density = gta6Remap01(shaped, (1.0 - hfRounded) * ((0.26 + 0.12 * p.wispyStrength) * p.erosionStrength * erodeMask), 1.0);
    }

    // Gentle halo trim + linear volumetric body (no S-curve paper-cut cliff)
    density = clamp((density - 0.015) / 0.985, 0.0, 1.0);
    if(density <= 0.001)
    {
        return 0.0;
    }

    float ramp = mix(0.85, 1.45, smoothstep(0.0, 0.28, outH01));
    float distFade = 1.0 - smoothstep(p.viewDistance * 0.72, p.viewDistance, length(posAlt - camAlt));
    float finalDensity = density * ramp * distFade * p.sigmaT;
    if(p.virgaStrength > 0.01 && (p.rain > 0.15 || p.thunder > 0.15) && outH01 < 0.24 && cov > 0.42)
    {
        float virgaMask = smoothstep(0.24, 0.02, outH01) * smoothstep(0.42, 0.78, cov) * clamp(max(p.rain, p.thunder), 0.0, 1.0);
        finalDensity += virgaMask * p.virgaStrength * 0.22 * smoothstep(0.30, 0.80, b.a) * distFade * p.sigmaT;
    }
    return finalDensity;
}

// ---- World-Space 2-Cascade Toroidal Clipmap (96 x 48 x 96: Cascade 0 [0..23] @ 160m, Cascade 1 [24..47] @ 640m) ----
void gta6SampleWorldClipmap(
    vec3 posAlt,
    float h01,
    vec3 camAlt,
    sampler3D clip0Tex,
    sampler3D clip1Tex,
    out vec4 outL0,
    out vec4 outL1)
{
    vec2 snap0 = (floor(camAlt.xz / GTA6_CLIP_V0) + 0.5) * GTA6_CLIP_V0;
    vec2 snap1 = (floor(camAlt.xz / GTA6_CLIP_V1) + 0.5) * GTA6_CLIP_V1;
    float halfSpan0 = float(GTA6_CLIP_XZ) * 0.5 * GTA6_CLIP_V0;
    float halfSpan1 = float(GTA6_CLIP_XZ) * 0.5 * GTA6_CLIP_V1;
    float edge0 = max(abs(posAlt.x - snap0.x), abs(posAlt.z - snap0.y)) / halfSpan0;
    float edge1 = max(abs(posAlt.x - snap1.x), abs(posAlt.z - snap1.y)) / halfSpan1;

    float hClamped = clamp(h01, 0.0, 1.0);
    vec2 uw0 = fract(posAlt.xz / (float(GTA6_CLIP_XZ) * GTA6_CLIP_V0));
    vec2 uw1 = fract(posAlt.xz / (float(GTA6_CLIP_XZ) * GTA6_CLIP_V1));
    float v0 = (0.5 + hClamped * float(GTA6_CLIP_Y - 1)) / float(GTA6_CLIP_Y * 2);
    float v1 = (float(GTA6_CLIP_Y) + 0.5 + hClamped * float(GTA6_CLIP_Y - 1)) / float(GTA6_CLIP_Y * 2);

    vec3 uvw0 = vec3(uw0.x, v0, uw0.y);
    vec3 uvw1 = vec3(uw1.x, v1, uw1.y);

    if(edge0 < 0.86)
    {
        outL0 = textureLod(clip0Tex, uvw0, 0.0);
        outL1 = textureLod(clip1Tex, uvw0, 0.0);
    }
    else if(edge0 < 0.96)
    {
        float blend = smoothstep(0.86, 0.96, edge0);
        vec4 c0L0 = textureLod(clip0Tex, uvw0, 0.0);
        vec4 c0L1 = textureLod(clip1Tex, uvw0, 0.0);
        vec4 c1L0 = textureLod(clip0Tex, uvw1, 0.0);
        vec4 c1L1 = textureLod(clip1Tex, uvw1, 0.0);
        outL0 = mix(c0L0, c1L0, blend);
        outL1 = mix(c0L1, c1L1, blend);
    }
    else
    {
        outL0 = textureLod(clip0Tex, uvw1, 0.0);
        outL1 = textureLod(clip1Tex, uvw1, 0.0);
    }

    if(edge1 > 0.92)
    {
        float farFade = smoothstep(0.92, 1.0, edge1);
        outL0 = mix(outL0, vec4(1.0, 0.04, 0.14, 0.0), farFade);
        outL1 = mix(outL1, vec4(mix(0.35, 0.70, hClamped), 0.35, 0.50, 0.25), farFade);
    }
}

float gta6HG(float cosTheta, float g)
{
    float g2 = g * g;
    float denom = max(1.0 + g2 - 2.0 * g * cosTheta, 1.0e-4);
    return GTA6_INV_4PI * (1.0 - g2) / (denom * sqrt(denom));
}

float gta6EvalDualHG(float mu, float gf, float gb, float wf)
{
    return wf * gta6HG(mu, gf) + (1.0 - wf) * gta6HG(mu, gb);
}

// Returns (p1 [k=1], p2 [k=2], p3p [k>=3], pSilver) in a single vec4 (zero arrays).
// Calibrated for parallel sunlight across 360 deg: balanced Mie forward + genuine backscatter lobe,
// plus omega=0.999 energy-restored high-order diffuse reflection on sunlit anti-solar faces.
vec4 gta6ComputeV5Phases(float cosTheta, float silverSpread, float phaseFloor)
{
    float p1 = gta6EvalDualHG(cosTheta, 0.72, -0.42, 0.62);
    float p2 = gta6EvalDualHG(cosTheta, 0.48, -0.28, 0.50);
    float backBias = 1.0 + 0.30 * smoothstep(0.15, -0.85, cosTheta);
    float p3p = GTA6_INV_4PI * 1.32 * backBias;
    float silverG = clamp(mix(0.82, 0.91, clamp(silverSpread * 0.5, 0.0, 1.0)), 0.78, 0.92);
    float pSilver = gta6HG(cosTheta, silverG);
    return vec4(max(p1, phaseFloor), max(p2, phaseFloor), max(p3p, phaseFloor), pSilver);
}

#endif
