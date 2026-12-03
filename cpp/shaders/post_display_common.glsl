// post_display_common.glsl —— 显示变换库（2026-11-29 重写）
//
// 唯一消费者：rr_display_post.comp。SDR（gamma 编码）与 HDR10（PQ / Rec.2020）
// 走**同一条**链路，只在末端"输出编码"处分叉：
//
//   1. 净化      NaN/Inf → 0，负值 → 0
//   2. 曝光      scene × 2^(exposureEV + manualEV)
//                exposureEV = AeState.exposureEV，即 AE **实际施加**的 EV
//                （已含「自动曝光强度」，AE 关闭时恒 0）。
//   3. 白平衡    线性域、tonemap 之前（Bradford CAT，6500 K / tint 0 为严格单位阵）
//   4. 通道增益  线性域、tonemap 之前的创作增益
//   5. 色调映射  7 档曲线（含 mode 0/2/3 的宽肩变体）→ 显示线性 [0,1]
//   6. 分级空间  pow(x, 1/gamma) 进入感知均匀的分级空间
//   7. 分级      显示域 S 曲线 → 饱和度 → CDL / 分离色调 / 氛围（全部在分级空间）
//   8. 色域压缩  只动越出 [0,1] 立方体的像素
//   9. 输出编码  SDR：直接输出分级空间值；
//                HDR：逆 gamma 回显示线性 → 亮度标量高光延伸 → 709→2020 → PQ
//  10. 抖动      三角分布（SDR ±0.5/255，HDR ±0.5/1023）
//
// HDR 高光延伸为什么按亮度标量而不是逐通道：
//   逐通道 extra = f(channel) 会让 R/G/B 各自获得不同的余量 ⇒ 色相随亮度漂移
//   （11-28 交接 §15 列为结构性问题）。现在只算 Y(exposed) 的余量 extra，
//   再按 (Y_tm + extra) / Y_tm 等比缩放整条 RGB —— 色相与饱和度不变，只有亮度抬高。
//
// 参数通道：
//   · push constant 16 B —— 只放"每帧都可能变且与资源无关"的开关：
//       tonemapMode / outputEncoding / sharpness / flags
//   · UBO binding 5（std140，13 × vec4 = 208 B）—— 全部数值旋钮，按阶段分组。
//     与 C++ PostDisplayUbo 逐字节对应。
//   本文件不含 #version / local_size / main()。

layout(push_constant) uniform DisplayPush
{
    int tonemapMode;       // 0 Uchimura / 1 AgX / 2 Khronos / 3 ACES / 4 U2 / 5 Reinhard / 6 ACES2
    int outputEncoding;    // 0 = gamma（SDR）  1 = PQ Rec.2020（HDR10）
    float sharpness;       // RCAS 强度，0 = 关
    int flags;             // bit0 预留
} display;

layout(binding = 0, set = 0, rgba16f)
uniform image2D rrSceneImage;

layout(binding = 1, set = 0)
buffer AeState
{
    float exposureEV;      // AE 实际施加的 EV（见 rr_ae_adapt.comp）
    float targetEV;
    float avgLogLuma;
    uint sampleCount;
    float cloudWhite;
};

layout(binding = 3, set = 0)
uniform sampler3D aces2Lut3D;

layout(binding = 5, set = 0, std140) uniform PostDisplayBlock
{
    vec4 exposureParams;    // x manualEV        y gainR        z gainG        w gainB
    vec4 wbColumn0;         // 白平衡 3×3 列主序（xyz），w 未用
    vec4 wbColumn1;
    vec4 wbColumn2;
    vec4 tonemapParams;     // x contrast        y saturation   z displayGamma w contrastCurve (0 legacy, 1 bounded)
    vec4 outputParams;      // x HDR 参考白 nit  y HDR 峰值 nit z 色域压缩    w 抖动倍率
    vec4 gradeBlackWhite;   // x blackPoint      y whitePoint   z gradeContrast w gradePivot
    vec4 gradeLift;         // x liftR           y liftG        z liftB        w 未用
    vec4 gradeGamma;        // x gammaR          y gammaG       z gammaB       w 未用
    vec4 gradeGain;         // x gainR           y gainG        z gainB        w 未用
    vec4 gradeSplitTone;    // x shadowHue       y shadowStrength z highlightHue w highlightStrength
    vec4 gradeAtmosA;       // x vibrance        y fade         z vignette     w vignetteRadius
    vec4 gradeAtmosB;       // x hueRotate       y tintGreen    zw 未用
} post;

