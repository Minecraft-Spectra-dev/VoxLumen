package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;
import java.io.IOException;

/** One NGX feature per selected mode and output extent, using NGX's recommended fixed input size. */
final class Dlss implements AutoCloseable {
    private final Gpu gpu;
    private final int width,height;
    final RenderSize input;
    final Reconstruction mode;
    private final StorageImage[] resources=new StorageImage[4];
    private final long[] ids=new long[8];
    private long handle,descriptors,pool,set,layout,prepare,finish,lastTime;
    private boolean first=true,failed;
    Dlss(Gpu gpu,long mainSetLayout,Reconstruction mode,int width,int height) throws IOException {
        this.gpu=gpu; this.mode=mode; this.width=width; this.height=height;
        try (var s=MemoryStack.stackPush()) {
            int[] size=new int[2];
            handle=Ngx.start(gpu,mode,width,height,size);
            if(handle==0) throw new IOException("NGX did not return a session");
            input=new RenderSize(size[0],size[1]);
            int[] formats={VK_FORMAT_R16G16B16A16_SFLOAT,VK_FORMAT_R32_SFLOAT,VK_FORMAT_R16G16_SFLOAT,VK_FORMAT_R16G16B16A16_SFLOAT};
            var bindings=VkDescriptorSetLayoutBinding.calloc(4,s);
            for(int i=0;i<4;i++) {
                var im=new StorageImage(gpu,i==3?width:input.width(),i==3?height:input.height(),formats[i],
                        VK_IMAGE_USAGE_STORAGE_BIT|VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_SRC_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
                resources[i]=im;
                ids[2*i]=im.image; ids[2*i+1]=im.view;
                bindings.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            var out=s.callocLong(1);
            Gpu.check(vkCreateDescriptorSetLayout(gpu.d,VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default()
                    .pBindings(bindings),null,out),"DLSS bindings");
            descriptors=out.get(0);
            var sizes=VkDescriptorPoolSize.calloc(1,s).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(4);
            Gpu.check(vkCreateDescriptorPool(gpu.d,VkDescriptorPoolCreateInfo.calloc(s).sType$Default()
                    .maxSets(1).pPoolSizes(sizes),null,out),"DLSS pool");
            pool=out.get(0);
            Gpu.check(vkAllocateDescriptorSets(gpu.d,VkDescriptorSetAllocateInfo.calloc(s).sType$Default()
                    .descriptorPool(pool).pSetLayouts(s.longs(descriptors)),out),"DLSS set");
            set=out.get(0);
            var writes=VkWriteDescriptorSet.calloc(4,s);
            for (int i=0;i<4;i++) {
                var info=VkDescriptorImageInfo.calloc(1,s).imageView(resources[i].view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(info).descriptorCount(1);
            }
            vkUpdateDescriptorSets(gpu.d,writes,null);
            Gpu.check(vkCreatePipelineLayout(gpu.d,VkPipelineLayoutCreateInfo.calloc(s).sType$Default()
                    .pSetLayouts(s.longs(mainSetLayout,descriptors)),null,out),"DLSS layout");
            layout=out.get(0);
            prepare=gpu.pipeline(layout,"sr_prepare");
            finish=gpu.pipeline(layout,"sr_finish");
        } catch(Throwable e) { close(); throw e; }
    }
    boolean active() { return !failed && !first; }
    boolean available() { return !failed && handle!=0; }
    boolean record(VkCommandBuffer cmd,Frame frame,float jx,float jy,boolean reset) {
        if(failed) return false;
        long now=System.nanoTime();
        float dt=lastTime==0?0:Math.clamp((now-lastTime)*1e-6f,0f,500f);
        lastTime=now;
        try(var s=MemoryStack.stackPush()) {
            var sets=s.longs(frame.set,set);
            for(var im:resources) im.transition(cmd,VK_IMAGE_LAYOUT_GENERAL);
            vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,layout,0,sets,null);
            vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,prepare);
            vkCmdDispatch(cmd,(input.width()+7)/8,(input.height()+7)/8,1);
            for(int i=0;i<3;i++) resources[i].transition(cmd,VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            try {
                // A positive shift of the ray's sample position moves projected geometry
                // in the opposite direction. NGX consumes that projection displacement.
                Ngx.evaluate(handle,cmd.address(),ids,-jx,-jy,reset||first,dt);
            } catch(IllegalStateException|LinkageError e) {
                failed=true;
                Gpu.sync(cmd);
                Config.LOG.error("NVIDIA DLSS SR failed, using fixed spatial upscale at unchanged input size",e);
                return false;
            }
            Gpu.sync(cmd);
            // NGX is free to change all previously bound compute pipelines and descriptor sets.
            vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,layout,0,sets,null);
            vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,finish);
            vkCmdDispatch(cmd,(width+7)/8,(height+7)/8,1);
            if (first) Config.LOG.info("VoxLumen | NVIDIA {} | NGX evaluate OK | {}x{} -> {}x{}",
                    mode.label,input.width(),input.height(),width,height);
            first=false;
            return true;
        }
    }
    public void close() {
        if(handle!=0) { Ngx.release(handle); handle=0; }
        if(finish!=0) vkDestroyPipeline(gpu.d,finish,null);
        if(prepare!=0) vkDestroyPipeline(gpu.d,prepare,null);
        if(layout!=0) vkDestroyPipelineLayout(gpu.d,layout,null);
        if(pool!=0) vkDestroyDescriptorPool(gpu.d,pool,null);
        if(descriptors!=0) vkDestroyDescriptorSetLayout(gpu.d,descriptors,null);
        for(var im:resources) if(im!=null) im.close();
        finish=prepare=layout=pool=descriptors=0;
    }
}
