#ifndef SKY_HILLAIRE_LUT_GLSL
#define SKY_HILLAIRE_LUT_GLSL

// =============================================================================
// sky_hillaire_lut.glsl — Full Physical Hillaire 2020 Atmosphere (4-LUT)
//
// References:
//   - Sébastien Hillaire, "A Scalable and Production Ready Sky and Atmosphere
//     Rendering Technique" (EGSR 2020)
//   - self-trained neural cloud atmosphere architecture: runtime-parameterized UBO coefficients,
//     32-dir/64-dir LDS multi-scattering reduction, Cornette-Shanks Mie phase,
//     3D Aerial Perspective Volume LUT.
//
// Units:
//   - Lengths in km, extinction/scattering coefficients in 1/km.
//   - Irradiance/Radiance in unified engine radiometric units
//     (default E_sun_TOA = 5.04 => L_white_direct(55deg) = 1.3673).
// =============================================================================

const float SKY_HIL_PI = 3.14159265358979323846;
const float SKY_HIL_INV_4PI = 0.07957747154594767;

// Geometry (km)
const float SKY_HIL_BOTTOM_KM = 6360.0;
const float SKY_HIL_TOP_KM = 6420.0;

// Scale heights & Ozone tent profile (km)
const float SKY_HIL_RAYLEIGH_H_KM = 8.0;
const float SKY_HIL_MIE_H_KM = 1.2;
const float SKY_HIL_OZONE_CENTER_KM = 25.0;
const float SKY_HIL_OZONE_WIDTH_KM = 15.0;

// Aerial Perspective 3D LUT max distance (km = 16,000 blocks)
const float SKY_HIL_AP_MAX_DIST_KM = 16.0;

// Earth sea-level base coefficients (1/km)
const vec3 SKY_HIL_BASE_BETA_RAYLEIGH = vec3(5.802e-3, 13.558e-3, 33.100e-3);
const vec3 SKY_HIL_BASE_BETA_MIE_SCATTER = vec3(3.996e-3);
const vec3 SKY_HIL_BASE_BETA_OZONE = vec3(0.650e-3, 1.881e-3, 0.085e-3);

struct SkyAtmoParams
{
    vec3 betaRayleigh;
    vec3 betaMieScatter;
    vec3 betaMieExtinct;
    vec3 betaOzone;
    float mieG;
    float multiScatterScale;
    float aerialScale;
    float nightAirglowScale;
    float sunIrradianceTOA;
    float moonIrradianceTOA;
    float groundAlbedo;
};

SkyAtmoParams skyAtmoFromUbo(vec4 p0, vec4 p1, vec4 p2)
{
    SkyAtmoParams a;
    if(p2.w > 0.5)
    {
        float rScale = clamp(p0.x, 0.1, 5.0);
        float mScale = clamp(p0.y, 0.01, 10.0);
        float gVal = clamp(p0.z, 0.1, 0.95);
        float oScale = clamp(p0.w, 0.0, 5.0);
        float absRatio = clamp(p2.x, 0.0, 2.0);

        a.betaRayleigh = SKY_HIL_BASE_BETA_RAYLEIGH * rScale;
        a.betaMieScatter = SKY_HIL_BASE_BETA_MIE_SCATTER * mScale;
        a.betaMieExtinct = a.betaMieScatter * (1.0 + absRatio);
        a.betaOzone = SKY_HIL_BASE_BETA_OZONE * oScale;
        a.mieG = gVal;
        a.multiScatterScale = clamp(p1.x, 0.0, 3.0);
        a.aerialScale = clamp(p1.y, 0.0, 5.0);
        a.nightAirglowScale = clamp(p1.z, 0.0, 5.0);
        a.sunIrradianceTOA = max(p1.w, 0.0);
        a.groundAlbedo = clamp(p2.y, 0.0, 1.0);
        a.moonIrradianceTOA = max(p2.z, 0.0);
    }
    else
    {
        a.betaRayleigh = SKY_HIL_BASE_BETA_RAYLEIGH;
        a.betaMieScatter = SKY_HIL_BASE_BETA_MIE_SCATTER;
        a.betaMieExtinct = SKY_HIL_BASE_BETA_MIE_SCATTER * 1.111111;
        a.betaOzone = SKY_HIL_BASE_BETA_OZONE;
        a.mieG = 0.80;
        a.multiScatterScale = 1.0;
        a.aerialScale = 1.0;
        a.nightAirglowScale = 1.0;
        a.sunIrradianceTOA = 5.04;
        a.groundAlbedo = 0.10;
        a.moonIrradianceTOA = 0.12;
    }
    return a;
}

