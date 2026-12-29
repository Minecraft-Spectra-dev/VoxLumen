// Bridges AMD FidelityFX SDK 2.4.0 Vulkan APIs (FSR Super Resolution & FSR Frame Generation).
// Loads the user-selected FidelityFX provider through amd_fidelityfx_loader_vk.dll.
#define NOMINMAX
#define VK_NO_PROTOTYPES
#ifndef _WINDOWS
#define _WINDOWS
#endif
#include <windows.h>
#include <commdlg.h>
#include <vulkan/vulkan.h>
#include <jni.h>
#include "ffx_api.h"
#include "ffx_api_loader.h"
#include "ffx_api_types.h"
#include "vk/ffx_api_vk.h"
#include "ffx_upscale.h"
#include "ffx_framegeneration.h"
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>

namespace {
std::mutex ffxLock;

// FidelityFX creates short-lived views over the same inputs and scratch images on every
// dispatch. The Vulkan backend can retire those views on the CPU while a previous command
// buffer still references them. Pool immutable 2D views within their owning context instead.
// This table is provided to FFX only. RenderPearl and other backends keep their own dispatch.
struct ViewPool {
    struct Entry {
        VkImage image{};
        VkFormat format{};
        uint32_t layers{};
        VkComponentMapping components{};
        VkImageView view{};
        bool free{};
    };
    static constexpr size_t capacity = 256;
    Entry entries[capacity]{};
    size_t count{};
    VkDevice device{};
    PFN_vkCreateImageView make{};
    PFN_vkDestroyImageView destroy{};
    PFN_vkDestroyImage destroyImage{};

    // Only views created synchronously in a dispatch are pooled. Device functions requested
    // by the provider from another thread are forwarded to the Vulkan loader unchanged.
    static inline thread_local ViewPool* active{};
    static inline std::atomic<PFN_vkGetDeviceProcAddr> loader{};

    struct Scope {
        ViewPool* old;
        explicit Scope(ViewPool& pool) : old(active) { active = &pool; }
        ~Scope() { active = old; }
    };

    static bool reusable(const VkImageViewCreateInfo& info) {
        const auto& r = info.subresourceRange;
        return info.viewType == VK_IMAGE_VIEW_TYPE_2D && !info.pNext && info.flags == 0
                && r.aspectMask == VK_IMAGE_ASPECT_COLOR_BIT && r.baseMipLevel == 0 && r.levelCount == 1
                && r.baseArrayLayer == 0 && (r.layerCount == 1 || r.layerCount == VK_REMAINING_ARRAY_LAYERS);
    }

    static VKAPI_ATTR VkResult VKAPI_CALL createView(VkDevice dev, const VkImageViewCreateInfo* info,
            const VkAllocationCallbacks* alloc, VkImageView* out) {
        auto* pool = active;
        if (!pool || pool->device != dev) {
            return reinterpret_cast<PFN_vkCreateImageView>(loader.load()(dev, "vkCreateImageView"))(dev, info, alloc, out);
        }
        if (alloc || !reusable(*info)) {
            return pool->make(dev, info, alloc, out);
        }
        for (size_t i = 0; i < pool->count; i++) {
            auto& e = pool->entries[i];
            if (e.free && e.image == info->image && e.format == info->format &&
                    e.layers == info->subresourceRange.layerCount &&
                    !std::memcmp(&e.components, &info->components, sizeof(e.components))) {
                e.free = false;
                *out = e.view;
                return VK_SUCCESS;
            }
        }
        auto result = pool->make(dev, info, alloc, out);
        if (result == VK_SUCCESS && pool->count < capacity) {
            pool->entries[pool->count++] = { info->image, info->format, info->subresourceRange.layerCount,
                                             info->components, *out, false };
        }
        return result;
    }

    static VKAPI_ATTR void VKAPI_CALL releaseView(VkDevice dev, VkImageView view, const VkAllocationCallbacks* alloc) {
        auto* pool = active;
        if (!pool || pool->device != dev) {
            reinterpret_cast<PFN_vkDestroyImageView>(loader.load()(dev, "vkDestroyImageView"))(dev, view, alloc);
            return;
        }
        for (size_t i = 0; i < pool->count; i++) {
            if (pool->entries[i].view == view) {
                pool->entries[i].free = true;
                return;
            }
        }
        pool->destroy(dev, view, alloc);
    }

