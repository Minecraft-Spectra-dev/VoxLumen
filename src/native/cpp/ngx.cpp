// This software contains source code provided by NVIDIA Corporation.
// NVIDIA RTX SDK license applies to NVIDIA components.
// Bridges NVIDIA NGX Vulkan features: DLSS Super Resolution, DLSS Ray Reconstruction and DLSS Frame Generation.
#define NOMINMAX
#define VK_NO_PROTOTYPES
#include <windows.h>
#include <vulkan/vulkan.h>
#include <jni.h>
#include "nvsdk_ngx_vk.h"
#include "nvsdk_ngx_helpers.h"
#include "nvsdk_ngx_helpers_vk.h"
#include "nvsdk_ngx_helpers_dlssd_vk.h"
#include "nvsdk_ngx_helpers_dlssg_vk.h"
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>

#ifndef VOXLUMEN_VERSION
#define VOXLUMEN_VERSION "0.0.4"
#endif

namespace {
constexpr char projectId[] = "e6a4c2f0-86cd-490c-9720-d4418cb74177";
constexpr int KIND_DLSS_SR = 0;
constexpr int KIND_DLSS_RR = 1;

std::mutex ngxLock;
VkDevice owner{};
unsigned refs = 0;
std::wstring directory;
const wchar_t* paths[1]{};
NVSDK_NGX_FeatureCommonInfo common{};

// NGX 310.9.16 can transition its internal images for shader access before clearing
// them as transfer destinations, and can issue overlapping transfer fills. Scope the
// dependencies to the exact subresources used by the SDK. The app and other providers
// still use their original Vulkan dispatch. The existing NGX owner lock allows one device.
PFN_vkGetDeviceProcAddr deviceProc{};
PFN_vkCmdPipelineBarrier pipelineBarrier{};
PFN_vkCmdClearColorImage clearColor{};
PFN_vkCmdFillBuffer fillData{};

VKAPI_ATTR void VKAPI_CALL orderedClear(VkCommandBuffer cmd, VkImage image, VkImageLayout layout,
        const VkClearColorValue* color, uint32_t count, const VkImageSubresourceRange* ranges) {
    VkImageMemoryBarrier barrier{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    barrier.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    barrier.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    barrier.oldLayout = barrier.newLayout = layout;
    barrier.srcQueueFamilyIndex = barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.image = image;
    for (uint32_t i = 0; i < count; i++) {
        barrier.subresourceRange = ranges[i];
        pipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        0, 0, nullptr, 0, nullptr, 1, &barrier);
    }
    clearColor(cmd, image, layout, color, count, ranges);
}

VKAPI_ATTR void VKAPI_CALL orderedFill(VkCommandBuffer cmd, VkBuffer buffer, VkDeviceSize offset,
                                       VkDeviceSize size, uint32_t data) {
    VkBufferMemoryBarrier barrier{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    barrier.srcAccessMask = barrier.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    barrier.srcQueueFamilyIndex = barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.buffer = buffer;
    barrier.offset = offset;
    barrier.size = size;
    pipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, 0, nullptr, 1, &barrier, 0, nullptr);
    fillData(cmd, buffer, offset, size, data);
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL resolveNgx(VkDevice device, const char* name) {
    if (!std::strcmp(name, "vkCmdClearColorImage")) return reinterpret_cast<PFN_vkVoidFunction>(&orderedClear);
    if (!std::strcmp(name, "vkCmdFillBuffer")) return reinterpret_cast<PFN_vkVoidFunction>(&orderedFill);
    return deviceProc(device, name);
}

PFN_vkGetDeviceProcAddr ngxDispatch(VkDevice device, PFN_vkGetDeviceProcAddr loader) {
    deviceProc = loader;
    pipelineBarrier = reinterpret_cast<PFN_vkCmdPipelineBarrier>(loader(device, "vkCmdPipelineBarrier"));
    clearColor = reinterpret_cast<PFN_vkCmdClearColorImage>(loader(device, "vkCmdClearColorImage"));
    fillData = reinterpret_cast<PFN_vkCmdFillBuffer>(loader(device, "vkCmdFillBuffer"));
    return pipelineBarrier && clearColor && fillData ? &resolveNgx : loader;
}

struct UpscaleSession {
    int kind{};
    NVSDK_NGX_Parameter* params{};
    NVSDK_NGX_Handle* feature{};
    NVSDK_NGX_PerfQuality_Value mode{};
    unsigned w{}, h{}, ow{}, oh{};
    NVSDK_NGX_Resource_VK resources[8]{};
};

struct FrameGenSession {
    NVSDK_NGX_Parameter* params{};
    NVSDK_NGX_Handle* feature{};
    unsigned ow{}, oh{}, rw{}, rh{};
    VkFormat backbufferFormat{VK_FORMAT_R8G8B8A8_UNORM};
    unsigned maxMultiFrame{1};
    uint64_t frameId{0};
};

void fail(JNIEnv* env, const char* step, unsigned code) {
    char msg[224];
    std::snprintf(msg, sizeof(msg), "NVIDIA NGX %s failed (0x%08X)", step, code);
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), msg);
}