// --- Phase functions --------------------------------------------------------
float skyHilRayleighPhase(float cosTheta)
{
    return (3.0 / (16.0 * SKY_HIL_PI)) * (1.0 + cosTheta * cosTheta);
}

// Cornette-Shanks Mie phase (matches NC CS_SkyView 3/(8*pi) normalization)
float skyHilMiePhase(float cosTheta, float g)
{
    float g2 = g * g;
    float denom = max(1.0 + g2 - 2.0 * g * cosTheta, 1.0e-4);
    return (3.0 / (8.0 * SKY_HIL_PI)) *
        ((1.0 - g2) / max(2.0 + g2, 1.0e-4)) *
        (1.0 + cosTheta * cosTheta) /
        (denom * sqrt(denom));
}

// --- Medium profiles --------------------------------------------------------
void skyHilDensities(
    float altitudeKm,
    out float rayleighDensity,
    out float mieDensity,
    out float ozoneDensity)
{
    float h = max(altitudeKm, 0.0);
    rayleighDensity = exp(-h / SKY_HIL_RAYLEIGH_H_KM);
    mieDensity = exp(-h / SKY_HIL_MIE_H_KM);
    ozoneDensity = clamp(
        1.0 - abs(h - SKY_HIL_OZONE_CENTER_KM) / SKY_HIL_OZONE_WIDTH_KM,
        0.0,
        1.0);
}

void skyHilSampleMedium(
    SkyAtmoParams atmo,
    float altitudeKm,
    out vec3 sigmaR,
    out vec3 sigmaMs,
    out vec3 sigmaExt)
{
    float dR;
    float dM;
    float dO;
    skyHilDensities(altitudeKm, dR, dM, dO);

    sigmaR = atmo.betaRayleigh * dR;
    sigmaMs = atmo.betaMieScatter * dM;
    vec3 sigmaMe = atmo.betaMieExtinct * dM;
    vec3 sigmaO = atmo.betaOzone * dO;

    sigmaExt = sigmaR + sigmaMe + sigmaO;
}

// --- Ray-sphere intersection ------------------------------------------------
bool skyHilRaySphere(
    vec3 origin,
    vec3 direction,
    float radius,
    out float t0,
    out float t1)
{
    float b = dot(origin, direction);
    float c = dot(origin, origin) - radius * radius;
    float discriminant = b * b - c;
    if(discriminant < 0.0)
    {
        t0 = 0.0;
        t1 = 0.0;
        return false;
    }
    float root = sqrt(discriminant);
    t0 = -b - root;
    t1 = -b + root;
    return true;
}

float skyHilDistanceToTop(float r, float mu)
{
    float discriminant = r * r * (mu * mu - 1.0) + SKY_HIL_TOP_KM * SKY_HIL_TOP_KM;
    if(discriminant < 0.0)
    {
        return 0.0;
    }
    return max(-r * mu + sqrt(discriminant), 0.0);
}

// Planet-sphere horizon cosine at radius r: enables true upper-atmosphere twilight
float skyHilHorizonMu(float r)
{
    float ratio = SKY_HIL_BOTTOM_KM / max(r, SKY_HIL_BOTTOM_KM);
    return -sqrt(max(1.0 - ratio * ratio, 0.0));
}

float skyHilPlanetSunVisibility(float r, float muSun)
{
    float hMu = skyHilHorizonMu(r);
    // Finite solar angular half-width (~0.265 deg = 0.00465 rad)
    return smoothstep(hMu - 0.00465, hMu + 0.00465, muSun);
}

