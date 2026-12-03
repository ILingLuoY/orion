#ifndef CLOUD_NEURAL_MLP_COMMON_GLSL
#define CLOUD_NEURAL_MLP_COMMON_GLSL

// Shared FP16-packed 12 -> 32 (SiLU) -> 32 (+res, SiLU) -> 4 (softplus) MLP & 12-feature extractor.
// Requires `nn` UBO (CloudFroxelNeuralWeights) and `cloud_gta6_core.glsl` included prior.
// ZERO local arrays (`funcArr=0`).

vec4 silu4(vec4 z)
{
    return z / (vec4(1.0) + exp(-clamp(z, vec4(-18.0), vec4(18.0))));
}

float softplus1(float z)
{
    if(z > 16.0) return z;
    if(z < -16.0) return exp(z);
    return log(1.0 + exp(z));
}

float sigmoid1(float z)
{
    return 1.0 / (1.0 + exp(-clamp(z, -16.0, 16.0)));
}

float dotPack8(uvec4 pk, vec4 v0, vec4 v1)
{
    vec4 w0 = vec4(unpackHalf2x16(pk.x), unpackHalf2x16(pk.y));
    vec4 w1 = vec4(unpackHalf2x16(pk.z), unpackHalf2x16(pk.w));
    return dot(w0, v0) + dot(w1, v1);
}

vec4 unpackBias4(uvec4 pk, int halfSlot)
{
    return (halfSlot == 0)
        ? vec4(unpackHalf2x16(pk.x), unpackHalf2x16(pk.y))
        : vec4(unpackHalf2x16(pk.z), unpackHalf2x16(pk.w));
}

#define FRX_L0_ROW(r) (dotPack8(nn.W0[(r) * 2 + 0], in0, in1) + dotPack8(nn.W0[(r) * 2 + 1], in2, in3))
#define FRX_L0_VEC4(g) silu4(vec4(FRX_L0_ROW((g)*4+0), FRX_L0_ROW((g)*4+1), FRX_L0_ROW((g)*4+2), FRX_L0_ROW((g)*4+3)) + unpackBias4(nn.b0[(g) >> 1], (g) & 1))

#define FRX_DOT_H32(W, r, h0, h1, h2, h3, h4, h5, h6, h7) ( \
    dotPack8(W[(r) * 4 + 0], h0, h1) + dotPack8(W[(r) * 4 + 1], h2, h3) + \
    dotPack8(W[(r) * 4 + 2], h4, h5) + dotPack8(W[(r) * 4 + 3], h6, h7))

#define FRX_L1_VEC4(g, h0, h1, h2, h3, h4, h5, h6, h7) silu4(vec4( \
    FRX_DOT_H32(nn.W1, (g)*4+0, h0, h1, h2, h3, h4, h5, h6, h7), \
    FRX_DOT_H32(nn.W1, (g)*4+1, h0, h1, h2, h3, h4, h5, h6, h7), \
    FRX_DOT_H32(nn.W1, (g)*4+2, h0, h1, h2, h3, h4, h5, h6, h7), \
    FRX_DOT_H32(nn.W1, (g)*4+3, h0, h1, h2, h3, h4, h5, h6, h7)) + unpackBias4(nn.b1[(g) >> 1], (g) & 1))

void evalFroxelMLP6(vec4 in0, vec4 in1, vec4 in2, vec4 in3, out vec4 outPrimary, out vec2 outMeta)
{
    vec4 a0 = FRX_L0_VEC4(0);
    vec4 a1 = FRX_L0_VEC4(1);
    vec4 a2 = FRX_L0_VEC4(2);
    vec4 a3 = FRX_L0_VEC4(3);
    vec4 a4 = FRX_L0_VEC4(4);
    vec4 a5 = FRX_L0_VEC4(5);
    vec4 a6 = FRX_L0_VEC4(6);
    vec4 a7 = FRX_L0_VEC4(7);

    vec4 c0 = FRX_L1_VEC4(0, a0, a1, a2, a3, a4, a5, a6, a7) + a0;
    vec4 c1 = FRX_L1_VEC4(1, a0, a1, a2, a3, a4, a5, a6, a7) + a1;
    vec4 c2 = FRX_L1_VEC4(2, a0, a1, a2, a3, a4, a5, a6, a7) + a2;
    vec4 c3 = FRX_L1_VEC4(3, a0, a1, a2, a3, a4, a5, a6, a7) + a3;
    vec4 c4 = FRX_L1_VEC4(4, a0, a1, a2, a3, a4, a5, a6, a7) + a4;
    vec4 c5 = FRX_L1_VEC4(5, a0, a1, a2, a3, a4, a5, a6, a7) + a5;
    vec4 c6 = FRX_L1_VEC4(6, a0, a1, a2, a3, a4, a5, a6, a7) + a6;
    vec4 c7 = FRX_L1_VEC4(7, a0, a1, a2, a3, a4, a5, a6, a7) + a7;

    vec4 ob = vec4(unpackHalf2x16(nn.b2.x), unpackHalf2x16(nn.b2.y));
    vec2 ob2 = unpackHalf2x16(nn.b2.z);
    outPrimary = vec4(
        clamp(softplus1(FRX_DOT_H32(nn.W2, 0, c0, c1, c2, c3, c4, c5, c6, c7) + ob.x), 0.0, 4.0),
        clamp(softplus1(FRX_DOT_H32(nn.W2, 1, c0, c1, c2, c3, c4, c5, c6, c7) + ob.y), 0.0, 8.0),
        clamp(softplus1(FRX_DOT_H32(nn.W2, 2, c0, c1, c2, c3, c4, c5, c6, c7) + ob.z), 0.0, 1.0),
        clamp(softplus1(FRX_DOT_H32(nn.W2, 3, c0, c1, c2, c3, c4, c5, c6, c7) + ob.w), 0.0, 1.0));
    outMeta = vec2(
        clamp(sigmoid1(FRX_DOT_H32(nn.W2, 4, c0, c1, c2, c3, c4, c5, c6, c7) + ob2.x), 0.0, 1.0),
        clamp(sigmoid1(FRX_DOT_H32(nn.W2, 5, c0, c1, c2, c3, c4, c5, c6, c7) + ob2.y), 0.0, 1.0));
}

