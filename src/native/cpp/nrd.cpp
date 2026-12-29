// NVIDIA Real-Time Denoisers 4.18.0. NRD owns its dispatch descriptions and
// embedded SPIR-V. Vulkan objects and frame retirement stay on the Java side.
#include <jni.h>
#include <vulkan/vulkan_core.h>
#include <NRD.h>
#include <cmath>
#include <cstring>
#include <stdexcept>

static_assert(NRD_VERSION_MAJOR == 4 && NRD_VERSION_MINOR == 18 && NRD_VERSION_BUILD == 0);

namespace {
using namespace nrd;
constexpr Identifier ID = 1;
constexpr uint32_t USER_IMAGES = 7;

void check(bool ok, const char* message) {
    if (!ok) throw std::runtime_error(message);
}

void fail(JNIEnv* env, const char* msg) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), msg);
}

struct Writer {
    uint8_t* ptr;
    jlong left;
    Writer(JNIEnv* env, jobject bytes)
        : ptr((uint8_t*)env->GetDirectBufferAddress(bytes)), left(env->GetDirectBufferCapacity(bytes)) {
        check(ptr && left > 0, "NRD requires a direct buffer");
    }
    void write(const void* src, uint32_t bytes) {
        check(bytes <= left, "NRD descriptor buffer too small");
        if (bytes) std::memcpy(ptr, src, bytes);
        ptr += bytes;
        left -= bytes;
    }
    void put(uint32_t value) { write(&value, sizeof(value)); }
};

VkFormat format(Format f) {
    switch (f) {
        case Format::R8_UINT: return VK_FORMAT_R8_UINT;
        case Format::R8_UNORM: return VK_FORMAT_R8_UNORM;
        case Format::RG8_UNORM: return VK_FORMAT_R8G8_UNORM;
        case Format::RGBA8_UNORM: return VK_FORMAT_R8G8B8A8_UNORM;
        case Format::RGBA8_SNORM: return VK_FORMAT_R8G8B8A8_SNORM;
        case Format::R16_UINT: return VK_FORMAT_R16_UINT;
        case Format::R16_SFLOAT: return VK_FORMAT_R16_SFLOAT;
        case Format::R16_UNORM: return VK_FORMAT_R16_UNORM;
        case Format::RG16_SFLOAT: return VK_FORMAT_R16G16_SFLOAT;
        case Format::RGBA16_SFLOAT: return VK_FORMAT_R16G16B16A16_SFLOAT;
        case Format::RGBA16_UNORM: return VK_FORMAT_R16G16B16A16_UNORM;
        case Format::RGBA16_SNORM: return VK_FORMAT_R16G16B16A16_SNORM;
        case Format::R32_SFLOAT: return VK_FORMAT_R32_SFLOAT;
        case Format::R32_UINT: return VK_FORMAT_R32_UINT;
        case Format::R10_G10_B10_A2_UNORM: return VK_FORMAT_A2B10G10R10_UNORM_PACK32;
        default: throw std::runtime_error("Unsupported NRD pool format");
    }
}

uint32_t texture(const InstanceDesc& desc, const ResourceDesc& resource) {
    switch (resource.type) {
        case ResourceType::IN_MV: return 0;
        case ResourceType::IN_NORMAL_ROUGHNESS: return 1;
        case ResourceType::IN_VIEWZ: return 2;
        case ResourceType::IN_DIFF_RADIANCE_HITDIST: return 3;
        case ResourceType::IN_SPEC_RADIANCE_HITDIST: return 4;
        case ResourceType::OUT_DIFF_RADIANCE_HITDIST: return 5;
        case ResourceType::OUT_SPEC_RADIANCE_HITDIST: return 6;
        case ResourceType::PERMANENT_POOL: return USER_IMAGES + resource.indexInPool;
        case ResourceType::TRANSIENT_POOL: return USER_IMAGES + desc.permanentPoolSize + resource.indexInPool;
        default: throw std::runtime_error("Unexpected NRD texture binding");
    }
}