const float POST_HDR_KNEE = 1.0;        // 高光延伸起点（曝光后线性单位，1 = SDR 白点）
const float POST_PQ_PEAK_NITS = 10000.0;
const vec3 GRADE_LUMA = vec3(0.2126, 0.7152, 0.0722);

// 前置声明（定义在文件末尾）
vec3 postHdrExtend(vec3 displayLinear, vec3 exposed);
vec3 postHdrEncode(vec3 displayLinear);

bool postIsHdr()
{
    return display.outputEncoding == 1;
}

// ---------------------------------------------------------------------------
// 色调映射曲线（输入：曝光后线性；输出：显示线性 [0,1]）
// ---------------------------------------------------------------------------

// mode 0: Uchimura 2017（a 固定 1.0；对比度由末尾统一的显示域 S 曲线负责）
vec3 uchimura(vec3 x)
{
    const float P = 1.0;
    const float a = 1.0;
    const float m = 0.22;
    const float l = 0.4;
    const float c = 1.33;
    const float b = 0.0;

    float l0 = ((P - m) * l) / a;
    float S0 = m + l0;
    float S1 = m + a * l0;
    float C2 = (a * P) / (P - S1);
    float CP = -1.44269502 * C2 / P;

    vec3 w0 = vec3(1.0 - smoothstep(0.0, m, x));
    vec3 w2 = vec3(step(S0, x));
    vec3 w1 = vec3(1.0 - w0 - w2);

    vec3 T = pow(x, vec3(c)) / pow(m, c - 1.0) + vec3(b);
    vec3 S = vec3(P - (P - S1) / exp2(CP * S0) * exp2(CP * x));
    vec3 L = vec3(m + a * (x - m));

    return T * w0 + L * w1 + S * w2;
}

// 宽肩变体（用户选定，mode 0/2/3）：膝点以下原曲线逐位不变；以上换有理硬肩
// （软化系数 1.5）。削顶点 0: 1.61→7.8、2: 1.79→9.0、3: 4.06→8.1（gamma 2.2）。
vec3 wideShoulderRGB(vec3 orig, vec3 x, float kneeScene, float kneeDisp, float kneeSlope)
{
    float dLen = 1.5 * (1.0 - kneeDisp) / max(kneeSlope, 1.0e-4);
    vec3 d = max(x - vec3(kneeScene), vec3(0.0));
    vec3 shoulder =
        vec3(kneeDisp) + (vec3(1.0) - vec3(kneeDisp)) * d / (d + vec3(dLen));
    return mix(orig, shoulder, step(vec3(kneeScene), x));
}

// mode 1: AgX（Troy Sobotka，Benjamin Wrensch 压缩实现）
vec3 agxDefaultContrastApprox(vec3 x)
{
    vec3 x2 = x * x;
    vec3 x4 = x2 * x2;
    return + 15.5     * x4 * x2
           - 40.14    * x4 * x
           + 31.96    * x4
           - 6.868    * x2 * x
           + 0.4298   * x2
           + 0.1191   * x
           - 0.00232;
}

vec3 agx(vec3 val)
{
    const mat3 agx_mat = mat3(
        0.842479062253094, 0.0423282422610123, 0.0423756549057051,
        0.0783847559183253, 0.878468636469772, 0.0788490074572186,
        0.0791421364302589, 0.0791661274615315, 0.879129973650547);
    const float min_ev = -12.47393;
    const float max_ev = 4.026069;

    val = agx_mat * max(val, vec3(0.0));
    val = clamp(log2(max(val, vec3(1.0e-10))), vec3(min_ev), vec3(max_ev));
    val = (val - min_ev) / (max_ev - min_ev);
    return agxDefaultContrastApprox(val);
}

