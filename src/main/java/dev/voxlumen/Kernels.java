package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** One descriptor set per in-flight submission. No image read from the vanilla world renderer. */
final class Kernels implements AutoCloseable {
    final Gpu gpu;
    final long descriptors, layout, sampler, trace, local, resolve, upscale;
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
            var li=VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(descriptors));
            Gpu.check(vkCreatePipelineLayout(gpu.d,li,null,out),"pipeline layout");
            layout=out.get(0);
            var si=VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_LINEAR)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR).minLod(0).maxLod(8)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_REPEAT).addressModeV(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_REPEAT);
            Gpu.check(vkCreateSampler(gpu.d,si,null,out),"scene sampler");
            sampler=out.get(0);
        }
        trace=gpu.pipeline(layout,"trace");
        local=gpu.pipeline(layout,"local");
        resolve=gpu.pipeline(layout,"resolve");
        upscale=gpu.pipeline(layout,"upscale");
    }
    final class Images implements AutoCloseable {
        final Gpu.Buffer samples, historyA,historyB, output, guides;
        final int width,height;
        final RenderSize input;
        final Reconstruction request;
        Dlss dlss;
        Images(int w,int h,Reconstruction requested) {
            width=w; height=h; request=requested;
            if (request!=Reconstruction.NATIVE) {
                try { dlss=new Dlss(gpu,descriptors,request,width,height); }
                catch (java.io.IOException|RuntimeException|LinkageError e) {
                    Config.LOG.warn("{} unavailable, rendering at native resolution. {}",request.label,e.toString());
                }
            }
            input=dlss==null ? new RenderSize(w,h) : dlss.input;
            long outBytes=4L*w*h, frameBytes=16L*input.width()*input.height();
            if (Math.max(outBytes,frameBytes)>gpu.maxStorage)
                throw new IllegalArgumentException("VoxLumen: framebuffer exceeds maxStorageBufferRange");
            samples=gpu.buffer((int)frameBytes,Gpu.STORAGE);
            guides=gpu.buffer((int)frameBytes,Gpu.STORAGE);
            historyA=gpu.buffer((int)frameBytes,Gpu.STORAGE);
            historyB=gpu.buffer((int)frameBytes,Gpu.STORAGE);
            output=gpu.buffer((int)outBytes,Gpu.STORAGE|Gpu.UPLOAD);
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
            vkUpdateDescriptorSets(gpu.d,writes,null);
            vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,layout,0,s.longs(frame.set),null);
        }
    }
    private static void dispatch(VkCommandBuffer cmd,long pipeline,int w,int h) {
        vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline);
        vkCmdDispatch(cmd,(w+7)/8,(h+7)/8,1);
    }
    private static void next(VkCommandBuffer cmd) {
        Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT);
    }
    void record(VkCommandBuffer cmd,Frame frame,Accel.Structure tlas,long[] views,Images images,
                RenderSize size,boolean odd,long target,float jx,float jy,boolean reset) {
        bind(cmd,frame,tlas,views,images,odd);
        dispatch(cmd,trace,size.width(),size.height());
        next(cmd);
        if(frame.sceneUpload.mapped.getInt(Frame.VIEW_BYTES-8)!=0) {
            dispatch(cmd,local,(size.width()+1)/2,(size.height()+1)/2);
            next(cmd);
        }
        dispatch(cmd,resolve,size.width(),size.height());
        next(cmd);
        boolean sr=images.dlss!=null && images.dlss.record(cmd,frame,jx,jy,reset);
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
        vkDestroyPipeline(gpu.d,upscale,null);
        vkDestroyPipeline(gpu.d,resolve,null);
        vkDestroyPipeline(gpu.d,local,null);
        vkDestroyPipeline(gpu.d,trace,null);
        vkDestroySampler(gpu.d,sampler,null);
        vkDestroyPipelineLayout(gpu.d,layout,null);
        vkDestroyDescriptorSetLayout(gpu.d,descriptors,null);
    }
}
