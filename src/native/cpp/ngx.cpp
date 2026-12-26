// This software contains source code provided by NVIDIA Corporation.
// NVIDIA RTX SDK license applies to NVIDIA components. This bridge uses DLSS Super Resolution only.
#define NOMINMAX
#define VK_NO_PROTOTYPES
#include <windows.h>
#include <vulkan/vulkan.h>
#include <jni.h>
#include "nvsdk_ngx_vk.h"
#include "nvsdk_ngx_helpers.h"
#include "nvsdk_ngx_helpers_vk.h"
#include <cstdint>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string>

namespace {
constexpr char projectId[]="e6a4c2f0-86cd-490c-9720-d4418cb74177";
std::mutex ngxLock;
VkDevice owner{};
unsigned refs=0;
std::wstring directory;
const wchar_t* paths[1]{};
NVSDK_NGX_FeatureCommonInfo common{};
struct Session {
    NVSDK_NGX_Parameter* params{};
    NVSDK_NGX_Handle* feature{};
    NVSDK_NGX_PerfQuality_Value mode{};
    unsigned w{},h{},ow{},oh{};
    NVSDK_NGX_Resource_VK resources[4]{};
};
void fail(JNIEnv* env,const char* step,unsigned code) {
    char msg[192];
    std::snprintf(msg,sizeof(msg),"NVIDIA NGX %s failed (0x%08X)",step,code);
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),msg);
}
void drop(Session* s) {
    if (s->feature) NVSDK_NGX_VULKAN_ReleaseFeature(s->feature);
    if (s->params) NVSDK_NGX_VULKAN_DestroyParameters(s->params);
    if (--refs==0) {
        NVSDK_NGX_VULKAN_Shutdown1(owner);
        owner=nullptr;
    }
}
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_voxlumen_Ngx_open(
    JNIEnv* env,jclass,jlong instance,jlong physical,jlong device,jlong getInstanceProc,jlong getDeviceProc,
    jstring path,jint preset,jint ow,jint oh,jintArray size) {
    std::lock_guard<std::mutex> lock(ngxLock);
    auto d=reinterpret_cast<VkDevice>(device);
    if(!instance || !physical || !device || !getInstanceProc || !getDeviceProc || !path || (refs && owner!=d) ||
       !size || env->GetArrayLength(size)!=2 || ow<=0 || oh<=0 || preset<0 || preset>5 || preset==4){
        fail(env,"device",0);return 0;
    }
    if(!refs) {
        auto chars=env->GetStringChars(path,nullptr);
        if(!chars) return 0;
        directory.assign(reinterpret_cast<const wchar_t*>(chars),env->GetStringLength(path));
        env->ReleaseStringChars(path,chars);
        paths[0]=directory.c_str();
        common.PathListInfo={paths,1};
        auto status=NVSDK_NGX_VULKAN_Init_with_ProjectID(projectId,NVSDK_NGX_ENGINE_TYPE_CUSTOM,"VoxLumen-" VOXLUMEN_VERSION,
            directory.c_str(),reinterpret_cast<VkInstance>(instance),reinterpret_cast<VkPhysicalDevice>(physical),d,
            reinterpret_cast<PFN_vkGetInstanceProcAddr>(getInstanceProc),
            reinterpret_cast<PFN_vkGetDeviceProcAddr>(getDeviceProc),&common,NVSDK_NGX_Version_API);
        if (NVSDK_NGX_FAILED(status)){fail(env,"Vulkan initialization",status);return 0;}
        owner=d;
    }
    refs++;
    auto s=std::make_unique<Session>();
    auto r=NVSDK_NGX_VULKAN_GetCapabilityParameters(&s->params);
    if (NVSDK_NGX_FAILED(r) || !s->params) {drop(s.get());fail(env,"capabilities",r);return 0;}
    int available=0;
    r=s->params->Get(NVSDK_NGX_Parameter_SuperSampling_Available,&available);
    if(NVSDK_NGX_FAILED(r) || available==0) {
        int why=0;
        s->params->Get(NVSDK_NGX_Parameter_SuperSampling_FeatureInitResult,&why);
        drop(s.get());fail(env,"DLSS Super Resolution unavailable",why ? why:r);return 0;
    }
    unsigned idealW=0,idealH=0,maxW=0,maxH=0,minW=0,minH=0;
    float sharp=0;
    s->mode=static_cast<NVSDK_NGX_PerfQuality_Value>(preset);
    r=NGX_DLSS_GET_OPTIMAL_SETTINGS(s->params,ow,oh,s->mode,&idealW,&idealH,&maxW,&maxH,&minW,&minH,&sharp);
    if(NVSDK_NGX_FAILED(r) || !idealW || !idealH || idealW>unsigned(ow) || idealH>unsigned(oh)) {
        drop(s.get());fail(env,"requested DLSS mode settings",r);return 0;
    }
    s->w=idealW; s->h=idealH; s->ow=ow; s->oh=oh;
    const jint extent[2]={jint(idealW),jint(idealH)};
    env->SetIntArrayRegion(size,0,2,extent);
    if(env->ExceptionCheck()) {drop(s.get());return 0;}
    return reinterpret_cast<jlong>(s.release());
}
extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ngx_evaluate(
    JNIEnv* env,jclass,jlong handle,jlong command,jlongArray images,jfloat jx,jfloat jy,jboolean reset,jfloat deltaMs) {
    std::lock_guard<std::mutex> lock(ngxLock);
    auto s=reinterpret_cast<Session*>(handle);
    auto cmd=reinterpret_cast<VkCommandBuffer>(command);
    if(!s || !cmd || !images || env->GetArrayLength(images)!=8) {fail(env,"input",0);return;}
    if (!s->feature) {
        NVSDK_NGX_DLSS_Create_Params p{};
        p.Feature={s->w,s->h,s->ow,s->oh,s->mode};
        p.InFeatureCreateFlags=NVSDK_NGX_DLSS_Feature_Flags_IsHDR|NVSDK_NGX_DLSS_Feature_Flags_MVLowRes|
             NVSDK_NGX_DLSS_Feature_Flags_DepthInverted|NVSDK_NGX_DLSS_Feature_Flags_AutoExposure;
        auto r=NGX_VULKAN_CREATE_DLSS_EXT1(owner,cmd,1,1,&s->feature,s->params,&p);
        if(NVSDK_NGX_FAILED(r) || !s->feature) {fail(env,"create DLSS feature",r);return;}
        reset=JNI_TRUE;
        jlong ids[8]{};
        env->GetLongArrayRegion(images,0,8,ids);
        if(env->ExceptionCheck())return;
        VkImageSubresourceRange range{VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1};
        constexpr VkFormat formats[]={VK_FORMAT_R16G16B16A16_SFLOAT,VK_FORMAT_R32_SFLOAT,
                                      VK_FORMAT_R16G16_SFLOAT,VK_FORMAT_R16G16B16A16_SFLOAT};
        for (int i=0;i<4;i++)
            s->resources[i]=NVSDK_NGX_Create_ImageView_Resource_VK(
                reinterpret_cast<VkImageView>(ids[2*i+1]),reinterpret_cast<VkImage>(ids[2*i]),range,formats[i],
                i==3?s->ow:s->w,i==3?s->oh:s->h,i==3);
    }
    NVSDK_NGX_VK_DLSS_Eval_Params p{};
    p.Feature.pInColor=&s->resources[0];
    p.pInDepth=&s->resources[1];
    p.pInMotionVectors=&s->resources[2];
    p.Feature.pInOutput=&s->resources[3];
    p.InJitterOffsetX=jx; p.InJitterOffsetY=jy;
    p.InRenderSubrectDimensions.Width=s->w; p.InRenderSubrectDimensions.Height=s->h;
    p.InReset=reset?1:0;
    p.InMVScaleX=1; p.InMVScaleY=1;
    p.InPreExposure=1; p.InExposureScale=1;
    p.InFrameTimeDeltaInMsec=deltaMs;
    auto r=NGX_VULKAN_EVALUATE_DLSS_EXT(cmd,s->feature,s->params,&p);
    if(NVSDK_NGX_FAILED(r)) fail(env,"evaluate DLSS Super Resolution",r);
}
extern "C" JNIEXPORT void JNICALL Java_dev_voxlumen_Ngx_release(JNIEnv*,jclass,jlong handle) {
    if(!handle) return;
    std::lock_guard<std::mutex> lock(ngxLock);
    auto s=reinterpret_cast<Session*>(handle);
    drop(s);
    delete s;
}