vec3 agxEotf(vec3 val)
{
    const mat3 agx_mat_inv = mat3(
        1.19687900512017, -0.0528968517574562, -0.0529716355144438,
        -0.0980208811401368, 1.15190312990417, -0.0980434501171241,
        -0.0990297440797205, -0.0989611768448433, 1.15107367264116);
    val = agx_mat_inv * val;
    return pow(max(val, vec3(0.0)), vec3(2.2));
}

// mode 2: Khronos PBR Neutral（MIT）
vec3 khronosPbrNeutral(vec3 color)
{
    const float startCompression = 0.8 - 0.04;
    const float desaturation = 0.15;

    float x = min(color.r, min(color.g, color.b));
    float offset = x < 0.08 ? x - 6.25 * x * x : 0.04;
    color -= offset;

    float peak = max(color.r, max(color.g, color.b));
    if(peak < startCompression)
    {
        return color;
    }

    const float d = 1.0 - startCompression;
    const float newPeak = 1.0 - d * d / (peak + d - startCompression);
    color *= newPeak / peak;

    const float g = 1.0 - 1.0 / (desaturation * (peak - newPeak) + 1.0);
    return mix(color, vec3(newPeak), g);
}

// mode 3: ACES RRT+ODT 拟合（Stephen Hill）
vec3 rrtAndOdtFit(vec3 v)
{
    vec3 a = v * (v + 0.0245786) - 0.000090537;
    vec3 b = v * (0.983729 * v + 0.4329510) + 0.238081;
    return a / b;
}

vec3 acesFilmic(vec3 color)
{
    const mat3 acesInputMat = mat3(
        vec3(0.59719, 0.07600, 0.02840),
        vec3(0.35458, 0.90834, 0.13383),
        vec3(0.04823, 0.01566, 0.83777));
    const mat3 acesOutputMat = mat3(
        vec3( 1.60475, -0.10208, -0.00327),
        vec3(-0.53108,  1.10813, -0.07276),
        vec3(-0.07367, -0.00605,  1.07602));

    color *= 1.0 / 0.6;
    color = acesInputMat * color;
    color = rrtAndOdtFit(color);
    color = acesOutputMat * color;
    return clamp(color, vec3(0.0), vec3(1.0));
}

// mode 4: Uncharted 2 / Hable
vec3 uncharted2Fit(vec3 v)
{
    const float A = 0.15;
    const float B = 0.50;
    const float C = 0.10;
    const float D = 0.20;
    const float E = 0.02;
    const float F = 0.30;
    return ((v * (A * v + C * B) + D * E) / (v * (A * v + B) + D * F)) - E / F;
}

vec3 uncharted2(vec3 x)
{
    const float exposureBias = 2.0;
    vec3 current = uncharted2Fit(x * exposureBias);
    vec3 whiteScale = vec3(1.0) / uncharted2Fit(vec3(11.2));
    return current * whiteScale;
}

// mode 5: Reinhard-Jodie
vec3 reinhardJodie(vec3 v)
{
    const float luma = dot(v, GRADE_LUMA);
    const vec3 tc = v / (1.0 + v);
    return mix(v / (1.0 + luma), tc, tc);
}

