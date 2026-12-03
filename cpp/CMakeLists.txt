cmake_minimum_required(VERSION 3.20)
project(rtx_backend VERSION 1.0.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 查找 JNI 与 Vulkan SDK
find_package(JNI REQUIRED)
find_package(Vulkan REQUIRED)

# 包含路径设置（保留 Streamline 头文件目录）
include_directories(
        ${JNI_INCLUDE_DIRS}
        ${Vulkan_INCLUDE_DIRS}
        ${CMAKE_CURRENT_SOURCE_DIR}/deps/streamline/include
        ${CMAKE_CURRENT_SOURCE_DIR}/deps/NRD/Include
        # 2026-10-29：BC7 编码器（bc7enc_rdo，MIT / public domain，
        # 见 external/bc7enc/LICENSE-bc7enc.txt）。只用于运行时把 PBR 图集压成
        # VK_FORMAT_BC7_UNORM_BLOCK，与 RTX Remix 的"消费 BC7"口径一致。
        ${CMAKE_CURRENT_SOURCE_DIR}/external/bc7enc
)

# NRD (NVIDIA Real-Time Denoisers) v4.18.0, built as a static library with
# embedded SPIR-V.  See cpp/deps/NRD and project_memory.md for the configure
# flags.  The library makes NO graphics API calls: it only hands back
# descriptor/SPIR-V/pool descriptions that VulkanCore.cpp turns into real
# objects.
set(NRD_LIB "${CMAKE_CURRENT_SOURCE_DIR}/deps/NRD/_Bin/Release/NRD.lib")
if(NOT EXISTS "${NRD_LIB}")
    message(FATAL_ERROR "NRD.lib not found at ${NRD_LIB}. Build cpp/deps/NRD first (NRD_STATIC_LIBRARY=ON, NRD_NRI=OFF, NRD_SUPPORTS_QUAD_INTRINSICS=OFF).")
endif()

# NRD picks the right shader permutation out of the embedded blobs through
# ShaderMake::FindPermutationInBlob, which lives in ShaderMake's ShaderBlob.cpp.
# NRD.lib does not carry it, so the host has to link ShaderMake's own blob
# library as well or every NRD object file ends up with an unresolved symbol.
set(NRD_SHADERMAKE_BLOB_LIB
    "${CMAKE_CURRENT_SOURCE_DIR}/deps/NRD/build/_deps/shadermake-build/Release/ShaderMakeBlob.lib")
if(NOT EXISTS "${NRD_SHADERMAKE_BLOB_LIB}")
    message(FATAL_ERROR "ShaderMakeBlob.lib not found at ${NRD_SHADERMAKE_BLOB_LIB}. It is produced by the NRD build.")
endif()

# 源文件
# 2026-11-01 规范化拆分：原单文件 VulkanCore.cpp（约 7.1 万行）拆为 backend/ 下
# 按领域划分的编译单元；共享声明在 backend/OrionInternal.h，全局变量定义集中在
# backend/State.cpp（保持原声明顺序以复现静态初始化次序）。模块说明见
# backend/README.md。
set(SOURCES
        backend/As.cpp
        backend/Cleanup.cpp
        backend/Clouds.cpp
        backend/Device.cpp
        # 2026-11-23：Windows 高级颜色（系统 HDR）状态查询，供 hdrOutputActive()
        # 门控使用，见 backend/DisplayHdr.cpp 头注释。
        backend/DisplayHdr.cpp
        backend/Entities.cpp
        backend/Frame.cpp
        backend/Geometry.cpp
        backend/Glass.cpp
        backend/JniSettings.cpp
        backend/Lights.cpp
        backend/Lod.cpp
        backend/Memory.cpp
        backend/NativeLod.cpp
        backend/Nrd.cpp
        backend/Particles.cpp
        backend/Perf.cpp
        backend/PipelineCache.cpp
        # 2026-11-02 P0：管线冷编耗时分解（[PERF PIPE]，只做观测）
        backend/PipelineDiag.cpp
        backend/Platform.cpp
        backend/PostFx.cpp
        backend/RtPipeline.cpp
        # 2026-11-02 P1.5：主 RT 管线的分片异步重建（deferred host operations）
        backend/RtPipelineAsync.cpp
        # 2026-11-02：屏幕空间降级链（SSR + SSPT），见 backend/ScreenSpace.cpp 头注释
        backend/ScreenSpace.cpp
        backend/Sections.cpp
        backend/Settings.cpp
        backend/Shaders.cpp
        backend/Shadow.cpp
        backend/Sharc.cpp
        backend/Sky.cpp
        backend/State.cpp
        backend/Streamline.cpp
        backend/Textures.cpp
        backend/Tracking.cpp
        backend/Vli.cpp
        backend/VolRestir.cpp
        backend/Water.cpp
        backend/WorldGeometry.cpp
        # 2026-10-29：BC7 编码器（独立 TU；backend/Textures.cpp 只 include 它的头）。
        external/bc7enc/bc7enc.cpp
)

# 生成动态链接库
add_library(rtx_backend SHARED ${SOURCES})

# ---------------------------------------------------------------------------
# 离线工具（可选）
#
# 2026-10-23：这些工具的源码在 tools/ 下，而 tools/ **不进公开仓库**
# （仓库只保留 mod 与 RT 后端源码）。因此这里全部改成"文件存在才建 target"，
# 只要 tools/ 不在，cmake 配置就能正常通过 —— 否则 configure 阶段会因为
# 找不到 ../tools/**.cpp 直接失败。
# ---------------------------------------------------------------------------

# 2026-10-18 体积云离线预览器：跑 cloud_preview.comp.spv（与游戏内 v3 共用
# cloud_v3_core.glsl），不需要启动客户端就能看到形状/明暗。
# 用法见 tools/cloudpreview/preview.py。
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/../tools/cloudpreview/preview.cpp)
    add_executable(cloudpreview ../tools/cloudpreview/preview.cpp)
    target_include_directories(cloudpreview PRIVATE ${Vulkan_INCLUDE_DIRS})
    target_link_libraries(cloudpreview PRIVATE ${Vulkan_LIBRARIES})
    if(MSVC)
        target_compile_options(cloudpreview PRIVATE /utf-8)
    endif()