vec4 evalFroxelMLP(vec4 in0, vec4 in1, vec4 in2, vec4 in3)
{
    vec4 p;
    vec2 m;
    evalFroxelMLP6(in0, in1, in2, in3, p, m);
    return p;
}

void gta6ExtractNeuralFeatures(
    vec3 posAlt,
    float h01Raw,
    vec3 camAlt,
    vec3 lDir,
    Gta6CloudParams p,
    sampler2D cloudMapTex,
    sampler3D baseTex,
    sampler3D detailTex,
    out vec4 f0,
    out vec4 f1,
    out vec4 f2,
    out float outT1Far)
{
    float dh = 0.0;
    float d0 = gta6SampleDensity(posAlt, camAlt, 1.0, true, p, cloudMapTex, baseTex, detailTex, dh);

    float sunNear = gta6SampleDensity(posAlt + lDir *   60.0, camAlt, 1.0, true, p, cloudMapTex, baseTex, detailTex, dh) * 140.0
                  + gta6SampleDensity(posAlt + lDir *  240.0, camAlt, 1.2, true, p, cloudMapTex, baseTex, detailTex, dh) * 260.0;
    float sunMid680  = gta6SampleDensity(posAlt + lDir *  680.0, camAlt, 1.4, true, p, cloudMapTex, baseTex, detailTex, dh) * 600.0;
    float sunMid1500 = gta6SampleDensity(posAlt + lDir * 1500.0, camAlt, 1.6, true, p, cloudMapTex, baseTex, detailTex, dh) * 1200.0;
    float sunMid = sunMid680 + sunMid1500;
    float sunFar  = gta6SampleDensity(posAlt + lDir * 4000.0, camAlt, 1.8, true, p, cloudMapTex, baseTex, detailTex, dh) * 3200.0
                  + gta6SampleDensity(posAlt + lDir * 9500.0, camAlt, 2.0, true, p, cloudMapTex, baseTex, detailTex, dh) * 6400.0;
    outT1Far = exp(-(sunMid1500 + sunFar));

    vec2 hXZ = lDir.xz;
    float hl = length(hXZ);
    vec2 hs2 = (hl > 1.0e-4) ? (hXZ / hl) : vec2(1.0, 0.0);
    vec3 skySideDir = normalize(vec3(hs2.x * 0.62, 0.785, hs2.y * 0.62));
    float skyUp   = gta6SampleDensity(posAlt + vec3(0.0,  220.0, 0.0), camAlt, 1.0, true, p, cloudMapTex, baseTex, detailTex, dh) * 420.0;
    float skySide = gta6SampleDensity(posAlt + skySideDir * 280.0,     camAlt, 1.0, true, p, cloudMapTex, baseTex, detailTex, dh) * 320.0;
    float downOD  = gta6SampleDensity(posAlt + vec3(0.0, -220.0, 0.0), camAlt, 1.0, true, p, cloudMapTex, baseTex, detailTex, dh) * 420.0;
    float antiOD  = gta6SampleDensity(posAlt + vec3(-hs2.x, 0.0, -hs2.y) * 340.0, camAlt, 1.0, true, p, cloudMapTex, baseTex, detailTex, dh) * 480.0;
    float orthOD  = gta6SampleDensity(posAlt + vec3(-hs2.y, 0.0,  hs2.x) * 320.0, camAlt, 1.0, true, p, cloudMapTex, baseTex, detailTex, dh) * 420.0;

    f0 = vec4(1.0 - exp(-d0 * 80.0), clamp(h01Raw, 0.0, 1.0), clamp(lDir.y, -0.2, 1.0), 1.0 - exp(-sunNear * 0.35));
    f1 = vec4(1.0 - exp(-sunMid * 0.18), 1.0 - exp(-sunFar * 0.06), 1.0 - exp(-skyUp * 0.30), 1.0 - exp(-skySide * 0.30));
    f2 = vec4(1.0 - exp(-downOD * 0.30), 1.0 - exp(-antiOD * 0.22), 1.0 - exp(-orthOD * 0.22), clamp(p.thickness / 3000.0, 0.35, 1.05));
}

#endif