// =============================================================================
// 1) Transmittance LUT (256 x 64)
// =============================================================================
float skyHilTopH()
{
    return sqrt(max(
        SKY_HIL_TOP_KM * SKY_HIL_TOP_KM -
        SKY_HIL_BOTTOM_KM * SKY_HIL_BOTTOM_KM, 0.0));
}

vec2 skyHilTransmittanceParamsToUv(float r, float mu)
{
    float H = skyHilTopH();
    float rho = sqrt(max(r * r - SKY_HIL_BOTTOM_KM * SKY_HIL_BOTTOM_KM, 0.0));
    float d = skyHilDistanceToTop(r, mu);
    float dmin = SKY_HIL_TOP_KM - r;
    float dmax = rho + H;
    float u = H > 0.0 ? rho / H : 0.0;
    float v = dmax > dmin ? (d - dmin) / (dmax - dmin) : 0.0;
    return clamp(vec2(u, v), vec2(0.5 / 256.0, 0.5 / 64.0), vec2(1.0 - 0.5 / 256.0, 1.0 - 0.5 / 64.0));
}

void skyHilTransmittanceUvToParams(vec2 uv, out float r, out float mu)
{
    float H = skyHilTopH();
    float rho = H * clamp(uv.x, 0.0, 1.0);
    r = sqrt(rho * rho + SKY_HIL_BOTTOM_KM * SKY_HIL_BOTTOM_KM);
    float dmin = SKY_HIL_TOP_KM - r;
    float dmax = rho + H;
    float d = dmin + clamp(uv.y, 0.0, 1.0) * (dmax - dmin);
    mu = d > 1.0e-6
        ? (H * H - rho * rho - d * d) / (2.0 * r * d)
        : 1.0;
    mu = clamp(mu, -1.0, 1.0);
}

vec3 skyHilTransmittanceToTop(sampler2D transmittanceLut, float r, float mu)
{
    return textureLod(transmittanceLut, skyHilTransmittanceParamsToUv(r, mu), 0.0).rgb;
}

vec3 skyHilTransmittanceToSun(sampler2D transmittanceLut, float r, float muSun)
{
    float vis = skyHilPlanetSunVisibility(r, muSun);
    if(vis <= 1.0e-5)
    {
        return vec3(0.0);
    }
    return skyHilTransmittanceToTop(transmittanceLut, r, muSun) * vis;
}

// =============================================================================
// 2) Multi-Scattering LUT (32 x 32): unit-irradiance transfer Psi(r, muSun)
// =============================================================================
vec2 skyHilMultiScatterParamsToUv(float r, float muSun)
{
    float altitude = clamp(r - SKY_HIL_BOTTOM_KM, 0.0,
        SKY_HIL_TOP_KM - SKY_HIL_BOTTOM_KM);
    float v = altitude / max(SKY_HIL_TOP_KM - SKY_HIL_BOTTOM_KM, 1.0e-6);
    vec2 uv = vec2(muSun * 0.5 + 0.5, v);
    return clamp(uv, vec2(0.5 / 32.0), vec2(1.0 - 0.5 / 32.0));
}

vec3 skyHilSampleMultiScatter(sampler2D multiScatterLut, float r, float muSun)
{
    return textureLod(multiScatterLut, skyHilMultiScatterParamsToUv(r, muSun), 0.0).rgb;
}

// =============================================================================
// 3) Aerial Perspective 3D LUT (32 x 32 x 32): quadratic depth slices
// =============================================================================
float skyHilApSliceToDistKm(float slice01)
{
    return SKY_HIL_AP_MAX_DIST_KM * slice01 * slice01;
}

float skyHilApDistKmToSlice(float distKm)
{
    return sqrt(clamp(distKm / SKY_HIL_AP_MAX_DIST_KM, 0.0, 1.0));
}