bool acquireNgx(JNIEnv* env, jlong instance, jlong physical, jlong device,
                jlong getInstanceProc, jlong getDeviceProc, jstring path) {
    auto d = reinterpret_cast<VkDevice>(device);
    if (!instance || !physical || !device || !getInstanceProc || !getDeviceProc || !path || (refs && owner != d)) {
        fail(env, "device", 0);
        return false;
    }
    if (!refs) {
        auto chars = env->GetStringChars(path, nullptr);
        if (!chars) return false;
        directory.assign(reinterpret_cast<const wchar_t*>(chars), env->GetStringLength(path));
        env->ReleaseStringChars(path, chars);
        paths[0] = directory.c_str();
        common = {};
        common.PathListInfo = {paths, 1};
        auto status = NVSDK_NGX_VULKAN_Init_with_ProjectID(
            projectId, NVSDK_NGX_ENGINE_TYPE_CUSTOM, "VoxLumen-" VOXLUMEN_VERSION,
            directory.c_str(), reinterpret_cast<VkInstance>(instance),
            reinterpret_cast<VkPhysicalDevice>(physical), d,
            reinterpret_cast<PFN_vkGetInstanceProcAddr>(getInstanceProc),
            ngxDispatch(d, reinterpret_cast<PFN_vkGetDeviceProcAddr>(getDeviceProc)),
            &common, NVSDK_NGX_Version_API);
        if (NVSDK_NGX_FAILED(status)) {
            fail(env, "Vulkan initialization", status);
            return false;
        }
        owner = d;
    }
    refs++;
    return true;
}

void releaseNgxRef() {
    if (refs > 0 && --refs == 0) {
        NVSDK_NGX_VULKAN_Shutdown1(owner);
        owner = nullptr;
    }
}

void dropUpscale(UpscaleSession* s) {
    if (s->feature) NVSDK_NGX_VULKAN_ReleaseFeature(s->feature);
    if (s->params) NVSDK_NGX_VULKAN_DestroyParameters(s->params);
    s->feature = nullptr;
    s->params = nullptr;
    releaseNgxRef();
}

void dropFrameGen(FrameGenSession* s) {
    if (s->feature) NVSDK_NGX_VULKAN_ReleaseFeature(s->feature);
    if (s->params) NVSDK_NGX_VULKAN_DestroyParameters(s->params);
    s->feature = nullptr;
    s->params = nullptr;
    releaseNgxRef();
}

bool supportsPreset(jint kind, jint preset) {
    if (kind == KIND_DLSS_SR) {
        return preset == NVSDK_NGX_DLSS_Hint_Render_Preset_Default ||
               preset == NVSDK_NGX_DLSS_Hint_Render_Preset_J ||
               preset == NVSDK_NGX_DLSS_Hint_Render_Preset_K ||
               preset == NVSDK_NGX_DLSS_Hint_Render_Preset_L ||
               preset == NVSDK_NGX_DLSS_Hint_Render_Preset_M;
    }
    return kind == KIND_DLSS_RR && (
        preset == NVSDK_NGX_RayReconstruction_Hint_Render_Preset_Default ||
        preset == NVSDK_NGX_RayReconstruction_Hint_Render_Preset_D ||
        preset == NVSDK_NGX_RayReconstruction_Hint_Render_Preset_E ||
        preset == NVSDK_NGX_RayReconstruction_Hint_Render_Preset_F);
}