    void clear(VkImage image = VK_NULL_HANDLE) {
        for (size_t i = count; i-- > 0;) {
            if (image && entries[i].image == image && !entries[i].free) {
                // Some providers release their last live views after retiring the image.
                // Do not recycle them if a later image gets the same VkImage handle.
                entries[i].image = VK_NULL_HANDLE;
            } else if (!image || entries[i].image == image) {
                destroy(device, entries[i].view, nullptr);
                entries[i] = entries[--count];
            }
        }
    }

    static VKAPI_ATTR void VKAPI_CALL releaseImage(VkDevice dev, VkImage image, const VkAllocationCallbacks* alloc) {
        auto* pool = active;
        if (!pool || pool->device != dev) {
            reinterpret_cast<PFN_vkDestroyImage>(loader.load()(dev, "vkDestroyImage"))(dev, image, alloc);
            return;
        }
        if (image) pool->clear(image);
        pool->destroyImage(dev, image, alloc);
    }

    static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL resolve(VkDevice dev, const char* name) {
        if (!std::strcmp(name, "vkCreateImageView")) return reinterpret_cast<PFN_vkVoidFunction>(&createView);
        if (!std::strcmp(name, "vkDestroyImageView")) return reinterpret_cast<PFN_vkVoidFunction>(&releaseView);
        if (!std::strcmp(name, "vkDestroyImage")) return reinterpret_cast<PFN_vkVoidFunction>(&releaseImage);
        return loader.load()(dev, name);
    }

    PFN_vkGetDeviceProcAddr init(VkDevice dev, PFN_vkGetDeviceProcAddr proc) {
        device = dev;
        make = reinterpret_cast<PFN_vkCreateImageView>(proc(dev, "vkCreateImageView"));
        destroy = reinterpret_cast<PFN_vkDestroyImageView>(proc(dev, "vkDestroyImageView"));
        destroyImage = reinterpret_cast<PFN_vkDestroyImage>(proc(dev, "vkDestroyImage"));
        if (!make || !destroy || !destroyImage) return proc;
        loader.store(proc);
        return &resolve;
    }
};

struct UpscaleSession {
    ViewPool views;
    HMODULE module{};
    ffxFunctions fn{};
    ffxContext context{};
    uint32_t w{}, h{}, ow{}, oh{};
    int32_t phases{18};
};

struct FrameGenSession {
    ViewPool views;
    HMODULE module{};
    ffxFunctions fn{};
    ffxContext context{};
    uint32_t ow{}, oh{}, rw{}, rh{};
    VkFormat backbufferFormat{VK_FORMAT_R8G8B8A8_UNORM};
    uint64_t frameId{0};
};

void fail(JNIEnv* env, const char* step, uint32_t code) {
    char msg[224];
    std::snprintf(msg, sizeof(msg), "AMD FidelityFX %s failed (0x%08X)", step, code);
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), msg);
}

std::wstring toWide(JNIEnv* env, jstring str) {
    if (!str) return {};
    auto chars = env->GetStringChars(str, nullptr);
    if (!chars) return {};
    std::wstring result(reinterpret_cast<const wchar_t*>(chars), env->GetStringLength(str));
    env->ReleaseStringChars(str, chars);
    return result;
}

FfxApiResource makeTex2d(jlong imageHandle, VkFormat fmt, uint32_t w, uint32_t h, uint32_t state) {
    FfxApiResource r{};
    if (!imageHandle) return r;
    r.resource = reinterpret_cast<void*>(imageHandle);
    r.description.type = FFX_API_RESOURCE_TYPE_TEXTURE2D;
    r.description.format = ffxApiGetSurfaceFormatVK(fmt);
    r.description.width = w;
    r.description.height = h;
    r.description.depth = 1;
    r.description.mipCount = 1;
    r.description.flags = FFX_API_RESOURCE_FLAGS_NONE;
    r.description.usage = (state == FFX_API_RESOURCE_STATE_UNORDERED_ACCESS)
                              ? FFX_API_RESOURCE_USAGE_UAV
                              : FFX_API_RESOURCE_USAGE_READ_ONLY;
    r.state = state;
    return r;
}

