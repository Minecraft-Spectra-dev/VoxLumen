package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** One descriptor set per in-flight submission. No image read from the vanilla world renderer. */
final class Kernels implements AutoCloseable {
    final Gpu gpu;
    final long descriptors, layout, sampler, trace, local, resolve, exposure, precipitation, upscale, clouds, noiseSampler;
    private final StorageImage noise;
    private final Gpu.Buffer weatherMap;
    private final Gpu.Buffer emptyWater;
    private final WaterPass.Programs water;
    private final CloudHistory cloudHistory=new CloudHistory();
    private boolean noiseReady;
    static final int MAX_SKY=704;
    Kernels(Gpu gpu) {
        this.gpu=gpu;
        try (var s=MemoryStack.stackPush()) {
            var bindings=VkDescriptorSetLayoutBinding.calloc(RayLayout.bindings(),s);
            for (int i=0;i<RayLayout.bindings();i++) bindings.get(i).binding(i).descriptorType(RayLayout.type(i))
                    .descriptorCount(RayLayout.count(i)).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            var di=VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings);
            var out=s.callocLong(1);
            Gpu.check(vkCreateDescriptorSetLayout(gpu.d,di,null,out),"descriptor layout");
            descriptors=out.get(0);
            var push=VkPushConstantRange.calloc(1,s).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
            var li=VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(descriptors)).pPushConstantRanges(push);
            Gpu.check(vkCreatePipelineLayout(gpu.d,li,null,out),"pipeline layout");
            layout=out.get(0);
            var si=VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_LINEAR)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR).minLod(0).maxLod(8)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_REPEAT).addressModeV(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_REPEAT);
            Gpu.check(vkCreateSampler(gpu.d,si,null,out),"scene sampler");
            sampler=out.get(0);
            si.magFilter(VK_FILTER_LINEAR).maxLod(0);
            Gpu.check(vkCreateSampler(gpu.d,si,null,out),"cloud noise sampler");
            noiseSampler=out.get(0);
        }
        noise=new StorageImage(gpu,64,64,64,VK_FORMAT_R8_UNORM,
                VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        weatherMap=gpu.buffer(MAX_SKY*MAX_SKY*2*8,Gpu.STORAGE);
        clouds=gpu.pipeline(layout,"clouds");
        trace=gpu.pipeline(layout,"trace");
        local=gpu.pipeline(layout,"local");
        resolve=gpu.pipeline(layout,"resolve");
        exposure=gpu.pipeline(layout,"exposure");
        precipitation=gpu.pipeline(layout,"precipitation");
        upscale=gpu.pipeline(layout,"upscale");
        emptyWater=gpu.buffer(16,Gpu.STORAGE);
        water=new WaterPass.Programs(gpu,layout);
    }
    private void initializeNoise(VkCommandBuffer cmd) {
        if (noiseReady) return;
        var staging=gpu.upload(64*64*64,Gpu.UPLOAD);
        var random=new java.util.SplittableRandom(0x56b10c);
        while(staging.mapped.hasRemaining()) staging.mapped.putInt(random.nextInt());
        try (var s=MemoryStack.stackPush()) {
            noise.transition(cmd,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            var region=VkBufferImageCopy.calloc(1,s);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(64,64,64);
            vkCmdCopyBufferToImage(cmd,staging.handle,noise.image,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,region);
            noise.transition(cmd,VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        gpu.later(staging::close);
        noiseReady=true;
    }
    final class Images implements AutoCloseable {
        final Gpu.Buffer samples, historyA,historyB, output, guides;
        final int width,height,pixelBytes;
        final RenderSize input;
        final Reconstruction request;
        Dlss dlss;
        private long lastExposureNanos;
        private int lastExposureMode;
        int strikeSignature;
        Images(int w,int h,Reconstruction requested) {
            width=w; height=h; request=requested;
            if (request!=Reconstruction.NATIVE) {
                try { dlss=new Dlss(gpu,descriptors,request,width,height); }
                catch (java.io.IOException|RuntimeException|LinkageError e) {
                    Config.LOG.warn("{} unavailable, rendering at native resolution. {}",request.label,e.toString());
                }
            }
            input=dlss==null ? new RenderSize(w,h) : dlss.input;
            // One float after the copied RGBA pixels holds the gain across in-flight frames.
            long outBytes=4L*w*h+Float.BYTES, frameBytes=16L*input.width()*input.height();
            if (Math.max(outBytes,frameBytes)>gpu.maxStorage)
                throw new IllegalArgumentException("VoxLumen: framebuffer exceeds maxStorageBufferRange");
            pixelBytes=(int)(outBytes-Float.BYTES);
            // Resolve is the last consumer of noisy radiance. Reuse it for one RGBA per
            // output pixel in wet weather, including 3x reconstruction on each axis.
            samples=gpu.buffer((int)Math.max(frameBytes,pixelBytes),Gpu.STORAGE|Gpu.COPY);
            guides=gpu.buffer((int)frameBytes,Gpu.STORAGE|Gpu.UPLOAD);
            historyA=gpu.buffer((int)frameBytes,Gpu.STORAGE);
            historyB=gpu.buffer((int)frameBytes,Gpu.STORAGE);
            output=gpu.buffer((int)outBytes,Gpu.STORAGE|Gpu.UPLOAD);
        }
        void resetExposure() { lastExposureMode=0; }
        private void meter(VkCommandBuffer cmd,int mode,long now) {
            if(mode==0) { resetExposure(); return; }
            // Adapt through fast turns even when reprojection had to discard its own history.
            float seconds=lastExposureMode==mode ? Math.clamp((now-lastExposureNanos)*1e-9f,0f,.25f) : -1f;
            lastExposureNanos=now;
            lastExposureMode=mode;
            try(var s=MemoryStack.stackPush()) {
                vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,s.floats(seconds));
            }
            dispatch(cmd,exposure,8,8);
            next(cmd);
        }
        Reconstruction jitterMode() { return dlss!=null && dlss.available() ? request:Reconstruction.NATIVE; }
        String mode() {
            if (request==Reconstruction.NATIVE) return "Native";
            if (dlss==null) return "Native (NGX unavailable)";
            return dlss.active() ? request.label : "Spatial fallback";
        }
        public void close() {
            if (dlss!=null) dlss.close();
            samples.close(); guides.close(); historyA.close(); historyB.close(); output.close();
        }
    }
    private void writeBuffer(MemoryStack s,VkWriteDescriptorSet write,Gpu.Buffer buffer) {
        var bi=VkDescriptorBufferInfo.calloc(1,s).buffer(buffer.handle).offset(0).range(buffer.bytes);
        write.pBufferInfo(bi).descriptorCount(1);
    }
    private void bind(VkCommandBuffer cmd,Frame frame,Accel.Structure tlas,long[] views,Images images,boolean odd) {
        try (var s=MemoryStack.stackPush()) {
            var writes=VkWriteDescriptorSet.calloc(RayLayout.bindings(),s);
            for (int i=0;i<RayLayout.bindings();i++) writes.get(i).sType$Default().dstSet(frame.set).dstBinding(i)
                    .descriptorType(RayLayout.type(i)).descriptorCount(RayLayout.count(i));
            var acceleration=VkWriteDescriptorSetAccelerationStructureKHR.calloc(s).sType$Default()
                    .pAccelerationStructures(s.longs(tlas.handle));
            writes.get(0).pNext(acceleration);
            writeBuffer(s,writes.get(1),frame.scene);
            var textures=VkDescriptorImageInfo.calloc(views.length,s);
            for (int i=0;i<views.length;i++) textures.get(i).imageView(views[i]).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            writes.get(2).pImageInfo(textures).descriptorCount(views.length);
            writes.get(3).pImageInfo(VkDescriptorImageInfo.calloc(1,s).sampler(sampler)).descriptorCount(1);
            writeBuffer(s,writes.get(4),images.samples);
            writeBuffer(s,writes.get(5),odd ? images.historyB : images.historyA);
            writeBuffer(s,writes.get(6),odd ? images.historyA : images.historyB);
            writeBuffer(s,writes.get(7),images.output);
            writeBuffer(s,writes.get(8),images.guides);
            writeBuffer(s,writes.get(9),weatherMap);
            writes.get(10).pImageInfo(VkDescriptorImageInfo.calloc(1,s).imageView(noise.view)
                    .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)).descriptorCount(1);
            writes.get(11).pImageInfo(VkDescriptorImageInfo.calloc(1,s).sampler(noiseSampler)).descriptorCount(1);
            writeBuffer(s,writes.get(12),frame.water==null?emptyWater:frame.water.field());
            vkUpdateDescriptorSets(gpu.d,writes,null);
            vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,layout,0,s.longs(frame.set),null);
        }
    }
    private static void dispatch(VkCommandBuffer cmd,long pipeline,int w,int h) {
        vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline);
        vkCmdDispatch(cmd,(w+7)/8,(h+7)/8,1);
    }
    static void next(VkCommandBuffer cmd) {
        Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT);
    }
    void record(VkCommandBuffer cmd,Frame frame,Accel.Structure tlas,long[] views,Images images,
                RenderSize size,boolean odd,long target,float jx,float jy,boolean reset,long now) {
        var view=frame.sceneUpload.mapped;
        int side=(int)view.getFloat(Frame.VIEW_BYTES-24);
        if(side<0 || side>MAX_SKY || side%16!=0) throw new IllegalStateException("Invalid cloud map side");
        initializeNoise(cmd);
        bind(cmd,frame,tlas,views,images,odd);
        int stride=cloudHistory.stride(view,reset);
        if(stride>0) {
            float y=view.getFloat(Frame.VIEW_BYTES-56), bottom=view.getFloat(Frame.VIEW_BYTES-48);
            boolean inside=y>bottom && y<bottom+view.getFloat(Frame.VIEW_BYTES-44);
            dispatch(cmd,clouds,side/stride,(inside ? side*2 : side)/stride);
            next(cmd);
        }
        if(frame.water!=null)frame.water.record(cmd,water,layout);
        dispatch(cmd,trace,size.width(),size.height());
        next(cmd);
        if(view.getInt(Frame.VIEW_BYTES-8)!=0) {
            dispatch(cmd,local,(size.width()+1)/2,(size.height()+1)/2);
            next(cmd);
        }
        if(frame.water!=null && frame.water.sun()){
            int scale=WaterPass.SCALE;
            dispatch(cmd,water.volume,(size.width()+scale-1)/scale,(size.height()+scale-1)/scale);
            next(cmd);
        }
        dispatch(cmd,resolve,size.width(),size.height());
        next(cmd);
        images.meter(cmd,(view.getInt(Frame.FLAGS_OFFSET)>>>Frame.EXPOSURE_SHIFT)&7,now);
        int radius=(int)view.getFloat(Frame.WEATHER_OFFSET+12);
        if(radius>0) {
            Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdFillBuffer(cmd,images.samples.handle,0,images.pixelBytes,0);
            Gpu.barrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT);
            int span=2*radius+3; // include one cell of lateral drift
            dispatch(cmd,precipitation,span*16,span*8); // one 8x8 group per type and world cell
            next(cmd);
        }
        int signature=view.getInt(Lightning.SIGNATURE);
        boolean sr=images.dlss!=null && images.dlss.record(cmd,frame,jx,jy,reset || signature!=images.strikeSignature);
        images.strikeSignature=signature;
        if (images.dlss!=null) try(var s=MemoryStack.stackPush()) {
            vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,layout,0,s.longs(frame.set),null);
        }
        if (!sr) dispatch(cmd,upscale,images.width,images.height);
        Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT);
        try (var s=MemoryStack.stackPush()) {
            var region=VkBufferImageCopy.calloc(1,s);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(images.width,images.height,1);
            vkCmdCopyBufferToImage(cmd,images.output.handle,target,VK_IMAGE_LAYOUT_GENERAL,region);
        }
        Gpu.sync(cmd);
    }
    public void close() {
        water.close();
        emptyWater.close();
        vkDestroyPipeline(gpu.d,clouds,null);
        weatherMap.close();
        noise.close();
        vkDestroySampler(gpu.d,noiseSampler,null);
        vkDestroyPipeline(gpu.d,upscale,null);
        vkDestroyPipeline(gpu.d,exposure,null);
        vkDestroyPipeline(gpu.d,resolve,null);
        vkDestroyPipeline(gpu.d,local,null);
        vkDestroyPipeline(gpu.d,trace,null);
        vkDestroySampler(gpu.d,sampler,null);
        vkDestroyPipeline(gpu.d,precipitation,null);
        vkDestroyPipelineLayout(gpu.d,layout,null);
        vkDestroyDescriptorSetLayout(gpu.d,descriptors,null);
    }
}