// Scene axes are right, up, forward. NRD's texture coordinates start at
// the top. Flip the view Y axis so its UVs match VoxLumen's bottom-up image.
void camera(const float* axes, const float* delta, float* view, float* proj) {
    for (int row=0; row<3; ++row) {
        float sign = row == 0 ? 1.f : -1.f;
        for (int col=0; col<3; ++col) {
            float a = axes[row*4+col] * sign;
            view[col*4+row] = a;
            if (delta) view[12+row] += a * delta[col];
        }
    }
    view[15] = 1.f;
    proj[0] = 1.f / axes[3];
    proj[5] = 1.f / axes[7];
    proj[11] = -1.f;
    proj[14] = .05f;
}
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_voxlumen_Nrd_create(JNIEnv* env, jclass, jboolean relax, jobject metadata) {
    Instance* instance = nullptr;
    try {
        const auto& lib = *GetLibraryDesc();
        check(lib.versionMajor == 4 && lib.versionMinor == 18 && lib.versionBuild == 0 &&
              lib.normalEncoding == NormalEncoding::R10_G10_B10_A2_UNORM &&
              lib.roughnessEncoding == RoughnessEncoding::LINEAR, "NRD SDK version or encoding mismatch");
        const DenoiserDesc denoiser{ID, relax ? Denoiser::RELAX_DIFFUSE_SPECULAR : Denoiser::REBLUR_DIFFUSE_SPECULAR};
        InstanceCreationDesc creation{};
        creation.denoisers = &denoiser;
        creation.denoisersNum = 1;
        check(CreateInstance(creation, instance) == Result::SUCCESS, "NRD CreateInstance failed");
        const auto& desc = *GetInstanceDesc(*instance);
        check(desc.resourcesSpaceIndex == 0 && desc.constantBufferAndSamplersSpaceIndex == 1 &&
              desc.samplersNum == 2 && desc.samplers[0] == Sampler::NEAREST_CLAMP &&
              desc.samplers[1] == Sampler::LINEAR_CLAMP && !std::strcmp(desc.shaderEntryPoint, "main"),
              "Incompatible NRD shader layout");
        // A material boundary separates moving surfaces, hands and rough metal.
        if (relax) {
            RelaxSettings settings{};
            settings.minMaterialForDiffuse = settings.minMaterialForSpecular = 0.f;
            // A single bright path can be the only valid sample of a small
            // emissive block. The path integrator already compresses outliers.
            settings.enableAntiFirefly = false;
            settings.specularMaxAccumulatedFrameNum = 16;
            check(SetDenoiserSettings(*instance, ID, &settings) == Result::SUCCESS, "RELAX settings rejected");
        } else {
            ReblurSettings settings{};
            settings.minMaterialForDiffuse = settings.minMaterialForSpecular = 0.f;
            check(SetDenoiserSettings(*instance, ID, &settings) == Result::SUCCESS, "REBLUR settings rejected");
        }
        Writer out(env, metadata);
        auto offsets = lib.spirvBindingOffsets;
        out.put(offsets.samplerOffset + desc.samplersBaseRegisterIndex);
        out.put(offsets.constantBufferOffset + desc.constantBufferRegisterIndex);
        out.put(offsets.textureOffset + desc.resourcesBaseRegisterIndex);
        out.put(offsets.storageTextureAndBufferOffset + desc.resourcesBaseRegisterIndex);
        out.put(desc.constantBufferMaxDataSize);
        out.put(desc.pipelinesNum);
        out.put(desc.permanentPoolSize + desc.transientPoolSize);
        for (uint32_t i=0; i<desc.permanentPoolSize + desc.transientPoolSize; ++i) {
            const auto& tex = i < desc.permanentPoolSize ? desc.permanentPool[i] : desc.transientPool[i - desc.permanentPoolSize];
            out.put(format(tex.format));
            out.put(tex.downsampleFactor);
        }
        return (jlong)instance;
    } catch (const std::exception& e) {
        if (instance) DestroyInstance(*instance);
        fail(env, e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jobject JNICALL Java_dev_voxlumen_Nrd_shader(JNIEnv* env, jclass, jlong handle, jint index) {
    const auto& desc = *GetInstanceDesc(*(Instance*)handle);
    if ((uint32_t)index >= desc.pipelinesNum) return nullptr;
    const auto& code = desc.pipelines[index].computeShaderSPIRV;
    if (!code.bytecode || !code.size) return nullptr;
    return env->NewDirectByteBuffer(const_cast<void*>(code.bytecode), code.size);
}

// Copy the dynamic plan before NRD reuses its storage. Resource indices refer
// to the stable image list from create(), including NRD's own ping-pong swaps.
extern "C" JNIEXPORT jint JNICALL Java_dev_voxlumen_Nrd_dispatches(JNIEnv* env, jclass, jlong handle, jobject scene,
        jint frame, jfloat dt, jboolean reset, jobject plan) {
    try {
        auto& instance = *(Instance*)handle;
        check(env->GetDirectBufferCapacity(scene) >= 192, "Truncated VoxLumen view");
        const auto* data = (const float*)env->GetDirectBufferAddress(scene);
        CommonSettings s{};
        camera(data, nullptr, s.worldToViewMatrix, s.viewToClipMatrix);
        camera(reset ? data : data+12, reset ? nullptr : data+24, s.worldToViewMatrixPrev, s.viewToClipMatrixPrev);
        uint32_t dims[2];
        std::memcpy(dims, data+36, sizeof(dims));
        for (int i=0; i<2; ++i) {
            check(dims[i] && dims[i] <= 65535, "Invalid NRD dimensions");
            s.resourceSize[i] = s.resourceSizePrev[i] = s.rectSize[i] = s.rectSizePrev[i] = (uint16_t)dims[i];
            s.motionVectorScale[i] = 1.f / dims[i];
            s.cameraJitter[i] = data[44+i];
            s.cameraJitterPrev[i] = data[(reset ? 44 : 46)+i];
        }
        s.frameIndex = frame;
        s.timeDeltaBetweenFrames = dt;
        s.denoisingRange = 60000.f;
        s.accumulationMode = reset ? AccumulationMode::CLEAR_AND_RESTART : AccumulationMode::CONTINUE;
        check(SetCommonSettings(instance, s) == Result::SUCCESS, "NRD SetCommonSettings failed");
        const DispatchDesc* dispatch = nullptr;
        uint32_t count = 0;
        check(GetComputeDispatches(instance, &ID, 1, dispatch, count) == Result::SUCCESS && count,
              "NRD GetComputeDispatches failed");
        Writer out(env, plan);
        const auto& desc = *GetInstanceDesc(instance);
        for (uint32_t i=0; i<count; ++i) {
            const auto& d = dispatch[i];
            out.put(d.pipelineIndex);
            out.put(d.gridWidth);
            out.put(d.gridHeight);
            out.put(d.resourcesNum);
            for (uint32_t j=0; j<d.resourcesNum; ++j) {
                auto& r = d.resources[j];
                out.put(texture(desc, r) | (r.descriptorType == DescriptorType::STORAGE_TEXTURE ? 0x80000000u : 0));
            }
            out.put(d.constantBufferDataSize);
            out.write(d.constantBufferData, d.constantBufferDataSize);
        }
        return (jint)count;
    } catch (const std::exception& e) {
        fail(env, e.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Nrd_destroy(JNIEnv*, jclass, jlong handle) {
    if (handle) DestroyInstance(*(Instance*)handle);
}