// mode 6: ACES2 —— 65³ 3D Shaper LUT（启动首帧 aces2_bake_lut.comp 一次性烘焙）。
// 输入 shaper：u = log2(1 + clamp(x, 0, 1024) * 256) / log2(1 + 1024 * 256)
// 存储 sqrt(displayLinear)，采样后平方还原（8-bit sRGB 平均误差 0.065/255）。
vec3 aces2DisplayLinear(vec3 linearSrgb)
{
    const float LUT_SIZE = 65.0;
    const float SHAPER_K = 256.0;
    const float SHAPER_MAX = 1024.0;
    const float INV_LOG2_DENOM = 1.0 / 18.000005503399316;
    vec3 c = clamp(linearSrgb, vec3(0.0), vec3(SHAPER_MAX));
    vec3 u = log2(vec3(1.0) + c * SHAPER_K) * INV_LOG2_DENOM;
    vec3 uvw = (u * (LUT_SIZE - 1.0) + vec3(0.5)) * (1.0 / LUT_SIZE);
    vec3 s = max(textureLod(aces2Lut3D, uvw, 0.0).rgb, vec3(0.0));
    return s * s;
}

vec3 postTonemap(vec3 exposed)
{
    const int mode = display.tonemapMode;
    if(mode == 1)
    {
        // AgX 是「编码曲线 agx() + EOTF」两段式；这里原先漏掉了 agx()，
        // 等价于对线性场景直接 pow(x,2.2)，AgX 档会黑成一片。
        return agxEotf(agx(exposed));
    }
    if(mode == 2)
    {
        return wideShoulderRGB(khronosPbrNeutral(exposed), exposed, 0.50, 0.46, 1.0);
    }
    if(mode == 3)
    {
        return wideShoulderRGB(acesFilmic(exposed), exposed, 0.60, 0.619, 0.542);
    }
    if(mode == 4)
    {
        return uncharted2(exposed);
    }
    if(mode == 5)
    {
        return reinhardJodie(exposed);
    }
    if(mode == 6)
    {
        return aces2DisplayLinear(exposed);
    }
    return wideShoulderRGB(uchimura(exposed), exposed, 0.50, 0.50, 1.0);
}

// ---------------------------------------------------------------------------
// 分级（在分级空间 = pow(displayLinear, 1/gamma)）
// ---------------------------------------------------------------------------

vec3 gradeHueColor(float deg)
{
    return clamp(abs(mod(deg / 60.0 + vec3(0.0, 4.0, 2.0), 6.0) - 3.0) - 1.0, 0.0, 1.0);
}

// 绕灰轴 (1,1,1)/√3 旋转色相（Rodrigues）。中性灰旋转后不变。
vec3 gradeHueRotate(vec3 c, float deg)
{
    const vec3 axis = vec3(0.57735026919);
    float a = radians(deg);
    float cs = cos(a);
    float sn = sin(a);
    return c * cs + cross(axis, c) * sn + axis * dot(axis, c) * (1.0 - cs);
}

// 分离色调：加色度、不加亮度（strength 只推色相）。
vec3 gradeSplitTone(vec3 c, float hue, float strength, float mask)
{
    vec3 tint = gradeHueColor(hue);
    vec3 chroma = tint - vec3(dot(tint, GRADE_LUMA));
    return c + chroma * (strength * mask * 0.35);
}

// 出域软压缩：只处理越出 [0,1] 立方体的像素，按越界量向自身亮度去饱和。
vec3 rrGamutCompress(vec3 c, float amount)
{
    if(amount <= 1.0e-4)
    {
        return c;
    }
    const float luma = dot(max(c, vec3(0.0)), GRADE_LUMA);
    const float mx = max(c.r, max(c.g, c.b));
    const float mn = min(c.r, min(c.g, c.b));
    const float over = max(mx - 1.0, 0.0);
    const float under = max(-mn, 0.0);
    const float weight = clamp((over + under) * 2.0, 0.0, 1.0) * amount;
    return mix(c, vec3(luma), weight);
}

// Batch 1a: replace only affine contrast, not saturation/WB/tonemap/lighting.
// On [0,1]: f(0)=0, f(p)=p, f(1)=1; both pivot derivatives are k.
// Preserve already out-of-range values: fixing contrast must not hide clipping
// introduced independently by saturation or other creative grading controls.
float postBoundedContrastChannel(float c, float k, float p)
{
    if(c <= 0.0 || c >= 1.0) return c;
    if(c <= p) return p * pow(c / p, k);
    return 1.0 - (1.0 - p) * pow((1.0 - c) / (1.0 - p), k);
}

