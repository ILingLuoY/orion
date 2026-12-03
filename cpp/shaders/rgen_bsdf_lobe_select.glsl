#ifndef RGEN_BSDF_LOBE_SELECT_GLSL
#define RGEN_BSDF_LOBE_SELECT_GLSL

#ifndef ORION_STOCHASTIC_BSDF_LOBE_SPLIT
#define ORION_STOCHASTIC_BSDF_LOBE_SPLIT 1
#endif

int orionComputeGlossySampleLevel(
    float primaryHitDistance,
    float tierScale,
    float glossyFullResDistance,
    bool glossyRoughLodEnabled,
    bool wetPossible,
    int f0MetalCode,
    float roughness,
    float pbr2ReflectionStrength
)
{
    int glossySampleLevel = 0;
    if(primaryHitDistance >= glossyFullResDistance &&
       primaryHitDistance < 128.0 * tierScale)
    {
        glossySampleLevel = 1;
    }
    else if(primaryHitDistance >= 128.0 * tierScale &&
            primaryHitDistance < 160.0 * tierScale)
    {
        glossySampleLevel = 2;
    }
    else if(primaryHitDistance >= 160.0 * tierScale)
    {
        glossySampleLevel = 3;
    }

    if(!wetPossible)
    {
        if(pbr2ReflectionStrength <= 0.0)
        {
            glossySampleLevel = 3;
        }
        else if(glossyRoughLodEnabled)
        {
            if(f0MetalCode <= 15 &&
               (roughness >= 0.80 ||
                (primaryHitDistance >= 40.0 * tierScale && roughness >= 0.65) ||
                (primaryHitDistance >= 72.0 * tierScale && roughness >= 0.50)))
            {
                glossySampleLevel = 3;
            }
            else if(roughness >= 0.65)
            {
                glossySampleLevel = max(glossySampleLevel, 2);
            }
            else if(roughness >= 0.30)
            {
                glossySampleLevel = max(glossySampleLevel, 1);
            }
        }
    }

    return glossySampleLevel;
}

void orionBsdfLobeSelect(
    ivec2 pixelCoord,
    uint frameCount,
    float dryRoughness,
    int dryF0MetalCode,
    int glossySampleLevel,
    bool glossyHalfSample,
    bool glossyQuarterSample,
    float diffuseGILodWeight,
    float sparseRadianceScale,
    bool rainActive,
    bool glossyCandidate,
    bool giCandidate,
    out bool keepGlossy,
    out float glossyWeightMul,
    out bool keepDiffuseGi,
    out float giWeightMul
)
{
    keepGlossy = glossyCandidate &&
        ((glossySampleLevel == 0) ||
         (glossySampleLevel == 1 && glossyHalfSample) ||
         (glossySampleLevel == 2 && glossyQuarterSample));
    glossyWeightMul = 1.0;
    keepDiffuseGi = giCandidate;
    giWeightMul = 1.0;

    // Pure metals (metallic == 1.0 => diffuse albedo factor (1 - metallic) == 0):
    // Diffuse GI contributes identically 0, so always skip Diffuse GI losslessly.
    if(dryF0MetalCode >= 230)
    {
        keepDiffuseGi = false;
        return;
    }

#if ORION_STOCHASTIC_BSDF_LOBE_SPLIT
    // Stochastic single-lobe BSDF split for semi-rough dielectrics when both
    // Glossy and Diffuse GI would otherwise trace on the same pixel.
    // Smooth mirrors (< 0.12), rain/shoreline-wet pixels, and far-field GI (> 2x LOD)
    // keep both lobes unchanged.
    if(glossyCandidate && giCandidate &&
       !rainActive &&
       dryRoughness >= 0.12 &&
       dryF0MetalCode < 230 &&
       diffuseGILodWeight <= 2.0)
    {
        if(glossySampleLevel == 0)
        {
            const float u = fract(
                0.5 +
                0.7548776662 * float(pixelCoord.x) +
                0.5698402910 * float(pixelCoord.y) +
                0.6180339887 * float(frameCount & 1023u));
            const float pSpec = (sparseRadianceScale > 1.05) ? 0.35 : 0.50;
            if(u < pSpec)
            {
                keepGlossy = true;
                glossyWeightMul = 1.0 / pSpec;
                keepDiffuseGi = false;
                giWeightMul = 1.0;
            }
            else
            {
                keepGlossy = false;
                glossyWeightMul = 1.0;
                keepDiffuseGi = true;
                giWeightMul = 1.0 / (1.0 - pSpec);
            }
        }
        else if(glossySampleLevel == 1)
        {
            if(sparseRadianceScale <= 2.1)
            {
                keepGlossy = glossyHalfSample;
                glossyWeightMul = 1.0;
                keepDiffuseGi = !glossyHalfSample;
                giWeightMul = 2.0;
            }
        }
        else if(glossySampleLevel == 2)
        {
            keepGlossy = glossyQuarterSample;
            glossyWeightMul = 1.0;
            keepDiffuseGi = !glossyQuarterSample;
            giWeightMul = 1.0 / 0.75;
        }
    }
#endif
}

#endif