bool loadFfxModule(JNIEnv* env, jstring loaderPath, HMODULE& mod, ffxFunctions& fn) {
    std::wstring path = toWide(env, loaderPath);
    if (path.empty()) {
        fail(env, "empty loader DLL path", 0);
        return false;
    }
    mod = LoadLibraryExW(path.c_str(), nullptr,
                         LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    if (!mod) {
        fail(env, "load amd_fidelityfx_loader_vk.dll", GetLastError());
        return false;
    }
    ffxLoadFunctions(&fn, mod);
    if (!fn.CreateContext || !fn.DestroyContext || !fn.Configure || !fn.Query || !fn.Dispatch) {
        FreeLibrary(mod);
        mod = nullptr;
        fail(env, "resolve FFX API entry points", 0);
        return false;
    }
    return true;
}

// Provider IDs are opaque and belong to this loader/device. Never persist them in settings.
struct UpscaleProviders {
    static constexpr uint64_t capacity = 64;
    uint64_t count = capacity;
    uint64_t ids[capacity]{};
    const char* names[capacity]{};

    ffxReturnCode_t query(ffxFunctions& fn, VkDeviceContext device) {
        ffxQueryDescGetVersions versions{};
        versions.header.type = FFX_API_QUERY_DESC_TYPE_GET_VERSIONS;
        versions.createDescType = FFX_API_CREATE_CONTEXT_DESC_TYPE_UPSCALE;
        versions.device = &device;
        versions.outputCount = &count;
        versions.versionIds = ids;
        versions.versionNames = names;
        auto rc = fn.Query(nullptr, &versions.header);
        if (rc != FFX_API_RETURN_OK || count > capacity) count = 0;
        return rc;
    }
};

void dropUpscale(UpscaleSession* s) {
    if (s->context) {
        ViewPool::Scope scope(s->views);
        s->fn.DestroyContext(&s->context, nullptr);
        s->context = nullptr;
    }
    s->views.clear();
    if (s->module) {
        FreeLibrary(s->module);
        s->module = nullptr;
    }
}

void dropFrameGen(FrameGenSession* s) {
    if (s->context) {
        ViewPool::Scope scope(s->views);
        s->fn.DestroyContext(&s->context, nullptr);
        s->context = nullptr;
    }
    s->views.clear();
    if (s->module) {
        FreeLibrary(s->module);
        s->module = nullptr;
    }
}
} // namespace