else()
    message(STATUS "skip cloudpreview (tools/ 不在仓库内)")
endif()

# 2026-10-23 后处理离线验证器（⚠ 2026-11-29 起仍引用已删除的 rr_sdr_post.comp.spv / 32 B push，待移植到 rr_display_post.comp）：跑在 headless
# Vulkan compute 上，把 ACES 2.0 等色彩映射的 GPU 结果读回 CPU（tools/aces2/gputest.py）。
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/../tools/aces2/gputest.cpp)
    add_executable(aces2gputest ../tools/aces2/gputest.cpp)
    target_include_directories(aces2gputest PRIVATE ${Vulkan_INCLUDE_DIRS})
    target_link_libraries(aces2gputest PRIVATE ${Vulkan_LIBRARIES})
    if(MSVC)
        target_compile_options(aces2gputest PRIVATE /utf-8)
    endif()
else()
    message(STATUS "skip aces2gputest (tools/ 不在仓库内)")
endif()

# 2026-10-18 交互式预览器：开窗口实时飞行查看（同一份 cloud_v3_core.glsl）。
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/../tools/cloudpreview/viewer.cpp)
    add_executable(cloudviewer
        ../tools/cloudpreview/viewer.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/external/imgui/imgui.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/external/imgui/imgui_draw.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/external/imgui/imgui_tables.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/external/imgui/imgui_widgets.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/external/imgui/backends/imgui_impl_win32.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/external/imgui/backends/imgui_impl_vulkan.cpp)
    target_include_directories(cloudviewer PRIVATE ${Vulkan_INCLUDE_DIRS}
        ${CMAKE_CURRENT_SOURCE_DIR}/external/imgui
        ${CMAKE_CURRENT_SOURCE_DIR}/external/imgui/backends)
    target_link_libraries(cloudviewer PRIVATE ${Vulkan_LIBRARIES})
    if(MSVC)
        target_compile_options(cloudviewer PRIVATE /utf-8)
    endif()
else()
    message(STATUS "skip cloudviewer (tools/ 不在仓库内)")
endif()

# 仅链接 Vulkan 标准库，移除对 sl.interposer.lib 的强制链接
target_link_libraries(rtx_backend PRIVATE
        ${Vulkan_LIBRARIES}
        "${NRD_LIB}"
        "${NRD_SHADERMAKE_BLOB_LIB}"
        # 2026-10-09：psapi 只为 GetProcessMemoryInfo()（[RT MEM] 诊断行的 rssMB）。
        # 排查"玩久了占满内存"时必须能把**进程工作集**和各结构占用放在同一行里看，
        # 否则无法区分"是这些结构在涨"还是"涨在别处（Java 堆 / 驱动）"。
        psapi
)

