package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;
import java.nio.*;
import java.util.*;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.EXTDebugUtils.*;
import static dev.voxlumen.Gpu.check;

/** Explicit opt-in, off-screen Vulkan test. Never run by Gradle build or ordinary offline checks. */
public final class GpuSmoke {
    private static int errors;
    private static boolean quality,denoise,ice,lightning;
    private static boolean grass,lamp,lighting,weather,atmosphere,water,caustics,storm,exposure;
    private static Reconstruction mode;
    private static boolean allPresets;
    private static final List<Runnable> retired=new ArrayList<>();
    private static final int W=3840,H=2160;
    private static final boolean VALIDATE=Boolean.getBoolean("voxlumen.validate");
    private static void require(boolean ok,String problem) {
        if(!ok) throw new AssertionError(problem);
    }
    private static void vec(ByteBuffer b,float x,float y,float z,float w) {
        b.putFloat(x).putFloat(y).putFloat(z).putFloat(w);
    }
    private static void header(Frame frame,int w,int h,RenderSize size,int index) {
        var b=frame.sceneUpload.mapped.clear();
        for(int i=0;i<Frame.HEADER;i+=4) b.putInt(i,0);
        for(int n=0;n<2;n++) {
            vec(b,1,0,0,1.2f);
            vec(b,0,1,0,.675f);
            vec(b,0,0,-1,n==0?120:(mode!=Reconstruction.NATIVE?1:0));
        }
        vec(b,quality?QualityScene.dx(index):index==0?0:.02f,0,0,index>0?1:0);
        vec(b,.36f,.48f,.8f,1);
        vec(b,.43f,.67f,.97f,1);
        b.putInt(size.width()).putInt(size.height()).putInt(w).putInt(h);
        b.putInt(index).putInt(2).putInt(Integer.getInteger("voxlumen.filter",2)|(Integer.getInteger("voxlumen.paths",1)<<8)).putInt(0);
        vec(b,mode.jitter(index,2),mode.jitter(index,3),
              mode.jitter(Math.max(0,index-1),2),mode.jitter(Math.max(0,index-1),3));
        b.position(Frame.HEADER);
    }
    private static void fillMesh(ByteBuffer dst) {
        // One packed Indigo-style instance, including the extension's separate vertex tint.
        var in=ByteBuffer.allocate(32+128).order(ByteOrder.nativeOrder());
        in.putInt(0,0x070707).putInt(4,-1).putInt(20,0);
        for (int i=0;i<4;i++) {
            float u=(i==1||i==2)?1:0, v=i>=2?1:0;
            in.position(32+i*32);
            in.putFloat((u-.5f)*2.5f).putFloat((v-.5f)*2.5f).putFloat(-3)
              .putFloat(u).putFloat(v).putInt(0xff1230f0);
        }
        in.clear();
        Geometry.decode(in,1,32,128,0,List.of(),new BlockSpriteIndex()).write(dst.clear());
        require(dst.position()==Geometry.QUAD,"Mesh capture");
    }
    private static void render(VkDevice d,int family,VkQueue q,VkCommandBuffer cmd,int w,int h,boolean sr,int frames) {
        var gpu=new Gpu(d,family,null,retired::add);
        var stats=new FrameStats();
        try (var accel=new Accel(gpu); var kernels=new Kernels(gpu);
             var frame=new Frame(gpu,accel,kernels.descriptors,1024);
             var image=kernels.new Images(w,h,mode);
             var liquid=weather||ice||storm||caustics?new WaterPass(gpu):null;
             var radiance=storm||caustics?gpu.upload(image.guides.bytes,Gpu.COPY):null;
             var probe=water?new WaterProbe(gpu,w,h):null;
             var atlas=new StorageImage(gpu,grass?32:1,grass?16:1,VK_FORMAT_R8G8B8A8_UNORM,VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
             var output=new StorageImage(gpu,w,h,VK_FORMAT_R8G8B8A8_UNORM,VK_IMAGE_USAGE_TRANSFER_SRC_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT|VK_IMAGE_USAGE_SAMPLED_BIT);
             var readback=gpu.upload(fullImage()?w*h*4:exposure?16:12,VK_BUFFER_USAGE_TRANSFER_DST_BIT)) {
            if (sr) require(image.dlss!=null,"NGX initialization failed for "+mode);
            RenderSize size=image.input;
            long[] textures=new long[Dynamic.TEXTURES];
            Arrays.fill(textures,atlas.view);
            for(int f=0;f<frames;f++) try (var s=MemoryStack.stackPush()) {
                if(f>0) check(vkResetCommandBuffer(cmd,0),"reset");
                check(vkBeginCommandBuffer(cmd,VkCommandBufferBeginInfo.calloc(s).sType$Default()
                        .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),"begin");
                atlas.transition(cmd,VK_IMAGE_LAYOUT_GENERAL);
                output.transition(cmd,VK_IMAGE_LAYOUT_GENERAL);
                if(f==0 && grass) TerrainProbe.atlas(gpu,cmd,atlas);
                else if(f==0) {
                    var clear=VkClearColorValue.calloc(s).float32(s.floats(1,1,1,1));
                    var ranges=VkImageSubresourceRange.calloc(1,s).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                    vkCmdClearColorImage(cmd,atlas.image,VK_IMAGE_LAYOUT_GENERAL,clear,ranges);
                }
                Gpu.sync(cmd);
                frame.start(cmd,stats);
                header(frame,w,h,size,f);
                accel.begin();
                int quads,opaque=0;
                float x=quality?-QualityScene.camera(f):-f*.02f,y=0,z=0;
                int self=0,hands=0;
                if(water) {
                    quads=probe.prepare(frame,size,f);opaque=f>=WaterProbe.ICE_FIRST?1:quads-1;
                    x=(float)-probe.eye.x;y=(float)-probe.eye.y;z=(float)-probe.eye.z;
                } else if(caustics) {
                    var eye=CausticProbe.mesh(frame,f,liquid,size);
                    quads=frame.dynamicUpload.mapped.position()/Geometry.QUAD;
                    x=(float)-eye.x;y=(float)-eye.y;z=(float)-eye.z;
                } else if(ice) {
                    quads=IceProbe.mesh(frame,f,liquid,size);
                    x=0;
                } else if(denoise) {
                    quads=DenoiseProbe.mesh(frame,f);
                    x=0;
                } else if(atmosphere) {
                    quads=AtmosphereProbe.mesh(frame,f);
                    x=0;
                } else if(exposure) {
                    quads=ExposureProbe.mesh(frame,f);
                    hands=frame.dynamicUpload.mapped.position()/Geometry.QUAD-quads;
                    x=0;
                } else if(lightning) {
                    quads=LightningProbe.mesh(frame,f);
                    x=0;
                } else if(storm) {
                    quads=StormProbe.mesh(frame,f,liquid,size);
                    x=0;
                } else if(weather) {
                    quads=WeatherProbe.mesh(frame,f,liquid,size);
                    x=0;
                } else if(lighting) {
                    quads=LightingProbe.mesh(frame,f);
                    self=LightingProbe.selfQuads();
                    hands=frame.dynamicUpload.mapped.position()/Geometry.QUAD-quads-self;
                    x=0;
                } else if(grass) {
                    var terrain=TerrainProbe.grass(5,0x39);
                    quads=terrain.quads();opaque=terrain.opaque();
                    terrain.write(frame.dynamicUpload.mapped.clear());
                    x=-1;y=-.5f;z=-3;
                    frame.sceneUpload.mapped.putInt(164,1);
                } else if(lamp) {
                    quads=TerrainProbe.lampMesh(frame,f);
                    opaque=quads;
                    x=-.5f;y=-.5f;z=-3.5f;
                } else if(quality) quads=QualityScene.mesh(frame.dynamicUpload.mapped);
                else { quads=1; fillMesh(frame.dynamicUpload.mapped); }
                accel.ensureIndices(cmd,Math.max(quads,Math.max(self,hands)));
                Gpu.copy(cmd,frame.dynamicUpload,0,frame.dynamic,0,frame.dynamicUpload.mapped.position());
                Accel.uploadsReady(cmd);
                var build=accel.new Build(s,false,quads,opaque,false);
                var blas=frame.actors.fit(build);
                build.record(cmd,blas,frame.dynamic.address);
                int mask=(water && f>=WaterProbe.BODY_FIRST ? 1|WaterPass.ACTOR_MASK : 1)|WaterPass.STATIC_MASK;
                frame.add(blas,frame.dynamic.address,opaque,mask,x,y,z);
                if(self>0) {
                    long selfAddress=frame.dynamic.address+(long)quads*Geometry.QUAD;
                    var body=accel.rebuild(cmd,frame.self,false,self,selfAddress);
                    frame.add(body,selfAddress,0,16|WaterPass.ACTOR_MASK,0,0,0);
                }
                if(hands>0) {
                    var camera=new View(net.minecraft.world.phys.Vec3.ZERO,new org.joml.Vector3f(1,0,0),
                            new org.joml.Vector3f(0,1,0),new org.joml.Vector3f(0,0,-1),1.2f,.675f,0,0,size,CameraMedium.AIR,0);
                    camera.writeHandRange(frame.sceneUpload.mapped,frame.dynamicUpload.mapped,quads+self);
                    if(lighting && f==39) frame.sceneUpload.mapped.putInt(Frame.VIEW_BYTES-16,size.width()<<16)
                            .putInt(Frame.VIEW_BYTES-12,size.height()<<16);
                    long handAddress=frame.dynamic.address+(long)(quads+self)*Geometry.QUAD;
                    var hand=accel.rebuild(cmd,frame.hands,false,hands,handAddress);
                    frame.add(hand,handAddress,0,2,0,0,0);
                }
                frame.uploadScene(cmd);
                Accel.uploadsReady(cmd);
                Accel.bottomReady(cmd);
                var tlas=accel.rebuild(cmd,frame.tlas,true,frame.count(),frame.instances.address);
                Accel.topReady(cmd);
                boolean reset=f==0 || (denoise || ice || storm || lightning || exposure || caustics) && frame.sceneUpload.mapped.getFloat(108)==0;
                kernels.record(cmd,frame,tlas,textures,image,size,(f&1)!=0,output.image,
                        frame.sceneUpload.mapped.getFloat(176),frame.sceneUpload.mapped.getFloat(180),reset,
                        exposure?ExposureProbe.time(f):System.nanoTime());
                frame.end(cmd);
                if(exposure && ExposureProbe.enabled(f)) Gpu.copy(cmd,image.output,4L*w*h,readback,12,Float.BYTES);
                if(water)probe.copy(cmd);
                if(radiance!=null)Gpu.copy(cmd,image.guides,0,radiance,0,radiance.bytes);
                boolean fullImage=fullImage();
                var copy=VkBufferImageCopy.calloc(fullImage?1:3,s);
                if(fullImage) {
                    copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                    copy.imageExtent().set(w,h,1);
                } else for(int i=0;i<3;i++) {
                    var r=copy.get(i).bufferOffset(i*4L);
                    r.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                    r.imageOffset().set(i==0?w/2:i==1?w/10:w*9/10, i==0?h/2:i==1?h*8/10:h/5,0);
                    r.imageExtent().set(1,1,1);
                }
                vkCmdCopyImageToBuffer(cmd,output.image,VK_IMAGE_LAYOUT_GENERAL,readback.handle,copy);
                Gpu.barrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_HOST_BIT,VK_ACCESS_HOST_READ_BIT);
                check(vkEndCommandBuffer(cmd),"end");
                var submit=VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(cmd.address()));
                var fence=s.callocLong(1);
                check(vkCreateFence(d,VkFenceCreateInfo.calloc(s).sType$Default(),null,fence),"fence");
                try {
                    check(vkQueueSubmit(q,submit,fence.get(0)),"submit");
                    check(vkWaitForFences(d,fence,true,30_000_000_000L),"wait for single test submission");
                } finally { vkDestroyFence(d,fence.get(0),null); }
                retired.forEach(Runnable::run); retired.clear();
                if (ice) {
                    require(!sr || image.dlss.active(),"No DLSS in ice test");
                    IceProbe.pixels(readback.mapped,f,sr);
                    continue;
                }
                if (denoise) {
                    require(!sr || image.dlss.active(),"No DLSS in denoiser test");
                    DenoiseProbe.pixels(readback.mapped,f,sr);
                    continue;
                }
                if (grass) { TerrainProbe.grassPixels(readback.mapped);continue; }
                if (lamp) { TerrainProbe.lampPixels(readback.mapped,f);continue; }
                if (lighting) { LightingProbe.pixels(readback.mapped,f);continue; }
                if (water) { probe.verify(f,readback.mapped);continue; }
                if (caustics) {
                    require(!sr || image.dlss.active(),"No DLSS in caustics test");
                    CausticProbe.pixels(readback.mapped,radiance.mapped,size,f,mode);
                    continue;
                }
                if (weather) { WeatherProbe.pixels(readback.mapped,f);continue; }
                if (exposure) {
                    require(!sr || image.dlss.active(),"No NGX in exposure test");
                    ExposureProbe.pixels(readback.mapped,f);
                    continue;
                }
                if (lightning) {
                    require(!sr || image.dlss.active(),"No DLSS in lightning test");
                    LightningProbe.pixels(readback.mapped,f,mode);
                    continue;
                }
                if (storm) {
                    require(!sr || image.dlss.active(),"No DLSS in storm test");
                    StormProbe.pixels(readback.mapped,radiance.mapped,f,mode);
                    continue;
                }
                if (atmosphere) {
                    require(!sr || image.dlss.active(),"No DLSS in grading test");
                    AtmosphereProbe.pixels(readback.mapped,f);
                    continue;
                }
                if (quality) {
                    require(!sr || image.dlss.active(),"No DLSS in chart test");
                    QualityScene.read(readback.mapped,f);
                    continue;
                }
                int center=readback.mapped.getInt(0), sky=readback.mapped.getInt(4), bottom=readback.mapped.getInt(8);
                System.out.printf("GPU smoke %s %dx%d -> %dx%d frame %d | ABGR center %08x sky %08x horizon %08x%n",
                    image.mode(),size.width(),size.height(),w,h,f,center,sky,bottom);
                require(!sr || image.dlss.active(),"No real DLSS evaluation");
                require((center>>>24)==255 && (sky>>>24)==255 && (bottom>>>24)==255,"Output alpha");
                require((center&255)>((center>>>16)&255)+60 && (sky&255)<((sky>>>16)&255),"Expected red triangle mesh and blue sky");
            }
        }
    }
    private static boolean fullImage() { return quality||grass||lamp||lighting||weather||atmosphere||denoise||water||caustics||ice||storm||lightning; }
    private static void device(VkInstance instance,VkPhysicalDevice physical,boolean sr,int w,int h,int frames) {
        try(var s=MemoryStack.stackPush()) {
            var count=s.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(physical,count,null);
            var queues=VkQueueFamilyProperties.calloc(count.get(0),s);
            vkGetPhysicalDeviceQueueFamilyProperties(physical,count,queues);
            int family=-1;
            for(int i=0;i<queues.remaining();i++) if ((queues.get(i).queueFlags()&3)==3) { family=i;break; }
            require(family>=0,"No compute queue");
            var root=VkPhysicalDeviceFeatures2.calloc(s).sType$Default();
            var names=new LinkedHashSet<String>();
            for (var set:List.of(Features.rayQueries(),Features.dlss())) {
                if(!sr && set.name().contains("DLSS")) continue;
                names.addAll(set.extensions());
                for (var feature:set.features()) feature.set(root,true,s);
            }
            names.add("VK_KHR_synchronization2");
            var sync=VkPhysicalDeviceSynchronization2Features.calloc(s).sType$Default().synchronization2(true);
            sync.pNext(root.pNext());
            var exts=s.mallocPointer(names.size());
            names.forEach(n -> exts.put(s.UTF8(n))); exts.flip();
            var qci=VkDeviceQueueCreateInfo.calloc(1,s).sType$Default().queueFamilyIndex(family).pQueuePriorities(s.floats(.05f));
            var create=VkDeviceCreateInfo.calloc(s).sType$Default().pNext(sync.address()).pEnabledFeatures(root.features())
                    .ppEnabledExtensionNames(exts).pQueueCreateInfos(qci);
            var handle=s.mallocPointer(1);
            check(vkCreateDevice(physical,create,null,handle),"logical device");
            var d=new VkDevice(handle.get(0),physical,create);
            long pool=0;
            try {
                vkGetDeviceQueue(d,family,0,handle);
                var queue=new VkQueue(handle.get(0),d);
                var out=s.callocLong(1);
                check(vkCreateCommandPool(d,VkCommandPoolCreateInfo.calloc(s).sType$Default()
                        .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT),null,out),"pool");
                pool=out.get(0);
                check(vkAllocateCommandBuffers(d,VkCommandBufferAllocateInfo.calloc(s).sType$Default()
                        .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandPool(pool).commandBufferCount(1),handle),"cmd");
                var cmd=new VkCommandBuffer(handle.get(0),d);
                if (allPresets) {
                    for(var preset:Reconstruction.values()) {
                        mode=preset;
                        render(d,family,queue,cmd,960,540,preset!=Reconstruction.NATIVE,1);
                    }
                } else render(d,family,queue,cmd,w,h,sr,frames);
            } finally {
                retired.forEach(Runnable::run); retired.clear();
                if(pool!=0) vkDestroyCommandPool(d,pool,null);
                vkDestroyDevice(d,null);
            }
        }
    }
    public static void main(String[] args) {
        var cases=List.of("small","dlss","4k","quality","native-quality","ultra-quality","presets","grass","lamp",
                "lighting","weather","water","caustics","dlss-caustics","atmosphere","dlss-atmosphere","denoise","dlss-denoise","ice","dlss-ice",
                "exposure","dlss-exposure","dlaa-exposure",
                "storm","dlss-storm","ultra-storm","lightning","dlss-lightning","ultra-lightning");
        if(args.length!=1 || !cases.contains(args[0])) throw new IllegalArgumentException(String.join(" | ",cases));
        ice=args[0].equals("ice") || args[0].equals("dlss-ice");
        water=args[0].equals("water");
        caustics=args[0].endsWith("caustics");
        denoise=args[0].endsWith("denoise");
        atmosphere=args[0].endsWith("atmosphere");
        exposure=args[0].endsWith("exposure");
        weather=args[0].equals("weather");
        storm=args[0].endsWith("storm");
        lightning=args[0].endsWith("lightning");
        lighting=args[0].equals("lighting");
        grass=args[0].equals("grass"); lamp=args[0].equals("lamp");
        quality=args[0].endsWith("quality");
        allPresets=args[0].equals("presets");
        mode=switch(args[0]) {
            case "dlss-ice" -> Reconstruction.PERFORMANCE;
            case "dlss-atmosphere","dlss-denoise","dlss-exposure","dlss-storm","dlss-lightning","dlss-caustics","quality" -> Reconstruction.QUALITY;
            case "dlaa-exposure" -> Reconstruction.DLAA;
            case "dlss","4k","ultra-quality","ultra-storm","ultra-lightning","presets" -> Reconstruction.ULTRA_PERFORMANCE;
            default -> Reconstruction.NATIVE;
        };
        boolean sr=mode!=Reconstruction.NATIVE, full=args[0].equals("4k");
        try(var s=MemoryStack.stackPush()) {
            var app=VkApplicationInfo.calloc(s).sType$Default().apiVersion(VK_API_VERSION_1_2).pApplicationName(s.UTF8("VoxLumen GPU check"));
            var ci=VkInstanceCreateInfo.calloc(s).sType$Default().pApplicationInfo(app);
            ci.ppEnabledExtensionNames(s.pointers(s.UTF8("VK_KHR_get_physical_device_properties2"),s.UTF8("VK_EXT_debug_utils")));
            if(VALIDATE) ci.ppEnabledLayerNames(s.pointers(s.UTF8("VK_LAYER_KHRONOS_validation")));
            var inst=s.callocPointer(1);
            check(vkCreateInstance(ci,null,inst),"instance");
            var instance=new VkInstance(inst.get(0),ci);
            var cb=VkDebugUtilsMessengerCallbackEXT.create((severity,type,ptr,user) -> {
                if ((severity&VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)!=0) errors++;
                System.err.println("VULKAN "+VkDebugUtilsMessengerCallbackDataEXT.create(ptr).pMessageString());
                return VK_FALSE;
            });
            long messenger=0;
            try {
                var di=VkDebugUtilsMessengerCreateInfoEXT.calloc(s).sType$Default().pfnUserCallback(cb)
                   .messageSeverity(VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT|VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
                   .messageType(VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT|VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT);
                var debug=s.callocLong(1);
                check(vkCreateDebugUtilsMessengerEXT(instance,di,null,debug),"validation callback");
                messenger=debug.get(0);
                var count=s.ints(0);
                check(vkEnumeratePhysicalDevices(instance,count,null),"adapters");
                var list=s.callocPointer(count.get(0));
                check(vkEnumeratePhysicalDevices(instance,count,list),"enumerate");
                VkPhysicalDevice selected=null;
                for(int i=0;i<count.get(0);i++) {
                    var pd=new VkPhysicalDevice(list.get(i),instance);
                    var props=VkPhysicalDeviceProperties.calloc(s);
                    vkGetPhysicalDeviceProperties(pd,props);
                    if((!sr || props.vendorID()==0x10de) && props.deviceType()==VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
                        selected=pd;
                        System.out.println("GPU "+props.deviceNameString()+" | validation="+VALIDATE);
                        break;
                    }
                }
                require(selected!=null,sr?"No NVIDIA discrete GPU":"No discrete Vulkan GPU");
                if(water)device(instance,selected,false,333,191,WaterProbe.FRAMES);
                else if(caustics)device(instance,selected,sr,StormProbe.W,StormProbe.H,CausticProbe.FRAMES);
                else if(storm)device(instance,selected,sr,StormProbe.W,StormProbe.H,StormProbe.FRAMES);
                else if(lightning)device(instance,selected,sr,StormProbe.W,StormProbe.H,LightningProbe.FRAMES);
                else if(ice) device(instance,selected,sr,IceProbe.W,IceProbe.H,IceProbe.FRAMES);
                else if(denoise) device(instance,selected,sr,DenoiseProbe.W,DenoiseProbe.H,DenoiseProbe.FRAMES);
                else if(exposure) device(instance,selected,sr,sr?960:383,sr?540:215,ExposureProbe.FRAMES);
                else if(atmosphere) device(instance,selected,sr,AtmosphereProbe.W,AtmosphereProbe.H,sr?AtmosphereProbe.GRADING_FRAMES:AtmosphereProbe.FRAMES);
                else device(instance,selected,sr,quality?QualityScene.W:full?W:sr?1920:384,
                    quality?QualityScene.H:full?H:sr?1080:216,weather?WeatherProbe.FRAMES:lighting?LightingProbe.FRAMES:quality?QualityScene.FRAMES:sr||lamp?2:1);
            } finally {
                if(messenger!=0) vkDestroyDebugUtilsMessengerEXT(instance,messenger,null);
                cb.free(); vkDestroyInstance(instance,null);
            }
            require(errors==0,"Validation errors "+errors);
            System.out.println("GPU smoke PASS | Vulkan callback errors="+errors);
        }
    }
}