vec3 postApplyContrast(vec3 c, float k, float p)
{
    if(post.tonemapParams.w < 0.5)
        return max((c - vec3(p)) * k + vec3(p), vec3(0.0));
    if(abs(k - 1.0) <= 1.0e-4) return c;
    p = clamp(p, 1.0e-3, 1.0 - 1.0e-3);
    return vec3(postBoundedContrastChannel(c.r, k, p),
                postBoundedContrastChannel(c.g, k, p),
                postBoundedContrastChannel(c.b, k, p));
}

// 输入输出都是分级空间值。默认参数下 contrast = 1 / saturation = 1 且 cgActive = false
// ⇒ 除两次 pow 外逐位恒等。
vec3 postGrade(vec3 displayColor, ivec2 p, ivec2 size)
{
    // One selectable curve is shared by quick contrast and fine-grade contrast.
    float displayContrast = post.tonemapParams.x;
    if(abs(displayContrast - 1.0) > 1.0e-4)
    {
        displayColor = postApplyContrast(displayColor, displayContrast, 0.45);
    }

    const float luma = dot(displayColor, GRADE_LUMA);
    displayColor = mix(vec3(luma), displayColor, post.tonemapParams.y);

    const vec4 bw = post.gradeBlackWhite;
    const vec4 lift = post.gradeLift;
    const vec4 gg = post.gradeGamma;
    const vec4 gain = post.gradeGain;
    const vec4 st = post.gradeSplitTone;
    const vec4 aa = post.gradeAtmosA;
    const vec4 ab = post.gradeAtmosB;

    bool cgActive =
        bw.x != 0.0 || bw.y != 1.0 || bw.z != 1.0 ||
        lift.x != 0.0 || lift.y != 0.0 || lift.z != 0.0 ||
        gg.x != 1.0 || gg.y != 1.0 || gg.z != 1.0 ||
        gain.x != 1.0 || gain.y != 1.0 || gain.z != 1.0 ||
        st.y != 0.0 || st.w != 0.0 ||
        aa.x != 0.0 || aa.y != 0.0 || aa.z != 0.0 ||
        ab.x != 0.0 || ab.y != 0.0;

    if(cgActive)
    {
        const float cgSpan = max(bw.y - bw.x, 1.0e-3);
        displayColor = max((displayColor - vec3(bw.x)) / cgSpan, vec3(0.0));
        displayColor = postApplyContrast(displayColor, bw.z, bw.w);

        const vec3 cdGain = gain.xyz;
        const vec3 cdLift = lift.xyz;
        const vec3 cdGamma = gg.xyz;

        if(cdGain != vec3(1.0) || cdLift != vec3(0.0) || cdGamma != vec3(1.0))
        {
            displayColor =
                pow(max(displayColor * cdGain + cdLift, vec3(0.0)), 1.0 / cdGamma);
        }

        if(ab.x != 0.0)
        {
            displayColor = gradeHueRotate(displayColor, ab.x);
        }

        if(st.y != 0.0 || st.w != 0.0)
        {
            const float tl = dot(displayColor, GRADE_LUMA);
            const float shadowMask = 1.0 - smoothstep(0.0, 0.55, tl);
            const float highMask = smoothstep(0.45, 1.0, tl);

            if(st.y != 0.0)
            {
                displayColor = gradeSplitTone(displayColor, st.x, st.y, shadowMask);
            }
            if(st.w != 0.0)
            {
                displayColor = gradeSplitTone(displayColor, st.z, st.w, highMask);
            }
        }

        if(aa.x != 0.0)
        {
            const float vl = dot(displayColor, GRADE_LUMA);
            const float mx = max(displayColor.r, max(displayColor.g, displayColor.b));
            const float mn = min(displayColor.r, min(displayColor.g, displayColor.b));
            const float chroma = max(mx - mn, 0.0);
            const float amount = aa.x * (1.0 - smoothstep(0.0, 0.7, chroma));
            displayColor =
                mix(vec3(vl), displayColor, clamp(1.0 + amount, 0.0, 2.0));
        }

        if(aa.y != 0.0)
        {
            displayColor = displayColor * (1.0 - 0.30 * aa.y) + vec3(0.11 * aa.y);
        }

        if(ab.y != 0.0)
        {
            displayColor *=
                vec3(1.0 - 0.05 * ab.y, 1.0 + 0.07 * ab.y, 1.0 - 0.05 * ab.y);
        }

        if(aa.z != 0.0)
        {
            const vec2 halfSize = vec2(size) * 0.5;
            const vec2 q = (vec2(p) + vec2(0.5) - halfSize) / max(halfSize.x, 1.0);
            const float radial = length(q) / max(length(vec2(1.0, halfSize.y / max(halfSize.x, 1.0))), 1.0e-3);
            const float falloff = smoothstep(aa.w, 1.0, radial);
            displayColor *= (1.0 - aa.z * falloff);
        }
    }

    return rrGamutCompress(displayColor, post.outputParams.z);
}