NVSDK_NGX_Result setRenderPreset(UpscaleSession* s, unsigned preset) {
    // NGX has a separate model hint for each quality level, including native AA.
    static constexpr const char* sr[] = {
        NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_DLAA,
        NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Quality,
        NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Balanced,
        NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Performance,
        NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraPerformance,
        NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraQuality
    };
    static constexpr const char* rr[] = {
        NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_DLAA,
        NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Quality,
        NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Balanced,
        NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Performance,
        NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraPerformance,
        NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraQuality
    };
    const auto& hints = s->kind == KIND_DLSS_RR ? rr : sr;
    for (const char* key : hints) {
        NVSDK_NGX_Parameter_SetUI(s->params, key, preset);
        unsigned value = 0;
        auto result = NVSDK_NGX_Parameter_GetUI(s->params, key, &value);
        if (NVSDK_NGX_FAILED(result)) return result;
        if (value != preset) return NVSDK_NGX_Result_FAIL_InvalidParameter;
    }
    return NVSDK_NGX_Result_Success;
}

NVSDK_NGX_Result queryDlssdOptimalSettings(
    NVSDK_NGX_Parameter* params, unsigned ow, unsigned oh, NVSDK_NGX_PerfQuality_Value mode,
    unsigned* idealW, unsigned* idealH) {
    void* cb = nullptr;
    NVSDK_NGX_Parameter_GetVoidPointer(params, NVSDK_NGX_Parameter_DLSSDOptimalSettingsCallback, &cb);
    if (cb) {
        NVSDK_NGX_Parameter_SetUI(params, NVSDK_NGX_Parameter_Width, ow);
        NVSDK_NGX_Parameter_SetUI(params, NVSDK_NGX_Parameter_Height, oh);
        NVSDK_NGX_Parameter_SetI(params, NVSDK_NGX_Parameter_PerfQualityValue, mode);
        NVSDK_NGX_Parameter_SetI(params, NVSDK_NGX_Parameter_RTXValue, false);
        auto fn = reinterpret_cast<PFN_NVSDK_NGX_DLSS_GetOptimalSettingsCallback>(cb);
        auto r = fn(params);
        if (NVSDK_NGX_SUCCEED(r)) {
            NVSDK_NGX_Parameter_GetUI(params, NVSDK_NGX_Parameter_OutWidth, idealW);
            NVSDK_NGX_Parameter_GetUI(params, NVSDK_NGX_Parameter_OutHeight, idealH);
            if (*idealW > 0 && *idealH > 0) return r;
        }
    }
    unsigned maxW = 0, maxH = 0, minW = 0, minH = 0;
    float sharp = 0;
    auto r = NGX_DLSS_GET_OPTIMAL_SETTINGS(params, ow, oh, mode, idealW, idealH, &maxW, &maxH, &minW, &minH, &sharp);
    if (NVSDK_NGX_SUCCEED(r) && *idealW > 0 && *idealH > 0) return r;
    double ratio = 1.0;
    switch (mode) {
        case NVSDK_NGX_PerfQuality_Value_MaxQuality: ratio = 2.0 / 3.0; break;
        case NVSDK_NGX_PerfQuality_Value_Balanced: ratio = 0.58; break;
        case NVSDK_NGX_PerfQuality_Value_MaxPerf: ratio = 0.5; break;
        case NVSDK_NGX_PerfQuality_Value_UltraPerformance: ratio = 1.0 / 3.0; break;
        default: ratio = 1.0; break;
    }
    *idealW = (ow * ratio < 1.0) ? 1u : static_cast<unsigned>(ow * ratio + 0.5);
    *idealH = (oh * ratio < 1.0) ? 1u : static_cast<unsigned>(oh * ratio + 0.5);
    return NVSDK_NGX_Result_Success;
}

