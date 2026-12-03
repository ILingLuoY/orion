#ifndef FOG_NEURAL_MLP_COMMON_GLSL
#define FOG_NEURAL_MLP_COMMON_GLSL

// Compact FP16-packed 8 -> 16 (SiLU) -> 16 (+res, SiLU) -> 4 (softplus)
// Neural Volumetric Fog Multi-Scattering MLP (976 B UBO, ZERO local arrays).
// Requires `fogNn` UBO (FogNeuralWeights) declared prior.

vec4 fogSilu4(vec4 z)
{
    return z / (vec4(1.0) + exp(-clamp(z, vec4(-18.0), vec4(18.0))));
}

float fogSoftplus1(float z)
{
    if(z > 16.0) return z;
    if(z < -16.0) return exp(z);
    return log(1.0 + exp(z));
}

float fogDotPack8(uvec4 pk, vec4 v0, vec4 v1)
{
    vec4 w0 = vec4(unpackHalf2x16(pk.x), unpackHalf2x16(pk.y));
    vec4 w1 = vec4(unpackHalf2x16(pk.z), unpackHalf2x16(pk.w));
    return dot(w0, v0) + dot(w1, v1);
}

vec4 fogUnpackBias4(uvec4 pk, int halfSlot)
{
    return (halfSlot == 0)
        ? vec4(unpackHalf2x16(pk.x), unpackHalf2x16(pk.y))
        : vec4(unpackHalf2x16(pk.z), unpackHalf2x16(pk.w));
}

#define FOG_L0_ROW(r) fogDotPack8(fogNn.W0[(r)], in0, in1)
#define FOG_L0_VEC4(g) fogSilu4(vec4( \
    FOG_L0_ROW((g)*4+0), FOG_L0_ROW((g)*4+1), FOG_L0_ROW((g)*4+2), FOG_L0_ROW((g)*4+3)) + \
    fogUnpackBias4(fogNn.b0[(g) >> 1], (g) & 1))

#define FOG_DOT_H16(W, r, h0, h1, h2, h3) ( \
    fogDotPack8(W[(r) * 2 + 0], h0, h1) + fogDotPack8(W[(r) * 2 + 1], h2, h3))

#define FOG_L1_VEC4(g, h0, h1, h2, h3) fogSilu4(vec4( \
    FOG_DOT_H16(fogNn.W1, (g)*4+0, h0, h1, h2, h3), \
    FOG_DOT_H16(fogNn.W1, (g)*4+1, h0, h1, h2, h3), \
    FOG_DOT_H16(fogNn.W1, (g)*4+2, h0, h1, h2, h3), \
    FOG_DOT_H16(fogNn.W1, (g)*4+3, h0, h1, h2, h3)) + \
    fogUnpackBias4(fogNn.b1[(g) >> 1], (g) & 1))

vec4 evalFogMLP4(vec4 in0, vec4 in1)
{
    vec4 a0 = FOG_L0_VEC4(0);
    vec4 a1 = FOG_L0_VEC4(1);
    vec4 a2 = FOG_L0_VEC4(2);
    vec4 a3 = FOG_L0_VEC4(3);

    vec4 c0 = FOG_L1_VEC4(0, a0, a1, a2, a3) + a0;
    vec4 c1 = FOG_L1_VEC4(1, a0, a1, a2, a3) + a1;
    vec4 c2 = FOG_L1_VEC4(2, a0, a1, a2, a3) + a2;
    vec4 c3 = FOG_L1_VEC4(3, a0, a1, a2, a3) + a3;

    vec4 ob = vec4(unpackHalf2x16(fogNn.b2.x), unpackHalf2x16(fogNn.b2.y));
    return vec4(
        clamp(fogSoftplus1(FOG_DOT_H16(fogNn.W2, 0, c0, c1, c2, c3) + ob.x), 0.0, 4.0),
        clamp(fogSoftplus1(FOG_DOT_H16(fogNn.W2, 1, c0, c1, c2, c3) + ob.y), 0.0, 4.0),
        clamp(fogSoftplus1(FOG_DOT_H16(fogNn.W2, 2, c0, c1, c2, c3) + ob.z), 0.0, 1.25),
        clamp(fogSoftplus1(FOG_DOT_H16(fogNn.W2, 3, c0, c1, c2, c3) + ob.w), 0.0, 1.0));
}

#endif