// =============================================================================
// 4) SkyView / Ray Integrator (Single + Multi-Scatter + Ground Bounce)
// =============================================================================
void skyHilEvaluateLight(
    SkyAtmoParams atmo,
    sampler2D transmittanceLut,
    sampler2D multiScatterLut,
    float cameraAltitudeKm,
    vec3 rayDirection,
    vec3 lightDirection,
    float lightIrradianceTOA,
    int steps,
    out vec3 radiance,
    out vec3 singleMieExcess)
{
    radiance = vec3(0.0);
    singleMieExcess = vec3(0.0);

    if(lightIrradianceTOA <= 1.0e-6 || steps <= 0)
    {
        return;
    }

    float r = SKY_HIL_BOTTOM_KM + max(cameraAltitudeKm, 0.001);
    vec3 origin = vec3(0.0, r, 0.0);

    float atmosphereEntry;
    float atmosphereExit;
    bool hitsAtmosphere = skyHilRaySphere(
        origin, rayDirection, SKY_HIL_TOP_KM, atmosphereEntry, atmosphereExit);
    if(!hitsAtmosphere || atmosphereExit <= 0.0)
    {
        return;
    }

    float groundEntry;
    float groundExit;
    bool hitsGround = skyHilRaySphere(
        origin, rayDirection, SKY_HIL_BOTTOM_KM, groundEntry, groundExit);

    float marchEnd = atmosphereExit;
    if(hitsGround && groundEntry > 0.0)
    {
        marchEnd = min(marchEnd, groundEntry);
    }
    if(marchEnd <= 0.0)
    {
        return;
    }

    float stepLength = marchEnd / float(steps);
    vec3 throughput = vec3(1.0);

    float cosTheta = dot(rayDirection, lightDirection);
    float rayleighPhase = skyHilRayleighPhase(cosTheta);
    float miePhase = skyHilMiePhase(cosTheta, atmo.mieG);
    float mieExcessPhase = max(miePhase - SKY_HIL_INV_4PI, 0.0);

    vec3 accum = vec3(0.0);
    vec3 accumMie = vec3(0.0);

    for(int i = 0; i < steps; ++i)
    {
        float t = (float(i) + 0.5) * stepLength;
        vec3 position = origin + rayDirection * t;
        float radius = length(position);
        float altitude = radius - SKY_HIL_BOTTOM_KM;
        float muLight = clamp(dot(position / radius, lightDirection), -1.0, 1.0);

        vec3 sigmaR;
        vec3 sigmaMs;
        vec3 sigmaExt;
        skyHilSampleMedium(atmo, altitude, sigmaR, sigmaMs, sigmaExt);

        vec3 lightTrans = skyHilTransmittanceToSun(transmittanceLut, radius, muLight);
        vec3 multiScatter = skyHilSampleMultiScatter(multiScatterLut, radius, muLight);

        vec3 singleScatter = (sigmaR * rayleighPhase + sigmaMs * miePhase) * lightTrans;
        vec3 msScatter = (sigmaR + sigmaMs) * (multiScatter * atmo.multiScatterScale);
        vec3 source = lightIrradianceTOA * (singleScatter + msScatter);

        vec3 stepTrans = exp(-stepLength * sigmaExt);
        vec3 invExt = 1.0 / max(sigmaExt, vec3(1.0e-7));

        accum += throughput * (source - source * stepTrans) * invExt;

        vec3 mieSource = lightIrradianceTOA * sigmaMs * (mieExcessPhase * lightTrans);
        accumMie += throughput * (mieSource - mieSource * stepTrans) * invExt;

        throughput *= stepTrans;
    }

    if(hitsGround && groundEntry > 0.0)
    {
        vec3 hitPosition = origin + rayDirection * groundEntry;
        vec3 hitNormal = normalize(hitPosition);
        float muLightHit = clamp(dot(hitNormal, lightDirection), 0.0, 1.0);
        vec3 groundTrans = skyHilTransmittanceToSun(
            transmittanceLut, SKY_HIL_BOTTOM_KM + 1.0e-3, muLightHit);
        accum += throughput * (atmo.groundAlbedo / SKY_HIL_PI) *
            lightIrradianceTOA * groundTrans * muLightHit;
    }

    radiance = accum;
    singleMieExcess = accumMie;
}

#endif // SKY_HILLAIRE_LUT_GLSL