NVSDK_NGX_Resource_VK makeImageResource(jlong image, jlong view, VkFormat fmt,
                                        unsigned w, unsigned h, bool readWrite) {
    VkImageSubresourceRange range{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    return NVSDK_NGX_Create_ImageView_Resource_VK(
        reinterpret_cast<VkImageView>(view), reinterpret_cast<VkImage>(image),
        range, fmt, w, h, readWrite);
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_dev_voxlumen_Ngx_openUpscale(
    JNIEnv* env, jclass, jlong instance, jlong physical, jlong device,
    jlong getInstanceProc, jlong getDeviceProc, jstring path,
    jint kind, jint quality, jint preset, jint ow, jint oh, jintArray size) {
    std::lock_guard<std::mutex> lock(ngxLock);
    if (!supportsPreset(kind, preset) || !size || env->GetArrayLength(size) != 2 ||
        ow <= 0 || oh <= 0 || quality < 0 || quality > NVSDK_NGX_PerfQuality_Value_DLAA ||
        quality == NVSDK_NGX_PerfQuality_Value_UltraQuality) {
        fail(env, "parameters", 0);
        return 0;
    }
    if (!acquireNgx(env, instance, physical, device, getInstanceProc, getDeviceProc, path)) return 0;
    auto s = std::make_unique<UpscaleSession>();
    s->kind = kind;
    auto r = NVSDK_NGX_VULKAN_GetCapabilityParameters(&s->params);
    if (NVSDK_NGX_FAILED(r) || !s->params) {
        dropUpscale(s.get());
        fail(env, "capabilities", r);
        return 0;
    }
    int available = 0;
    if (kind == KIND_DLSS_SR) {
        r = s->params->Get(NVSDK_NGX_Parameter_SuperSampling_Available, &available);
        if (NVSDK_NGX_FAILED(r) || available == 0) {
            int why = 0;
            s->params->Get(NVSDK_NGX_Parameter_SuperSampling_FeatureInitResult, &why);
            dropUpscale(s.get());
            fail(env, "DLSS Super Resolution unavailable", why ? static_cast<unsigned>(why) : r);
            return 0;
        }
    } else {
        r = s->params->Get(NVSDK_NGX_Parameter_SuperSamplingDenoising_Available, &available);
        if (NVSDK_NGX_FAILED(r) || available == 0) {
            int why = 0;
            s->params->Get(NVSDK_NGX_Parameter_SuperSamplingDenoising_FeatureInitResult, &why);
            dropUpscale(s.get());
            fail(env, "DLSS Ray Reconstruction unavailable", why ? static_cast<unsigned>(why) : r);
            return 0;
        }
    }
    unsigned idealW = 0, idealH = 0;
    s->mode = static_cast<NVSDK_NGX_PerfQuality_Value>(quality);
    if (kind == KIND_DLSS_SR) {
        unsigned maxW = 0, maxH = 0, minW = 0, minH = 0;
        float sharp = 0;
        r = NGX_DLSS_GET_OPTIMAL_SETTINGS(s->params, static_cast<unsigned>(ow), static_cast<unsigned>(oh),
                                          s->mode, &idealW, &idealH, &maxW, &maxH, &minW, &minH, &sharp);
    } else {
        r = queryDlssdOptimalSettings(s->params, static_cast<unsigned>(ow), static_cast<unsigned>(oh),
                                      s->mode, &idealW, &idealH);
    }
    if (NVSDK_NGX_FAILED(r) || !idealW || !idealH || idealW > static_cast<unsigned>(ow) ||
        idealH > static_cast<unsigned>(oh)) {
        dropUpscale(s.get());
        fail(env, "requested DLSS mode settings", r);
        return 0;
    }
    r = setRenderPreset(s.get(), static_cast<unsigned>(preset));
    if (NVSDK_NGX_FAILED(r)) {
        dropUpscale(s.get());
        fail(env, "DLSS render preset hint", r);
        return 0;
    }
    s->w = idealW;
    s->h = idealH;
    s->ow = static_cast<unsigned>(ow);
    s->oh = static_cast<unsigned>(oh);
    const jint extent[2] = {static_cast<jint>(idealW), static_cast<jint>(idealH)};
    env->SetIntArrayRegion(size, 0, 2, extent);
    if (env->ExceptionCheck()) {
        dropUpscale(s.get());
        return 0;
    }
    return reinterpret_cast<jlong>(s.release());
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ngx_evaluate(
    JNIEnv* env, jclass, jlong handle, jlong command, jlongArray images,
    jfloat jx, jfloat jy, jboolean reset, jfloat deltaMs) {
    std::lock_guard<std::mutex> lock(ngxLock);
    auto s = reinterpret_cast<UpscaleSession*>(handle);
    auto cmd = reinterpret_cast<VkCommandBuffer>(command);
    if (!s || s->kind != KIND_DLSS_SR || !cmd || !images || env->GetArrayLength(images) != 8) {
        fail(env, "DLSS SR input", 0);
        return;
    }
    if (!s->feature) {
        NVSDK_NGX_DLSS_Create_Params p{};
        p.Feature = {s->w, s->h, s->ow, s->oh, s->mode};
        p.InFeatureCreateFlags = NVSDK_NGX_DLSS_Feature_Flags_IsHDR |
                                 NVSDK_NGX_DLSS_Feature_Flags_MVLowRes |
                                 NVSDK_NGX_DLSS_Feature_Flags_DepthInverted |
                                 NVSDK_NGX_DLSS_Feature_Flags_AutoExposure;
        auto r = NGX_VULKAN_CREATE_DLSS_EXT1(owner, cmd, 1, 1, &s->feature, s->params, &p);
        if (NVSDK_NGX_FAILED(r) || !s->feature) {
            fail(env, "create DLSS feature", r);
            return;
        }
        reset = JNI_TRUE;
        jlong ids[8]{};
        env->GetLongArrayRegion(images, 0, 8, ids);
        if (env->ExceptionCheck()) return;
        constexpr VkFormat formats[] = {
            VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R32_SFLOAT,
            VK_FORMAT_R16G16_SFLOAT, VK_FORMAT_R16G16B16A16_SFLOAT
        };
        for (int i = 0; i < 4; i++) {
            s->resources[i] = makeImageResource(ids[2 * i], ids[2 * i + 1], formats[i],
                                                i == 3 ? s->ow : s->w, i == 3 ? s->oh : s->h, i == 3);
        }
    }
    NVSDK_NGX_VK_DLSS_Eval_Params p{};
    p.Feature.pInColor = &s->resources[0];
    p.pInDepth = &s->resources[1];
    p.pInMotionVectors = &s->resources[2];
    p.Feature.pInOutput = &s->resources[3];
    p.InJitterOffsetX = jx;
    p.InJitterOffsetY = jy;
    p.InRenderSubrectDimensions.Width = s->w;
    p.InRenderSubrectDimensions.Height = s->h;
    p.InReset = reset ? 1 : 0;
    p.InMVScaleX = 1.0f;
    p.InMVScaleY = 1.0f;
    p.InPreExposure = 1.0f;
    p.InExposureScale = 1.0f;
    p.InFrameTimeDeltaInMsec = deltaMs;
    auto r = NGX_VULKAN_EVALUATE_DLSS_EXT(cmd, s->feature, s->params, &p);
    if (NVSDK_NGX_FAILED(r)) fail(env, "evaluate DLSS Super Resolution", r);
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ngx_evaluateRr(
    JNIEnv* env, jclass, jlong handle, jlong command, jlongArray images,
    jfloatArray worldToViewArr, jfloatArray viewToClipArr,
    jfloat jx, jfloat jy, jboolean reset, jfloat deltaMs) {
    std::lock_guard<std::mutex> lock(ngxLock);
    auto s = reinterpret_cast<UpscaleSession*>(handle);
    auto cmd = reinterpret_cast<VkCommandBuffer>(command);
    if (!s || s->kind != KIND_DLSS_RR || !cmd || !images || env->GetArrayLength(images) != 16 ||
        !worldToViewArr || env->GetArrayLength(worldToViewArr) != 16 ||
        !viewToClipArr || env->GetArrayLength(viewToClipArr) != 16) {
        fail(env, "DLSS RR input", 0);
        return;
    }
    if (!s->feature) {
        NVSDK_NGX_DLSSD_Create_Params p{};
        p.InDenoiseMode = NVSDK_NGX_DLSS_Denoise_Mode_DLUnified;
        p.InRoughnessMode = NVSDK_NGX_DLSS_Roughness_Mode_Packed;
        p.InUseHWDepth = NVSDK_NGX_DLSS_Depth_Type_HW;
        p.InWidth = s->w;
        p.InHeight = s->h;
        p.InTargetWidth = s->ow;
        p.InTargetHeight = s->oh;
        p.InPerfQualityValue = s->mode;
        p.InFeatureCreateFlags = NVSDK_NGX_DLSS_Feature_Flags_IsHDR |
                                 NVSDK_NGX_DLSS_Feature_Flags_MVLowRes |
                                 NVSDK_NGX_DLSS_Feature_Flags_DepthInverted |
                                 NVSDK_NGX_DLSS_Feature_Flags_AutoExposure;
        auto r = NGX_VULKAN_CREATE_DLSSD_EXT1(owner, cmd, 1, 1, &s->feature, s->params, &p);
        if (NVSDK_NGX_FAILED(r) || !s->feature) {
            fail(env, "create DLSS Ray Reconstruction feature", r);
            return;
        }
        reset = JNI_TRUE;
        jlong ids[16]{};
        env->GetLongArrayRegion(images, 0, 16, ids);
        if (env->ExceptionCheck()) return;
        constexpr VkFormat formats[8] = {
            VK_FORMAT_R16G16B16A16_SFLOAT, // 0: color
            VK_FORMAT_R32_SFLOAT,          // 1: depth
            VK_FORMAT_R16G16_SFLOAT,       // 2: motion vectors
            VK_FORMAT_R16G16B16A16_SFLOAT, // 3: output
            VK_FORMAT_R16G16B16A16_SFLOAT, // 4: diffuse albedo
            VK_FORMAT_R16G16B16A16_SFLOAT, // 5: specular albedo
            VK_FORMAT_R16G16B16A16_SFLOAT, // 6: normals + packed roughness
            VK_FORMAT_R16G16_SFLOAT        // 7: motion of reflected geometry
        };
        for (int i = 0; i < 8; i++) {
            s->resources[i] = makeImageResource(ids[2 * i], ids[2 * i + 1], formats[i],
                                                i == 3 ? s->ow : s->w, i == 3 ? s->oh : s->h, i == 3);
        }
    }
    float worldToView[16]{};
    float viewToClip[16]{};
    env->GetFloatArrayRegion(worldToViewArr, 0, 16, worldToView);
    env->GetFloatArrayRegion(viewToClipArr, 0, 16, viewToClip);
    if (env->ExceptionCheck()) return;

    NVSDK_NGX_VK_DLSSD_Eval_Params p{};
    p.pInColor = &s->resources[0];
    p.pInDepth = &s->resources[1];
    p.pInMotionVectors = &s->resources[2];
    p.pInOutput = &s->resources[3];
    p.pInDiffuseAlbedo = &s->resources[4];
    p.pInSpecularAlbedo = &s->resources[5];
    p.pInNormals = &s->resources[6];
    p.pInMotionVectorsReflections = &s->resources[7];
    p.pInWorldToViewMatrix = worldToView;
    p.pInViewToClipMatrix = viewToClip;
    p.InJitterOffsetX = jx;
    p.InJitterOffsetY = jy;
    p.InRenderSubrectDimensions.Width = s->w;
    p.InRenderSubrectDimensions.Height = s->h;
    p.InReset = reset ? 1 : 0;
    p.InMVScaleX = 1.0f;
    p.InMVScaleY = 1.0f;
    p.InPreExposure = 1.0f;
    p.InExposureScale = 1.0f;
    p.InFrameTimeDeltaInMsec = deltaMs;
    auto r = NGX_VULKAN_EVALUATE_DLSSD_EXT(cmd, s->feature, s->params, &p);
    if (NVSDK_NGX_FAILED(r)) fail(env, "evaluate DLSS Ray Reconstruction", r);
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ngx_release(JNIEnv*, jclass, jlong handle) {
    if (!handle) return;
    std::lock_guard<std::mutex> lock(ngxLock);
    auto s = reinterpret_cast<UpscaleSession*>(handle);
    dropUpscale(s);
    delete s;
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_voxlumen_Ngx_openFg(
    JNIEnv* env, jclass, jlong instance, jlong physical, jlong device,
    jlong getInstanceProc, jlong getDeviceProc, jstring path,
    jint ow, jint oh, jint rw, jint rh, jint vkFormat, jintArray outCaps) {
    std::lock_guard<std::mutex> lock(ngxLock);
    if (ow <= 0 || oh <= 0 || rw <= 0 || rh <= 0 || !outCaps || env->GetArrayLength(outCaps) < 1) {
        fail(env, "DLSS FG parameters", 0);
        return 0;
    }
    if (!acquireNgx(env, instance, physical, device, getInstanceProc, getDeviceProc, path)) return 0;
    auto s = std::make_unique<FrameGenSession>();
    auto r = NVSDK_NGX_VULKAN_GetCapabilityParameters(&s->params);
    if (NVSDK_NGX_FAILED(r) || !s->params) {
        dropFrameGen(s.get());
        fail(env, "DLSS FG capabilities", r);
        return 0;
    }
    int available = 0;
    r = s->params->Get(NVSDK_NGX_Parameter_FrameGeneration_Available, &available);
    if (NVSDK_NGX_FAILED(r) || available == 0) {
        int why = 0;
        s->params->Get(NVSDK_NGX_Parameter_FrameGeneration_FeatureInitResult, &why);
        dropFrameGen(s.get());
        fail(env, "DLSS Frame Generation unavailable", why ? static_cast<unsigned>(why) : r);
        return 0;
    }
    unsigned maxMulti = 1;
    if (NVSDK_NGX_FAILED(NVSDK_NGX_Parameter_GetUI(s->params, NVSDK_NGX_DLSSG_Parameter_MultiFrameCountMax, &maxMulti)) || maxMulti < 1) {
        maxMulti = 1;
    }
    s->ow = static_cast<unsigned>(ow);
    s->oh = static_cast<unsigned>(oh);
    s->rw = static_cast<unsigned>(rw);
    s->rh = static_cast<unsigned>(rh);
    s->backbufferFormat = static_cast<VkFormat>(vkFormat);
    s->maxMultiFrame = maxMulti;
    const jint cap = static_cast<jint>(maxMulti);
    env->SetIntArrayRegion(outCaps, 0, 1, &cap);
    if (env->ExceptionCheck()) {
        dropFrameGen(s.get());
        return 0;
    }
    return reinterpret_cast<jlong>(s.release());
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ngx_evaluateFg(
    JNIEnv* env, jclass, jlong handle, jlong command, jlongArray images,
    jfloatArray matricesArr, jfloatArray cameraArr,
    jint multiFrameCount, jint multiFrameIndex, jboolean reset) {
    std::lock_guard<std::mutex> lock(ngxLock);
    auto s = reinterpret_cast<FrameGenSession*>(handle);
    auto cmd = reinterpret_cast<VkCommandBuffer>(command);
    if (!s || !cmd || !images || env->GetArrayLength(images) != 10 ||
        !matricesArr || env->GetArrayLength(matricesArr) != 64 ||
        !cameraArr || env->GetArrayLength(cameraArr) != 20) {
        fail(env, "DLSS FG input", 0);
        return;
    }
    if (!s->feature) {
        NVSDK_NGX_DLSSG_Create_Params cp{};
        cp.Width = s->ow;
        cp.Height = s->oh;
        cp.NativeBackbufferFormat = static_cast<unsigned>(s->backbufferFormat);
        cp.RenderWidth = s->rw;
        cp.RenderHeight = s->rh;
        cp.DynamicResolutionScaling = false;
        NVSDK_NGX_Parameter_SetUI(s->params, NVSDK_NGX_DLSSG_Parameter_InternalWidth, s->rw);
        NVSDK_NGX_Parameter_SetUI(s->params, NVSDK_NGX_DLSSG_Parameter_InternalHeight, s->rh);
        NVSDK_NGX_Parameter_SetUI(s->params, NVSDK_NGX_DLSSG_Parameter_DynamicResolution, 0);
        NVSDK_NGX_Parameter_SetUI(s->params, "DLSSG.UserInterfaceRecompositionEnabled", 1);
        auto r = NGX_VK_CREATE_DLSSG(cmd, 1, 1, &s->feature, s->params, &cp);
        if (NVSDK_NGX_FAILED(r) || !s->feature) {
            fail(env, "create DLSS FG feature", r);
            return;
        }
        reset = JNI_TRUE;
    }
    jlong ids[10]{};
    float matrices[64]{};
    float camera[20]{};
    env->GetLongArrayRegion(images, 0, 10, ids);
    env->GetFloatArrayRegion(matricesArr, 0, 64, matrices);
    env->GetFloatArrayRegion(cameraArr, 0, 20, camera);
    if (env->ExceptionCheck()) return;

    auto backbuffer = makeImageResource(ids[0], ids[1], s->backbufferFormat, s->ow, s->oh, false);
    NVSDK_NGX_Resource_VK hudless{};
    bool hasHudless = ids[2] != 0 && ids[3] != 0;
    if (hasHudless) hudless = makeImageResource(ids[2], ids[3], s->backbufferFormat, s->ow, s->oh, false);
    auto depth = makeImageResource(ids[4], ids[5], VK_FORMAT_R32_SFLOAT, s->rw, s->rh, false);
    auto mvecs = makeImageResource(ids[6], ids[7], VK_FORMAT_R16G16_SFLOAT, s->rw, s->rh, false);
    auto outInterp = makeImageResource(ids[8], ids[9], s->backbufferFormat, s->ow, s->oh, true);

    NVSDK_NGX_VK_DLSSG_Eval_Params ep{};
    ep.pBackbuffer = &backbuffer;
    ep.pHudless = hasHudless ? &hudless : nullptr;
    ep.pDepth = &depth;
    ep.pMVecs = &mvecs;
    ep.pOutputInterpFrame = &outInterp;

    NVSDK_NGX_DLSSG_Opt_Eval_Params opt{};
    unsigned count = static_cast<unsigned>(multiFrameCount < 1 ? 1 : (multiFrameCount > static_cast<jint>(s->maxMultiFrame) ? static_cast<jint>(s->maxMultiFrame) : multiFrameCount));
    unsigned idx = static_cast<unsigned>(multiFrameIndex < 1 ? 1 : (multiFrameIndex > static_cast<jint>(count) ? static_cast<jint>(count) : multiFrameIndex));
    opt.multiFrameCount = count;
    opt.multiFrameIndex = idx;
    std::memcpy(opt.cameraViewToClip, matrices + 0, 16 * sizeof(float));
    std::memcpy(opt.clipToCameraView, matrices + 16, 16 * sizeof(float));
    std::memcpy(opt.clipToPrevClip, matrices + 32, 16 * sizeof(float));
    std::memcpy(opt.prevClipToClip, matrices + 48, 16 * sizeof(float));
    // Identity clipToLensClip
    opt.clipToLensClip[0][0] = 1.0f;
    opt.clipToLensClip[1][1] = 1.0f;
    opt.clipToLensClip[2][2] = 1.0f;
    opt.clipToLensClip[3][3] = 1.0f;

    opt.jitterOffset[0] = camera[0];
    opt.jitterOffset[1] = camera[1];
    opt.mvecScale[0] = camera[2];
    opt.mvecScale[1] = camera[3];
    opt.cameraPos[0] = camera[4];
    opt.cameraPos[1] = camera[5];
    opt.cameraPos[2] = camera[6];
    opt.cameraUp[0] = camera[7];
    opt.cameraUp[1] = camera[8];
    opt.cameraUp[2] = camera[9];
    opt.cameraRight[0] = camera[10];
    opt.cameraRight[1] = camera[11];
    opt.cameraRight[2] = camera[12];
    opt.cameraFwd[0] = camera[13];
    opt.cameraFwd[1] = camera[14];
    opt.cameraFwd[2] = camera[15];
    opt.cameraNear = camera[16];
    opt.cameraFar = camera[17];
    opt.cameraFOV = camera[18];
    opt.cameraAspectRatio = camera[19];

    opt.colorBuffersHDR = false;
    opt.depthInverted = true;
    opt.cameraMotionIncluded = true;
    opt.reset = (reset == JNI_TRUE);
    opt.menuDetectionEnabled = true;

    opt.backbufferSubrectSize = {s->ow, s->oh};
    opt.hudLessSubrectSize = {s->ow, s->oh};
    opt.outputInterpSubrectSize = {s->ow, s->oh};
    opt.depthSubrectSize = {s->rw, s->rh};
    opt.mvecsSubrectSize = {s->rw, s->rh};

    if (idx == 1) s->frameId++;
    NVSDK_NGX_Parameter_SetULL(s->params, NVSDK_NGX_DLSSG_Parameter_BackbufferFrameID, s->frameId);
    NVSDK_NGX_Parameter_SetUI(s->params, NVSDK_NGX_DLSSG_Parameter_MvecJittered, 0);

    auto r = NGX_VK_EVALUATE_DLSSG(cmd, s->feature, s->params, &ep, &opt);
    if (NVSDK_NGX_FAILED(r)) fail(env, "evaluate DLSS Frame Generation", r);
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ngx_releaseFg(JNIEnv*, jclass, jlong handle) {
    if (!handle) return;
    std::lock_guard<std::mutex> lock(ngxLock);
    auto s = reinterpret_cast<FrameGenSession*>(handle);
    dropFrameGen(s);
    delete s;
}