extern "C" JNIEXPORT jobjectArray JNICALL Java_dev_voxlumen_Ffx_queryUpscalers(
    JNIEnv* env, jclass, jlong physical, jlong device, jlong gdpa, jstring loaderPath) {
    std::lock_guard<std::mutex> lock(ffxLock);
    if (!physical || !device || !gdpa || !loaderPath) {
        fail(env, "FSR provider query parameters", 0);
        return nullptr;
    }
    HMODULE module{};
    ffxFunctions fn{};
    if (!loadFfxModule(env, loaderPath, module, fn)) return nullptr;
    UpscaleProviders providers;
    auto rc = providers.query(fn, {reinterpret_cast<VkDevice>(device), reinterpret_cast<VkPhysicalDevice>(physical),
                                   reinterpret_cast<PFN_vkGetDeviceProcAddr>(gdpa)});
    jobjectArray result = nullptr;
    if (rc == FFX_API_RETURN_OK) {
        auto strings = env->FindClass("java/lang/String");
        if (strings) result = env->NewObjectArray(static_cast<jsize>(providers.count), strings, nullptr);
        for (jsize i = 0; result && i < static_cast<jsize>(providers.count); ++i) {
            if (!providers.ids[i] || !providers.names[i]) continue;
            auto name = env->NewStringUTF(providers.names[i]);
            if (!name) break;
            env->SetObjectArrayElement(result, i, name);
            env->DeleteLocalRef(name);
            if (env->ExceptionCheck()) break;
        }
    } else {
        fail(env, "query FSR providers", rc);
    }
    FreeLibrary(module);
    return result;
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_voxlumen_Ffx_openUpscale(
    JNIEnv* env, jclass, jlong physical, jlong device, jlong gdpa, jstring loaderPath,
    jstring requested, jint qualityMode, jint ow, jint oh, jintArray outInfo, jobjectArray outProvider) {
    std::lock_guard<std::mutex> lock(ffxLock);
    if (!physical || !device || !gdpa || !loaderPath || !outInfo || env->GetArrayLength(outInfo) < 3 ||
        !outProvider || env->GetArrayLength(outProvider) < 1 ||
        ow <= 0 || oh <= 0 || qualityMode < 0 || qualityMode > 4) {
        fail(env, "FSR upscale parameters", 0);
        return 0;
    }
    auto s = std::make_unique<UpscaleSession>();
    if (!loadFfxModule(env, loaderPath, s->module, s->fn)) return 0;

    ffxOverrideVersion selected{};
    if (requested) {
        UpscaleProviders providers;
        auto rc = providers.query(s->fn, {reinterpret_cast<VkDevice>(device), reinterpret_cast<VkPhysicalDevice>(physical),
                                          reinterpret_cast<PFN_vkGetDeviceProcAddr>(gdpa)});
        const char* name = env->GetStringUTFChars(requested, nullptr);
        if (!name) {
            dropUpscale(s.get());
            return 0;
        }
        for (uint64_t i = 0; i < providers.count; ++i) {
            if (providers.names[i] && !std::strcmp(providers.names[i], name)) {
                selected.header.type = FFX_API_DESC_TYPE_OVERRIDE_VERSION;
                selected.versionId = providers.ids[i];
                break;
            }
        }
        env->ReleaseStringUTFChars(requested, name);
        if (!selected.versionId) {
            dropUpscale(s.get());
            fail(env, "resolve requested FSR provider", rc == FFX_API_RETURN_OK ? FFX_API_RETURN_NO_PROVIDER : rc);
            return 0;
        }
    }

    uint32_t renderW = static_cast<uint32_t>(ow);
    uint32_t renderH = static_cast<uint32_t>(oh);
    ffxQueryDescUpscaleGetRenderResolutionFromQualityMode resQuery{};
    resQuery.header.type = FFX_API_QUERY_DESC_TYPE_UPSCALE_GETRENDERRESOLUTIONFROMQUALITYMODE;
    resQuery.displayWidth = static_cast<uint32_t>(ow);
    resQuery.displayHeight = static_cast<uint32_t>(oh);
    resQuery.qualityMode = static_cast<uint32_t>(qualityMode);
    resQuery.pOutRenderWidth = &renderW;
    resQuery.pOutRenderHeight = &renderH;
    auto qrc = s->fn.Query(nullptr, &resQuery.header);
    if (qrc != FFX_API_RETURN_OK || renderW == 0 || renderH == 0) {
        // Fallback ratios if query without context isn't supported by provider
        double ratio = 1.0;
        switch (qualityMode) {
            case 1: ratio = 2.0 / 3.0; break;
            case 2: ratio = 1.0 / 1.7; break;
            case 3: ratio = 0.5; break;
            case 4: ratio = 1.0 / 3.0; break;
            default: ratio = 1.0; break;
        }
        renderW = std::max(1u, static_cast<uint32_t>(ow * ratio + 0.5));
        renderH = std::max(1u, static_cast<uint32_t>(oh * ratio + 0.5));
    }

    int32_t phases = 8;
    ffxQueryDescUpscaleGetJitterPhaseCount phaseQuery{};
    phaseQuery.header.type = FFX_API_QUERY_DESC_TYPE_UPSCALE_GETJITTERPHASECOUNT;
    phaseQuery.renderWidth = renderW;
    phaseQuery.displayWidth = static_cast<uint32_t>(ow);
    phaseQuery.pOutPhaseCount = &phases;
    if (s->fn.Query(nullptr, &phaseQuery.header) != FFX_API_RETURN_OK || phases < 1) {
        float scale = static_cast<float>(ow) / static_cast<float>(renderW);
        phases = static_cast<int32_t>(8.0f * scale * scale + 0.5f);
        if (phases < 8) phases = 8;
    }

    ffxCreateContextDescUpscaleVersion ver{};
    ver.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_UPSCALE_VERSION;
    ver.version = FFX_UPSCALER_VERSION;
    if (requested) ver.header.pNext = &selected.header;

    ffxCreateBackendVKDesc backend{};
    backend.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_BACKEND_VK;
    backend.header.pNext = &ver.header;
    backend.deviceContext = {
        reinterpret_cast<VkDevice>(device),
        reinterpret_cast<VkPhysicalDevice>(physical),
        s->views.init(reinterpret_cast<VkDevice>(device), reinterpret_cast<PFN_vkGetDeviceProcAddr>(gdpa))
    };

    ffxCreateContextDescUpscale create{};
    create.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_UPSCALE;
    create.header.pNext = &backend.header;
    create.flags = FFX_UPSCALE_ENABLE_HIGH_DYNAMIC_RANGE |
                   FFX_UPSCALE_ENABLE_DEPTH_INVERTED |
                   FFX_UPSCALE_ENABLE_DEPTH_INFINITE |
                   FFX_UPSCALE_ENABLE_AUTO_EXPOSURE;
    create.maxRenderSize = {renderW, renderH};
    create.maxUpscaleSize = {static_cast<uint32_t>(ow), static_cast<uint32_t>(oh)};

    ffxReturnCode_t rc = s->fn.CreateContext(&s->context, &create.header, nullptr);
    if (rc != FFX_API_RETURN_OK) {
        // Older DLLs may reject the SDK ABI descriptor. Keep any requested provider pinned.
        backend.header.pNext = ver.header.pNext;
        rc = s->fn.CreateContext(&s->context, &create.header, nullptr);
    }
    if (rc != FFX_API_RETURN_OK || !s->context) {
        dropUpscale(s.get());
        fail(env, "create FSR upscale context", rc);
        return 0;
    }

    ffxQueryGetProviderVersion prov{};
    prov.header.type = FFX_API_QUERY_DESC_TYPE_GET_PROVIDER_VERSION;
    auto providerRc = s->fn.Query(&s->context, &prov.header);
    if (requested && (providerRc != FFX_API_RETURN_OK || prov.versionId != selected.versionId)) {
        dropUpscale(s.get());
        fail(env, "verify selected FSR provider", providerRc == FFX_API_RETURN_OK ? FFX_API_RETURN_NO_PROVIDER : providerRc);
        return 0;
    }
    s->w = renderW;
    s->h = renderH;
    s->ow = static_cast<uint32_t>(ow);
    s->oh = static_cast<uint32_t>(oh);
    s->phases = phases;

    jint info[3] = {
        static_cast<jint>(s->w), static_cast<jint>(s->h), static_cast<jint>(s->phases)
    };
    env->SetIntArrayRegion(outInfo, 0, 3, info);
    if (!env->ExceptionCheck() && providerRc == FFX_API_RETURN_OK && prov.versionName) {
        auto name = env->NewStringUTF(prov.versionName);
        if (name) env->SetObjectArrayElement(outProvider, 0, name);
    }
    if (env->ExceptionCheck()) {
        dropUpscale(s.get());
        return 0;
    }
    return reinterpret_cast<jlong>(s.release());
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ffx_dispatchUpscale(
    JNIEnv* env, jclass, jlong handle, jlong command,
    jlong colorImg, jlong depthImg, jlong mvImg, jlong outImg,
    jfloat jx, jfloat jy, jboolean reset, jfloat deltaMs,
    jfloat cameraNear, jfloat cameraFar, jfloat fovY, jfloat sharpness) {
    std::lock_guard<std::mutex> lock(ffxLock);
    auto s = reinterpret_cast<UpscaleSession*>(handle);
    auto cmd = reinterpret_cast<VkCommandBuffer>(command);
    if (!s || !s->context || !cmd || !colorImg || !depthImg || !mvImg || !outImg) {
        fail(env, "FSR dispatch input", 0);
        return;
    }
    ffxDispatchDescUpscale d{};
    d.header.type = FFX_API_DISPATCH_DESC_TYPE_UPSCALE;
    d.commandList = cmd;
    d.color = makeTex2d(colorImg, VK_FORMAT_R16G16B16A16_SFLOAT, s->w, s->h, FFX_API_RESOURCE_STATE_COMPUTE_READ);
    d.depth = makeTex2d(depthImg, VK_FORMAT_R32_SFLOAT, s->w, s->h, FFX_API_RESOURCE_STATE_COMPUTE_READ);
    d.motionVectors = makeTex2d(mvImg, VK_FORMAT_R16G16_SFLOAT, s->w, s->h, FFX_API_RESOURCE_STATE_COMPUTE_READ);
    d.output = makeTex2d(outImg, VK_FORMAT_R16G16B16A16_SFLOAT, s->ow, s->oh, FFX_API_RESOURCE_STATE_UNORDERED_ACCESS);
    d.jitterOffset = {jx, jy};
    d.motionVectorScale = {1.0f, 1.0f};
    d.renderSize = {s->w, s->h};
    d.upscaleSize = {s->ow, s->oh};
    d.enableSharpening = sharpness > 0.001f;
    d.sharpness = sharpness;
    d.frameTimeDelta = deltaMs > 0.0f ? deltaMs : 16.666f;
    d.preExposure = 1.0f;
    d.reset = (reset == JNI_TRUE);
    // Depth is inverted and infinite: FFX expects cameraNear = FLT_MAX / far, cameraFar = near plane
    d.cameraNear = cameraFar;
    d.cameraFar = cameraNear;
    d.cameraFovAngleVertical = fovY;
    d.viewSpaceToMetersFactor = 1.0f;
    d.flags = 0;

    ViewPool::Scope scope(s->views);
    auto rc = s->fn.Dispatch(&s->context, &d.header);
    if (rc != FFX_API_RETURN_OK) fail(env, "dispatch FSR upscale", rc);
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ffx_releaseUpscale(JNIEnv*, jclass, jlong handle) {
    if (!handle) return;
    std::lock_guard<std::mutex> lock(ffxLock);
    auto s = reinterpret_cast<UpscaleSession*>(handle);
    dropUpscale(s);
    delete s;
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_voxlumen_Ffx_openFg(
    JNIEnv* env, jclass, jlong physical, jlong device, jlong gdpa, jstring loaderPath,
    jint ow, jint oh, jint rw, jint rh, jint vkFormat) {
    std::lock_guard<std::mutex> lock(ffxLock);
    if (!physical || !device || !gdpa || !loaderPath || ow <= 0 || oh <= 0 || rw <= 0 || rh <= 0) {
        fail(env, "FSR FG parameters", 0);
        return 0;
    }
    auto s = std::make_unique<FrameGenSession>();
    if (!loadFfxModule(env, loaderPath, s->module, s->fn)) return 0;

    auto ffxFmt = ffxApiGetSurfaceFormatVK(static_cast<VkFormat>(vkFormat));
    ffxCreateContextDescFrameGenerationVersion ver{};
    ver.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATION_VERSION;
    ver.version = FFX_FRAMEGENERATION_VERSION;

    ffxCreateContextDescFrameGenerationHudless hudless{};
    hudless.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATION_HUDLESS;
    hudless.header.pNext = &ver.header;
    hudless.hudlessBackBufferFormat = ffxFmt;

    ffxCreateBackendVKDesc backend{};
    backend.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_BACKEND_VK;
    backend.header.pNext = &hudless.header;
    backend.deviceContext = {
        reinterpret_cast<VkDevice>(device),
        reinterpret_cast<VkPhysicalDevice>(physical),
        s->views.init(reinterpret_cast<VkDevice>(device), reinterpret_cast<PFN_vkGetDeviceProcAddr>(gdpa))
    };

    ffxCreateContextDescFrameGeneration create{};
    create.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATION;
    create.header.pNext = &backend.header;
    create.flags = FFX_FRAMEGENERATION_ENABLE_ASYNC_WORKLOAD_SUPPORT |
                   FFX_FRAMEGENERATION_ENABLE_DEPTH_INVERTED |
                   FFX_FRAMEGENERATION_ENABLE_DEPTH_INFINITE;
    create.displaySize = {static_cast<uint32_t>(ow), static_cast<uint32_t>(oh)};
    create.maxRenderSize = {static_cast<uint32_t>(rw), static_cast<uint32_t>(rh)};
    create.backBufferFormat = ffxFmt;

    auto rc = s->fn.CreateContext(&s->context, &create.header, nullptr);
    if (rc != FFX_API_RETURN_OK || !s->context) {
        dropFrameGen(s.get());
        fail(env, "create FSR Frame Generation context", rc);
        return 0;
    }
    s->ow = static_cast<uint32_t>(ow);
    s->oh = static_cast<uint32_t>(oh);
    s->rw = static_cast<uint32_t>(rw);
    s->rh = static_cast<uint32_t>(rh);
    s->backbufferFormat = static_cast<VkFormat>(vkFormat);
    s->frameId = 0;
    return reinterpret_cast<jlong>(s.release());
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ffx_dispatchFg(
    JNIEnv* env, jclass, jlong handle, jlong command,
    jlong backbufferImg, jlong hudlessImg, jlong depthImg, jlong mvImg, jlong outInterpImg,
    jint rw, jint rh, jfloat jx, jfloat jy, jfloat deltaMs, jboolean reset,
    jfloat cameraNear, jfloat cameraFar, jfloat fovY, jfloatArray cameraVecs) {
    std::lock_guard<std::mutex> lock(ffxLock);
    auto s = reinterpret_cast<FrameGenSession*>(handle);
    auto cmd = reinterpret_cast<VkCommandBuffer>(command);
    if (!s || !s->context || !cmd || !backbufferImg || !depthImg || !mvImg || !outInterpImg ||
        !cameraVecs || env->GetArrayLength(cameraVecs) < 12) {
        fail(env, "FSR FG dispatch input", 0);
        return;
    }
    float vecs[12]{};
    env->GetFloatArrayRegion(cameraVecs, 0, 12, vecs);
    if (env->ExceptionCheck()) return;

    ViewPool::Scope scope(s->views);
    s->frameId++;
    uint32_t renderW = static_cast<uint32_t>(rw);
    uint32_t renderH = static_cast<uint32_t>(rh);

    ffxConfigureDescFrameGeneration cfg{};
    cfg.header.type = FFX_API_CONFIGURE_DESC_TYPE_FRAMEGENERATION;
    cfg.swapChain = nullptr;
    cfg.frameGenerationEnabled = true;
    cfg.allowAsyncWorkloads = true;
    cfg.HUDLessColor = makeTex2d(hudlessImg, s->backbufferFormat, s->ow, s->oh, FFX_API_RESOURCE_STATE_COMPUTE_READ);
    cfg.flags = FFX_FRAMEGENERATION_FLAG_NO_SWAPCHAIN_CONTEXT_NOTIFY;
    cfg.onlyPresentGenerated = false;
    cfg.generationRect = {0, 0, static_cast<int32_t>(s->ow), static_cast<int32_t>(s->oh)};
    cfg.frameID = s->frameId;
    auto rc = s->fn.Configure(&s->context, &cfg.header);
    if (rc != FFX_API_RETURN_OK) {
        fail(env, "configure FSR Frame Generation", rc);
        return;
    }

    ffxDispatchDescFrameGenerationPrepareV2 prep{};
    prep.header.type = FFX_API_DISPATCH_DESC_TYPE_FRAMEGENERATION_PREPARE_V2;
    prep.frameID = s->frameId;
    prep.flags = FFX_FRAMEGENERATION_FLAG_NO_SWAPCHAIN_CONTEXT_NOTIFY;
    prep.commandList = cmd;
    prep.renderSize = {renderW, renderH};
    prep.jitterOffset = {jx, jy};
    prep.motionVectorScale = {1.0f, 1.0f};
    prep.frameTimeDelta = deltaMs > 0.0f ? deltaMs : 16.666f;
    prep.reset = (reset == JNI_TRUE);
    prep.cameraNear = cameraFar;
    prep.cameraFar = cameraNear;
    prep.cameraFovAngleVertical = fovY;
    prep.viewSpaceToMetersFactor = 1.0f;
    prep.depth = makeTex2d(depthImg, VK_FORMAT_R32_SFLOAT, renderW, renderH, FFX_API_RESOURCE_STATE_COMPUTE_READ);
    prep.motionVectors = makeTex2d(mvImg, VK_FORMAT_R16G16_SFLOAT, renderW, renderH, FFX_API_RESOURCE_STATE_COMPUTE_READ);
    std::memcpy(prep.cameraPosition, vecs + 0, 3 * sizeof(float));
    std::memcpy(prep.cameraUp, vecs + 3, 3 * sizeof(float));
    std::memcpy(prep.cameraRight, vecs + 6, 3 * sizeof(float));
    std::memcpy(prep.cameraForward, vecs + 9, 3 * sizeof(float));
    rc = s->fn.Dispatch(&s->context, &prep.header);
    if (rc != FFX_API_RETURN_OK) {
        fail(env, "prepare FSR Frame Generation", rc);
        return;
    }

    ffxDispatchDescFrameGeneration gen{};
    gen.header.type = FFX_API_DISPATCH_DESC_TYPE_FRAMEGENERATION;
    gen.commandList = cmd;
    gen.presentColor = makeTex2d(backbufferImg, s->backbufferFormat, s->ow, s->oh, FFX_API_RESOURCE_STATE_COMPUTE_READ);
    gen.outputs[0] = makeTex2d(outInterpImg, VK_FORMAT_B10G11R11_UFLOAT_PACK32, s->ow, s->oh, FFX_API_RESOURCE_STATE_UNORDERED_ACCESS);
    gen.numGeneratedFrames = 1;
    gen.reset = (reset == JNI_TRUE);
    gen.backbufferTransferFunction = FFX_API_BACKBUFFER_TRANSFER_FUNCTION_SRGB;
    gen.minMaxLuminance[0] = 0.0f;
    gen.minMaxLuminance[1] = 1000.0f;
    gen.generationRect = {0, 0, static_cast<int32_t>(s->ow), static_cast<int32_t>(s->oh)};
    gen.frameID = s->frameId;
    rc = s->fn.Dispatch(&s->context, &gen.header);
    if (rc != FFX_API_RETURN_OK) {
        fail(env, "dispatch FSR Frame Generation", rc);
    }
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ffx_releaseFg(JNIEnv*, jclass, jlong handle) {
    if (!handle) return;
    std::lock_guard<std::mutex> lock(ffxLock);
    auto s = reinterpret_cast<FrameGenSession*>(handle);
    dropFrameGen(s);
    delete s;
}

extern "C" JNIEXPORT jstring JNICALL Java_dev_voxlumen_Ffx_nativePickDllFile(
    JNIEnv* env, jclass, jstring jTitle, jstring jFilterLabel, jstring jInitialDir) {
    std::wstring title = toWide(env, jTitle);
    std::wstring filterLabel = toWide(env, jFilterLabel);
    std::wstring initialDir = toWide(env, jInitialDir);

    std::wstring filter;
    if (filterLabel.empty()) filterLabel = L"DLL Files (*.dll)";
    filter.append(filterLabel);
    filter.push_back(L'\0');
    filter.append(L"*.dll");
    filter.push_back(L'\0');
    filter.append(L"All Files (*.*)");
    filter.push_back(L'\0');
    filter.append(L"*.*");
    filter.push_back(L'\0');
    filter.push_back(L'\0');

    wchar_t fileBuf[4096] = {};
    OPENFILENAMEW ofn{};
    ofn.lStructSize = sizeof(ofn);
    ofn.hwndOwner = nullptr;
    ofn.lpstrFilter = filter.c_str();
    ofn.nFilterIndex = 1;
    ofn.lpstrFile = fileBuf;
    ofn.nMaxFile = static_cast<DWORD>(sizeof(fileBuf) / sizeof(wchar_t));
    ofn.lpstrInitialDir = initialDir.empty() ? nullptr : initialDir.c_str();
    ofn.lpstrTitle = title.empty() ? nullptr : title.c_str();
    ofn.Flags = OFN_PATHMUSTEXIST | OFN_FILEMUSTEXIST | OFN_NOCHANGEDIR | OFN_EXPLORER;

    if (!GetOpenFileNameW(&ofn)) {
        // A zero extended error means the user cancelled the dialog.
        DWORD error = CommDlgExtendedError();
        if (error != 0) {
            char msg[96];
            std::snprintf(msg, sizeof(msg), "GetOpenFileNameW failed (0x%08lX)", error);
            env->ThrowNew(env->FindClass("java/io/IOException"), msg);
        }
        return nullptr;
    }
    return env->NewString(reinterpret_cast<const jchar*>(fileBuf), static_cast<jsize>(std::wcslen(fileBuf)));
}