# 编译宏定义
target_compile_definitions(rtx_backend PRIVATE
        NOMINMAX
        WIN32_LEAN_AND_MEAN
        # Must match how NRD.lib was built (NRD_STATIC_LIBRARY=ON).  NRD's
        # headers use it to keep NRD_API as a plain "extern C" instead of
        # switching to dllimport.
        NRD_STATIC_LIBRARY=1
)

# VulkanCore.cpp contains UTF-8 comments and string literals. Explicitly tell
# MSVC to consume UTF-8 rather than the active Windows ANSI code page.
#
# 2026-11-06 拆分后的构建期优化（单 TU 时代这三条都没有意义）：
#
#   /MP  —— 36 个 backend TU 属于同一个 .vcxproj，不加 /MP 时 cl.exe 一次只编
#           一个文件。拆分前是 1 个 TU，/MP 恒等于 1。
#
#   PCH  —— 35 个 TU 都把 backend/OrionInternal.h 作为**第一个** include（已逐
#           文件核对，且首个 include 之前没有任何预处理指令），而它集中了
#           vulkan.h(beta)/windows.h/psapi.h + 9 个 Streamline 头 + NRD.h +
#           13 个 STL 头，每个 TU 都要重复解析约 3.5~4 万行。
#           ⚠ 绝不能把 TrackingHooks.h 放进 PCH：它对 15 个分配/创建入口做宏
#             劫持，而 Tracking.cpp 的记账实现必须见到**真实**入口（它只 include
#             OrionInternal.h，正是这个原因）。
#           ⚠ external/bc7enc/bc7enc.cpp 不 include 本头，必须跳过 PCH，否则
#             MSVC 报 C1010（unexpected end of file while looking for PCH）。
#
#   本机 PCH 命中后，增量编译只重编被改的 .cpp；全量构建的解析阶段基本归零。
if(MSVC)
    target_compile_options(rtx_backend PRIVATE /utf-8 /MP)

    target_precompile_headers(rtx_backend PRIVATE
            ${CMAKE_CURRENT_SOURCE_DIR}/backend/OrionInternal.h)

    set_source_files_properties(${CMAKE_CURRENT_SOURCE_DIR}/external/bc7enc/bc7enc.cpp
            PROPERTIES SKIP_PRECOMPILE_HEADERS ON)
endif()

# ---------------------------------------------------------------------------
# RT 管线无头预编译工具（2026-11-22 冷编治理 批B）
#
# 动机：K1/K2 腿管线驱动冷编要 20GB 级 commit / 9.5~50+ 分钟，游戏内编译
# 会被内存挤兑、玩家退出、进程退出打断且失败只写 stderr（rt_debug.log 静默）。
# 本工具把同一份 ensureK1K2Pipelines() 搬进独立进程：整机资源可用、挂机
# 跑完、成功即落盘管线缓存（rtx_pipeline_cache_<spv哈希>.bin），游戏下一次
# 启动四条腿 cache hit（~100-200ms/条）。
#
# 用法：exe 与 rtx_backend.dll 同目录运行（spv/缓存都按 exe 所在目录解析）：
#   orion_precache.exe [--adapter N]
# 设备扩展/feature 链与 VulkanBackendMixin.java 的游戏设备注入逐位对齐，
# 对齐失败只导致游戏侧缓存 miss（安全回落游戏内编译），不会崩溃。
#
# 构建时复用 rtx_backend 同一套 ${SOURCES}（JNI 入口在 exe 里只是普通符号，
# 不会被调用）；PCH/编译选项照抄 rtx_backend。
# ---------------------------------------------------------------------------
add_executable(orion_precache
        tools/precache/main.cpp
        ${SOURCES})

target_link_libraries(orion_precache PRIVATE
        ${Vulkan_LIBRARIES}
        "${NRD_LIB}"
        "${NRD_SHADERMAKE_BLOB_LIB}"
        psapi
)

target_compile_definitions(orion_precache PRIVATE
        NOMINMAX
        WIN32_LEAN_AND_MEAN
        NRD_STATIC_LIBRARY=1
)

if(MSVC)
    target_compile_options(orion_precache PRIVATE /utf-8 /MP)

    target_precompile_headers(orion_precache PRIVATE
            ${CMAKE_CURRENT_SOURCE_DIR}/backend/OrionInternal.h)

    set_source_files_properties(${CMAKE_CURRENT_SOURCE_DIR}/tools/precache/main.cpp
            PROPERTIES SKIP_PRECOMPILE_HEADERS ON)
endif()