// ---------------------------------------------------------------------------
// 输出编码
// ---------------------------------------------------------------------------

const mat3 REC709_TO_REC2020 = mat3(
    0.6274040, 0.0690970, 0.0163916,
    0.3292820, 0.9195400, 0.0880132,
    0.0433136, 0.0113612, 0.8955950);

const float PQ_M1 = 0.1593017578125;
const float PQ_M2 = 78.84375;
const float PQ_C1 = 0.8359375;
const float PQ_C2 = 18.8515625;
const float PQ_C3 = 18.6875;

vec3 encodePQ(vec3 linearNits)
{
    vec3 y = clamp(linearNits / POST_PQ_PEAK_NITS, vec3(0.0), vec3(1.0));
    vec3 n = pow(y, vec3(PQ_M1));
    return pow((vec3(PQ_C1) + PQ_C2 * n) / (vec3(1.0) + PQ_C3 * n), vec3(PQ_M2));
}

vec3 postTriangularDither(uvec2 pixel)
{
    const vec2 pf = vec2(pixel);
    const float r0 = fract(52.9829189 * fract(dot(pf, vec2(0.06711056, 0.00583715))));
    const float r1 = fract(52.9829189 * fract(dot(pf + vec2(17.0, 31.0), vec2(0.06711056, 0.00583715))));
    const float g0 = fract(52.9829189 * fract(dot(pf + vec2(5.0, 11.0), vec2(0.06711056, 0.00583715))));
    const float g1 = fract(52.9829189 * fract(dot(pf + vec2(23.0, 41.0), vec2(0.06711056, 0.00583715))));
    const float b0 = fract(52.9829189 * fract(dot(pf + vec2(13.0, 7.0), vec2(0.06711056, 0.00583715))));
    const float b1 = fract(52.9829189 * fract(dot(pf + vec2(37.0, 19.0), vec2(0.06711056, 0.00583715))));
    return vec3(r0 - r1, g0 - g1, b0 - b1);
}

