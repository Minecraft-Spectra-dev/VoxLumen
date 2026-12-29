package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;
import java.io.IOException;

/** AMD FidelityFX Super Resolution upscaler session. */
final class Fsr implements Upscaler {
    private final Gpu gpu;
    private final int width, height;
    final RenderSize input;
    final Reconstruction mode;
    private final int phases;
    private final String provider;
    private final StorageImage[] resources = new StorageImage[4];
    private long handle, descriptors, pool, set, layout, prepare, finish, lastTime;
    private boolean first = true, failed;

    Fsr(Gpu gpu, long mainSetLayout, Reconstruction mode, int width, int height) throws IOException {
        this(gpu, mainSetLayout, mode, width, height, FsrVersion.AUTO);
    }

    Fsr(Gpu gpu, long mainSetLayout, Reconstruction mode, int width, int height, FsrVersion version) throws IOException {
        this.gpu = gpu;
        this.mode = mode;
        this.width = width;
        this.height = height;
        try (var s = MemoryStack.stackPush()) {
            int[] info = new int[3];
            String[] actual = new String[1];
            handle = Ffx.startUpscale(gpu, mode, width, height, version, info, actual);
            if (handle == 0) throw new IOException("AMD FidelityFX did not return an upscale session");
            input = new RenderSize(info[0], info[1]);
            phases = Math.max(8, info[2]);
            provider = actual[0];
            int[] formats = {
                VK_FORMAT_R16G16B16A16_SFLOAT,
                VK_FORMAT_R32_SFLOAT,
                VK_FORMAT_R16G16_SFLOAT,
                VK_FORMAT_R16G16B16A16_SFLOAT
            };
            var bindings = VkDescriptorSetLayoutBinding.calloc(4, s);
            for (int i = 0; i < 4; i++) {
                var im = new StorageImage(gpu, i == 3 ? width : input.width(), i == 3 ? height : input.height(), formats[i],
                        VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
                                | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
                resources[i] = im;
                bindings.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            var out = s.callocLong(1);
            Gpu.check(vkCreateDescriptorSetLayout(gpu.d, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default()
                    .pBindings(bindings), null, out), "FSR bindings");
            descriptors = out.get(0);
            var sizes = VkDescriptorPoolSize.calloc(1, s).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(4);
            Gpu.check(vkCreateDescriptorPool(gpu.d, VkDescriptorPoolCreateInfo.calloc(s).sType$Default()
                    .maxSets(1).pPoolSizes(sizes), null, out), "FSR pool");
            pool = out.get(0);
            Gpu.check(vkAllocateDescriptorSets(gpu.d, VkDescriptorSetAllocateInfo.calloc(s).sType$Default()
                    .descriptorPool(pool).pSetLayouts(s.longs(descriptors)), out), "FSR set");
            set = out.get(0);
            var writes = VkWriteDescriptorSet.calloc(4, s);
            for (int i = 0; i < 4; i++) {
                var imgInfo = VkDescriptorImageInfo.calloc(1, s).imageView(resources[i].view)
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(imgInfo).descriptorCount(1);
            }
            vkUpdateDescriptorSets(gpu.d, writes, null);
            Gpu.check(vkCreatePipelineLayout(gpu.d, VkPipelineLayoutCreateInfo.calloc(s).sType$Default()
                    .pSetLayouts(s.longs(mainSetLayout, descriptors)), null, out), "FSR layout");
            layout = out.get(0);
            prepare = gpu.pipeline(layout, "sr_prepare");
            finish = gpu.pipeline(layout, "sr_finish");
        } catch (Throwable e) {
            close();
            throw e;
        }
    }

    @Override public RenderSize input() { return input; }
    @Override public Backend backend() { return Backend.FSR; }
    @Override public int jitterPhases() { return phases; }
    @Override public boolean isRayReconstruction() { return false; }
    @Override public boolean active() { return !failed && !first; }
    @Override public boolean available() { return !failed && handle != 0; }
    @Override public StorageImage depthImage() { return resources[1]; }
    @Override public StorageImage motionImage() { return resources[2]; }

    @Override
    public String label() {
        return "AMD FSR " + (provider == null ? "" : provider + " ") + mode.shortName;
    }

    @Override
    public boolean record(VkCommandBuffer cmd, Frame frame, View view, boolean reset) {
        if (failed) return false;
        long now = frame.exportFrameMillis > 0 ? 0 : System.nanoTime();
        float dt = frame.upscalerMillis(lastTime, now);
        lastTime = now;
        try (var s = MemoryStack.stackPush()) {
            var sets = s.longs(frame.set, set);
            for (var im : resources) im.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, sets, null);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, prepare);
            vkCmdDispatch(cmd, (input.width() + 7) / 8, (input.height() + 7) / 8, 1);
            for (int i = 0; i < 3; i++) resources[i].transition(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            try {
                Ffx.dispatchUpscale(handle, cmd.address(),
                        resources[0].image, resources[1].image, resources[2].image, resources[3].image,
                        -view.jx(), -view.jy(), reset || first, dt,
                        0.05f, Float.MAX_VALUE, view.fovY(), 0.2f);
            } catch (IllegalStateException | LinkageError e) {
                failed = true;
                Gpu.sync(cmd);
                Config.LOG.error("{} failed, using fixed spatial upscale at unchanged input size", label(), e);
                return false;
            }
            Gpu.sync(cmd);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, sets, null);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, finish);
            vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1);
            if (first) {
                Config.LOG.info("VoxLumen | {} | FFX dispatch OK | {}x{} -> {}x{}",
                        label(), input.width(), input.height(), width, height);
            }
            first = false;
            return true;
        }
    }

    @Override
    public void close() {
        if (handle != 0) { Ffx.releaseUpscale(handle); handle = 0; }
        if (finish != 0) vkDestroyPipeline(gpu.d, finish, null);
        if (prepare != 0) vkDestroyPipeline(gpu.d, prepare, null);
        if (layout != 0) vkDestroyPipelineLayout(gpu.d, layout, null);
        if (pool != 0) vkDestroyDescriptorPool(gpu.d, pool, null);
        if (descriptors != 0) vkDestroyDescriptorSetLayout(gpu.d, descriptors, null);
        for (var im : resources) if (im != null) im.close();
        finish = prepare = layout = pool = descriptors = 0;
    }
}
