


// =====================================================
// T11 - Deterministic scene reflection for glass
//
// Exactly one first-surface reflection ray.  It follows the geometric mirror
// direction and returns either the real opaque-scene radiance at its first
// hit, or the existing miss-shader sky radiance.  Water and later transparent
// hits deliberately contribute nothing here.
#ifndef ORION_GLASS_REFL_CLUSTER_ESCAPE
#define ORION_GLASS_REFL_CLUSTER_ESCAPE 1
#endif


vec3 traceGlassSceneReflectionOneRay(
    vec3 glassSurfacePosition,
    vec3 glassNormal,
    vec3 viewDir,
    vec3 sunDirection
)
{
    vec3 N = normalize(glassNormal);
    vec3 V = normalize(viewDir);
    float NdotV = max(dot(N, V), 0.0);
    if(NdotV <= 0.0)
    {
        return vec3(0.0);
    }

    vec3 reflectionDirection =
        normalize(reflect(-V, N));

    const float glassReflCamDist =
        length(glassSurfacePosition - cam.viewInverse[3].xyz);
    // 2026-11-29 (Batch AW): 堆叠玻璃群内部反射允许 3 步有效穿透并免费跳过共面，
    // 耗尽时补一发 0x04u 不透明/天空逃逸射线，彻底消除玻璃簇反射变黑。
    const int maxGlassReflectSteps =
        (cam.frameCount != 0xFFFFFFFFu) ? 3 : 0;

    vec3 currentOrigin =
        glassSurfacePosition + N * 0.002 + reflectionDirection * 0.001;
    vec3 currentDirection = reflectionDirection;
    vec3 throughput = vec3(1.0);
    vec3 reflectedSceneRadiance = vec3(0.0);
    float accumulatedDistance = 0.0;
    bool recordedFirstGuide = false;
    bool appliedTranslucentTint = false;
    bool reachedTerminus = false;
    int internalGlassSkips = 0;
    rrGlassReflectionHitDistance = 65504.0;
    rrGlassReflectionHitPos = vec3(0.0);
    rrGlassReflectionHitFinite = false;
    rrGlassReflectionDemodAlbedo = vec3(0.0);
    rrGlassReflectionDemodValid = false;

    for(int step = 0; step < maxGlassReflectSteps; ++step)
    {
        hit.hitDistance = 1.0;
        hit.albedoPacked = packAlbedoUnorm(vec3(1.0));
        hit.state = makeTraceState(RT_PURPOSE_FULL) |
            RT_STATE_NO_SUN_DISK_BIT |
            RT_STATE_NO_SUN_GLOW_BIT |
            RT_STATE_GI_NO_POM_BIT |
            RT_STATE_GI_SKIP_CLOUDS_BIT |
            RT_STATE_EXACT_RECEIVER_BIT;

#if defined(RT_ENABLE_SER) && ORION_SER_FUSED_ONLY
        serTraceRay(
            currentOrigin,
            0.01,
            currentDirection,
            10000.0,
            secondaryTraverseFlags(),
            0xcfu,
            0u
        );
#else
#ifdef RT_ENABLE_SER
        // Perf-L10.8: same ray, same flags; SER only reschedules the hit shader.
        if(cam.perfSerAb.z != 0u)
        {
            serTraceRay(
                currentOrigin,
                0.01,
                currentDirection,
                10000.0,
                secondaryTraverseFlags(),
                0xcfu,
                0u
            );
        }
        else
#endif
        {
            #ifdef ORION_RT_STAGE_COUNTERS
            rtCntRayIssued();
            #endif
            traceRayEXT(
                topLevelAS,
                secondaryTraverseFlags(),
                0xcfu,
                0,
                0,
                0,
                currentOrigin,
                0.01,
                currentDirection,
                10000.0,
                0
            );
        }
#endif

        if(payload.hitDistance < 0.0)
        {
            rrGlassReflectionHitDistance = 65504.0;
            rrGlassReflectionHitFinite = false;
            rrGlassReflectionDemodValid = false;
            reflectedSceneRadiance +=
                throughput * unpackAlbedoUnorm(payload.albedoPacked);
            reachedTerminus = true;
            break;
        }

        float hitDist = payload.hitDistance;
        vec3 hitPos = currentOrigin + currentDirection * hitDist;
        vec3 hitNormal = normalize(payload.normal);
        vec3 hitAlbedo = unpackAlbedoUnorm(payload.albedoPacked);
        float hitMatId = getLegacyMaterialId(payload.state);
        float hitRoughness = payload.roughness;
        float hitF0Metal = payload.f0Metal;
        vec3 hitEmission = payload.emission;
        float hitPomSelfShadow = payload.pomSelfShadow;

        accumulatedDistance += hitDist;

        if(hitMatId <= 0.5)
        {
            rrGlassReflectionHitDistance = accumulatedDistance;
            rrGlassReflectionHitPos = hitPos;
            rrGlassReflectionHitFinite = true;

#if GI_GLASS_DOMINANT_GUIDE
            if(!recordedFirstGuide)
            {
                glassReflectionReceiverValid = true;
                glassReflectionReceiverNormal = hitNormal;
                glassReflectionReceiverAlbedo =
                    clamp(hitAlbedo, vec3(0.0), vec3(1.0));
                glassReflectionReceiverRoughness =
                    clamp(hitRoughness, 0.0, 1.0);
                recordedFirstGuide = true;
            }
#endif

            vec3 reflectionHitEmission =
                hitEmission +
                evaluateVLIEmitterRadianceAtHit(
                    hitPos,
                    hitNormal,
                    hitAlbedo
                );

            const float reflHitMetallic =
                decodeMetallicFromCode(decodeF0MetalCode(hitF0Metal));
            const vec3 reflHitDiffuse =
                clamp(hitAlbedo, vec3(0.0), vec3(1.0)) * (1.0 - reflHitMetallic);
            if(max(reflectionHitEmission.r, max(reflectionHitEmission.g, reflectionHitEmission.b)) <= 1.0e-4 &&
               max(reflHitDiffuse.r, max(reflHitDiffuse.g, reflHitDiffuse.b)) > 0.001)
            {
                rrGlassReflectionDemodAlbedo = reflHitDiffuse;
                rrGlassReflectionDemodValid = true;
            }

            const vec3 reflSkyZenith =
                samplePhysicalClearSkyForAerialPerspective(vec3(0.0, 1.0, 0.0));
            vec3 reflSkyHemiDir =
                normalize(mix(hitNormal, vec3(0.0, 1.0, 0.0), 0.45));
            reflSkyHemiDir.y = max(reflSkyHemiDir.y, 0.03);
            const vec3 reflSkySample =
                samplePhysicalClearSkyForAerialPerspective(normalize(reflSkyHemiDir));
            const vec3 reflSkyGi = max(
                mix(reflSkyZenith, reflSkySample, 0.55),
                reflSkyZenith * 0.50);
            const float reflHemiLift = mix(
                0.68,
                1.0,
                clamp(hitNormal.y * 0.5 + 0.5, 0.0, 1.0));
            const vec3 reflIndirect =
                hitAlbedo * (
                    reflSkyGi * (0.55 * 1.8 * 0.60) * reflHemiLift +
                    evaluateDeterministicIndirectAmbient(hitNormal, 0.60)
                );

            // 2026-11-27: 玻璃反射禁用 SHaRC 短窗有噪缓存查询，统一走 100% 确定性着色，
            // 彻底消除倒影沸腾闪动。
            reflectedSceneRadiance +=
                throughput * (
                    reflectionHitEmission +
                    evaluateDirectSunLightingDiffuseInMedium(
                        hitPos,
                        hitNormal,
                        hitAlbedo,
                        hitF0Metal,
                        hitPomSelfShadow,
                        sunDirection,
                        false
                    ) +
                    evaluateVPTExactFaceDirectLighting(
                        hitPos,
                        hitNormal,
                        hitAlbedo
                    ) +
                    evaluateDynamicLightDeterministicDirect(
                        hitPos,
                        hitNormal,
                        hitAlbedo,
                        glassReflCamDist
                    ) +
                    reflIndirect
                );

            reachedTerminus = true;
            break;
        }
        else if(hitMatId < 2.5)
        {
            vec3 waterNormal =
                dot(hitNormal, currentDirection) > 0.0
                    ? -hitNormal
                    : hitNormal;
            float waterCos =
                clamp(-dot(currentDirection, waterNormal), 0.0, 1.0);
            float waterF = fresnelSchlickScalar(waterCos, 0.02);
            vec3 waterMirrorDir =
                normalize(reflect(currentDirection, waterNormal));
            vec3 waterReflSky = mix(
                waterScatterColorAt(hitPos.xz) * getSurfaceAmbientRadiance() * 0.6,
                samplePhysicalClearSkyForAerialPerspective(waterMirrorDir),
                smoothstep(-0.05, 0.25, waterMirrorDir.y)
            );
            vec3 waterTransBase =
                hitAlbedo * evaluateDeterministicIndirectAmbient(waterNormal, 0.85);

            reflectedSceneRadiance +=
                throughput * mix(waterTransBase, waterReflSky, waterF);

            rrGlassReflectionHitDistance = accumulatedDistance;
            rrGlassReflectionHitPos = hitPos;
            rrGlassReflectionHitFinite = true;
            rrGlassReflectionDemodValid = false;
            reachedTerminus = true;
            break;
        }
        else
        {
            reflectedSceneRadiance += throughput * hitEmission;

            if(hitDist < 0.02 && internalGlassSkips < 3)
            {
                currentOrigin = hitPos + currentDirection * 0.002;
                ++internalGlassSkips;
                --step;
                continue;
            }

            vec3 faceNormal =
                dot(hitNormal, currentDirection) > 0.0
                    ? -hitNormal
                    : hitNormal;
            float faceCos =
                clamp(-dot(currentDirection, faceNormal), 0.0, 1.0);
            float faceF = min(fresnelSchlickScalar(faceCos, 0.04), 0.08);
            vec3 faceTint = isClearGlassHit(payload.state)
                ? vec3(1.0)
                : (appliedTranslucentTint
                    ? vec3(1.0)
                    : clamp(hitAlbedo, vec3(0.0), vec3(1.0)));
            appliedTranslucentTint = true;

            throughput *= (1.0 - faceF) * faceTint;
            if(max(throughput.r, max(throughput.g, throughput.b)) < 0.02)
            {
                rrGlassReflectionHitDistance = accumulatedDistance;
                reachedTerminus = true;
                break;
            }

            currentOrigin = hitPos + currentDirection * 0.002;
            continue;
        }
    }

    if(!reachedTerminus)
    {
#if ORION_GLASS_REFL_CLUSTER_ESCAPE
        hit.hitDistance = 1.0;
        hit.albedoPacked = packAlbedoUnorm(vec3(1.0));
        hit.state = makeTraceState(RT_PURPOSE_FULL) |
            RT_STATE_NO_SUN_DISK_BIT |
            RT_STATE_NO_SUN_GLOW_BIT |
            RT_STATE_GI_NO_POM_BIT |
            RT_STATE_GI_SKIP_CLOUDS_BIT |
            RT_STATE_EXACT_RECEIVER_BIT;
        #ifdef ORION_RT_STAGE_COUNTERS
        rtCntRayIssued();
        #endif
        traceRayEXT(
            topLevelAS,
            secondaryTraverseFlags(),
            0x04u,
            0,
            0,
            0,
            currentOrigin,
            0.01,
            currentDirection,
            10000.0,
            0
        );
        if(payload.hitDistance < 0.0)
        {
            rrGlassReflectionHitDistance = 65504.0;
            rrGlassReflectionHitFinite = false;
            rrGlassReflectionDemodValid = false;
            reflectedSceneRadiance +=
                throughput * unpackAlbedoUnorm(payload.albedoPacked);
        }
        else
        {
            float escDist = payload.hitDistance;
            vec3 escPos = currentOrigin + currentDirection * escDist;
            vec3 escNormal = normalize(payload.normal);
            vec3 escAlbedo = unpackAlbedoUnorm(payload.albedoPacked);
            float escMatId = getLegacyMaterialId(payload.state);
            rrGlassReflectionHitDistance = accumulatedDistance + escDist;
            rrGlassReflectionHitPos = escPos;
            rrGlassReflectionHitFinite = true;
            if(escMatId > 0.5 && escMatId < 2.5)
            {
                rrGlassReflectionDemodValid = false;
                vec3 waterNormal =
                    dot(escNormal, currentDirection) > 0.0
                        ? -escNormal
                        : escNormal;
                float waterCos =
                    clamp(-dot(currentDirection, waterNormal), 0.0, 1.0);
                float waterF = fresnelSchlickScalar(waterCos, 0.02);
                vec3 waterMirrorDir =
                    normalize(reflect(currentDirection, waterNormal));
                vec3 waterReflSky = mix(
                    waterScatterColorAt(escPos.xz) * getSurfaceAmbientRadiance() * 0.6,
                    samplePhysicalClearSkyForAerialPerspective(waterMirrorDir),
                    smoothstep(-0.05, 0.25, waterMirrorDir.y)
                );
                vec3 waterTransBase =
                    escAlbedo * evaluateDeterministicIndirectAmbient(waterNormal, 0.85);
                reflectedSceneRadiance +=
                    throughput * mix(waterTransBase, waterReflSky, waterF);
            }
            else
            {
                vec3 escEmission =
                    payload.emission +
                    evaluateVLIEmitterRadianceAtHit(escPos, escNormal, escAlbedo);
                const float escHitMetallic =
                    decodeMetallicFromCode(decodeF0MetalCode(payload.f0Metal));
                const vec3 escHitDiffuse =
                    clamp(escAlbedo, vec3(0.0), vec3(1.0)) * (1.0 - escHitMetallic);
                if(max(escEmission.r, max(escEmission.g, escEmission.b)) <= 1.0e-4 &&
                   max(escHitDiffuse.r, max(escHitDiffuse.g, escHitDiffuse.b)) > 0.001)
                {
                    rrGlassReflectionDemodAlbedo = escHitDiffuse;
                    rrGlassReflectionDemodValid = true;
                }
                const vec3 reflSkyZenith =
                    samplePhysicalClearSkyForAerialPerspective(vec3(0.0, 1.0, 0.0));
                vec3 reflSkyHemiDir =
                    normalize(mix(escNormal, vec3(0.0, 1.0, 0.0), 0.45));
                reflSkyHemiDir.y = max(reflSkyHemiDir.y, 0.03);
                const vec3 reflSkySample =
                    samplePhysicalClearSkyForAerialPerspective(normalize(reflSkyHemiDir));
                const vec3 reflSkyGi = max(
                    mix(reflSkyZenith, reflSkySample, 0.55),
                    reflSkyZenith * 0.50);
                const float reflHemiLift = mix(
                    0.68,
                    1.0,
                    clamp(escNormal.y * 0.5 + 0.5, 0.0, 1.0));
                const vec3 reflIndirect =
                    escAlbedo * (
                        reflSkyGi * (0.55 * 1.8 * 0.60) * reflHemiLift +
                        evaluateDeterministicIndirectAmbient(escNormal, 0.60)
                    );
                reflectedSceneRadiance +=
                    throughput * (
                        escEmission +
                        evaluateDirectSunLightingDiffuseInMedium(
                            escPos,
                            escNormal,
                            escAlbedo,
                            payload.f0Metal,
                            payload.pomSelfShadow,
                            sunDirection,
                            false
                        ) +
                        evaluateVPTExactFaceDirectLighting(
                            escPos,
                            escNormal,
                            escAlbedo
                        ) +
                        evaluateDynamicLightDeterministicDirect(
                            escPos,
                            escNormal,
                            escAlbedo,
                            glassReflCamDist
                        ) +
                        reflIndirect
                    );
            }
        }
#else
        rrGlassReflectionHitDistance =
            accumulatedDistance > 0.0 ? accumulatedDistance : 65504.0;
        reflectedSceneRadiance +=
            throughput * evaluateDeterministicIndirectAmbient(-currentDirection, 1.0);
#endif
    }

    return reflectedSceneRadiance;
}