// 完整显示变换：场景线性 → 最终输出编码值（未抖动、未 RCAS）。
//   SDR：返回分级空间值（pow(displayLinear, 1/gamma) 后再分级）。
//   HDR：分级空间值逆回显示线性 → 亮度标量高光延伸 → 709→2020 → PQ。
// exposed 回传曝光后线性，供 RCAS 关闭时的快速路径与调试使用。
// 调用方负责 imageLoad / imageStore。
vec3 postDisplayTransform(vec3 sceneRgb, ivec2 p, ivec2 size)
{
    // 1. 净化
    vec3 scene = mix(sceneRgb, vec3(0.0), isnan(sceneRgb));
    scene = mix(scene, vec3(0.0), isinf(scene));
    scene = max(scene, vec3(0.0));

    // 2. 曝光
    vec3 exposed = scene * exp2(exposureEV + post.exposureParams.x);

    // 3. 白平衡（单位阵时就是 9 次乘加）
    exposed = mat3(post.wbColumn0.xyz, post.wbColumn1.xyz, post.wbColumn2.xyz) * exposed;
    exposed = max(exposed, vec3(0.0));

    // 4. 通道增益
    exposed *= post.exposureParams.yzw;

    // 5. 色调映射
    vec3 displayLinear = max(postTonemap(exposed), vec3(0.0));

    // 6. 分级空间
    const float gamma = max(post.tonemapParams.z, 1.0e-3);
    vec3 graded = pow(displayLinear, vec3(1.0 / gamma));

    // 7-8. 分级 + 色域压缩
    graded = max(postGrade(graded, p, size), vec3(0.0));

    if(!postIsHdr())
    {
        return graded;
    }

    // 9. HDR：逆回显示线性（分级只作用于 SDR 参考域 [0,1]）→ 延伸 → 编码
    vec3 hdrLinear = pow(clamp(graded, vec3(0.0), vec3(1.0)), vec3(gamma));
    hdrLinear = postHdrExtend(hdrLinear, exposed);
    return postHdrEncode(hdrLinear);
}

// 三角分布抖动：SDR 按 8-bit 输出（±0.5/255），HDR 按 10-bit PQ 码值（±0.5/1023）。
// postTriangularDither 返回 [-1,1]，乘 0.5/步长后正好落在 ±0.5 LSB。
vec3 postOutputDither(uvec2 pixel)
{
    const float halfLsb = postIsHdr() ? (0.5 / 1023.0) : (0.5 / 255.0);
    return postTriangularDither(pixel) * (halfLsb * post.outputParams.w);
}

// HDR 高光延伸：输入 = 分级空间值（已逆回显示线性）与曝光后线性；输出显示线性，范围 [0, peakRel]。
vec3 postHdrExtend(vec3 displayLinear, vec3 exposed)
{
    const float refWhiteNits = max(post.outputParams.x, 1.0);
    const float peakRel = max(post.outputParams.y, refWhiteNits) / refWhiteNits;
    const float span = max(peakRel - POST_HDR_KNEE, 1.0e-3);

    const float yTm = dot(displayLinear, GRADE_LUMA);
    const float yEx = dot(exposed, GRADE_LUMA);
    const float over = max(yEx - POST_HDR_KNEE, 0.0);
    const float extra = span * over / (over + span);

    if(extra <= 0.0)
    {
        return min(displayLinear, vec3(peakRel));
    }

    // 等比缩放整条 RGB：色相/饱和度不变，只有亮度抬到 Y_tm + extra。
    const float yTarget = min(yTm + extra, peakRel);
    vec3 scaled = displayLinear * (yTarget / max(yTm, 1.0e-5));
    const float mx = max(scaled.r, max(scaled.g, scaled.b));
    if(mx > peakRel)
    {
        // 逐通道 min() 会把饱和高光的单通道先截断，导致色相漂移。
        // 沿 neutral(yTarget) → scaled 的射线回拉到 peakRel：保色相、保亮度。
        const float t = clamp((peakRel - yTarget) / max(mx - yTarget, 1.0e-5), 0.0, 1.0);
        scaled = vec3(yTarget) + t * (scaled - vec3(yTarget));
    }
    return max(scaled, vec3(0.0));
}

// HDR 末端：显示线性（含延伸）→ Rec.2020 → PQ。
vec3 postHdrEncode(vec3 displayLinear)
{
    vec3 rec2020 = REC709_TO_REC2020 * max(displayLinear, vec3(0.0));
    const float refWhiteNits = max(post.outputParams.x, 1.0);
    return encodePQ(min(rec2020, vec3(POST_PQ_PEAK_NITS / refWhiteNits)) * refWhiteNits);
}
