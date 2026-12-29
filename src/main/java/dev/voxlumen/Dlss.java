package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;
import java.io.IOException;

/** One NGX feature (DLSS Super Resolution or DLSS Ray Reconstruction) per selected mode and output extent. */
final class Dlss implements Upscaler {
    private final Gpu gpu;
    private final int width, height;
    final RenderSize input;
    final Reconstruction mode;
    private final Backend backend;
    private final DlssPreset preset;
    private final boolean rayReconstruction;
    private final StorageImage[] resources;
    private final long[] ids;
    private final float[] worldToView = new float[16];
    private final float[] viewToClip = new float[16];
    private long handle, descriptors, pool, set, layout, prepare, finish, lastTime;
    private boolean first = true, failed;

    Dlss(Gpu gpu, long mainSetLayout, Backend backend, Reconstruction mode, int width, int height) throws IOException {
        this(gpu, mainSetLayout, backend, mode, width, height, DlssPreset.AUTO);
    }

    Dlss(Gpu gpu, long mainSetLayout, Backend backend, Reconstruction mode, int width, int height,
         DlssPreset preset) throws IOException {
        this.gpu = gpu;
        this.backend = backend;
        this.preset = preset;
        this.rayReconstruction = backend == Backend.DLSS_RR;
        this.mode = mode;
        this.width = width;
        this.height = height;
        // The last RR image carries physical motion to frame generation only.
        int ngxCount = rayReconstruction ? 8 : 4;
        int count = rayReconstruction ? ngxCount + 1 : ngxCount;
        this.resources = new StorageImage[count];
        this.ids = new long[ngxCount * 2];
        try (var s = MemoryStack.stackPush()) {
            int[] size = new int[2];
            handle = Ngx.startUpscale(gpu, backend, mode, width, height, preset, size);
            if (handle == 0) throw new IOException("NGX did not return a session");
            input = new RenderSize(size[0], size[1]);
            int[] formats = rayReconstruction
                    ? new int[]{
                        VK_FORMAT_R16G16B16A16_SFLOAT, // 0: hdr color
                        VK_FORMAT_R32_SFLOAT,          // 1: depth
                        VK_FORMAT_R16G16_SFLOAT,       // 2: motion vectors
                        VK_FORMAT_R16G16B16A16_SFLOAT, // 3: output reconstructed
                        VK_FORMAT_R16G16B16A16_SFLOAT, // 4: diffuse albedo
                        VK_FORMAT_R16G16B16A16_SFLOAT, // 5: specular albedo
                        VK_FORMAT_R16G16B16A16_SFLOAT, // 6: normals + packed roughness
                        VK_FORMAT_R16G16_SFLOAT,       // 7: motion of reflected geometry
                        VK_FORMAT_R16G16_SFLOAT        // 8: frame generation motion
                    }
                    : new int[]{
                        VK_FORMAT_R16G16B16A16_SFLOAT,
                        VK_FORMAT_R32_SFLOAT,
                        VK_FORMAT_R16G16_SFLOAT,
                        VK_FORMAT_R16G16B16A16_SFLOAT
                    };
            var bindings = VkDescriptorSetLayoutBinding.calloc(count, s);
            for (int i = 0; i < count; i++) {
                var im = new StorageImage(gpu, i == 3 ? width : input.width(), i == 3 ? height : input.height(), formats[i],
                        VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
                                | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
                resources[i] = im;
                if (i < ngxCount) {
                    ids[2 * i] = im.image;
                    ids[2 * i + 1] = im.view;
                }
                bindings.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            var out = s.callocLong(1);
            Gpu.check(vkCreateDescriptorSetLayout(gpu.d, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default()
                    .pBindings(bindings), null, out), "DLSS bindings");
            descriptors = out.get(0);
            var sizes = VkDescriptorPoolSize.calloc(1, s).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(count);
            Gpu.check(vkCreateDescriptorPool(gpu.d, VkDescriptorPoolCreateInfo.calloc(s).sType$Default()
                    .maxSets(1).pPoolSizes(sizes), null, out), "DLSS pool");
            pool = out.get(0);
            Gpu.check(vkAllocateDescriptorSets(gpu.d, VkDescriptorSetAllocateInfo.calloc(s).sType$Default()
                    .descriptorPool(pool).pSetLayouts(s.longs(descriptors)), out), "DLSS set");
            set = out.get(0);
            var writes = VkWriteDescriptorSet.calloc(count, s);
            for (int i = 0; i < count; i++) {
                var info = VkDescriptorImageInfo.calloc(1, s).imageView(resources[i].view)
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(info).descriptorCount(1);
            }
            vkUpdateDescriptorSets(gpu.d, writes, null);
            Gpu.check(vkCreatePipelineLayout(gpu.d, VkPipelineLayoutCreateInfo.calloc(s).sType$Default()
                    .pSetLayouts(s.longs(mainSetLayout, descriptors)), null, out), "DLSS layout");
            layout = out.get(0);
            prepare = gpu.pipeline(layout, rayReconstruction ? "rr_prepare" : "sr_prepare");
            finish = gpu.pipeline(layout, "sr_finish");
        } catch (Throwable e) {
            close();
            throw e;
        }
    }

    @Override public RenderSize input() { return input; }
    @Override public Backend backend() { return backend; }
    @Override public int jitterPhases() { return mode.phases; }
    @Override public boolean isRayReconstruction() { return rayReconstruction; }
    @Override public boolean active() { return !failed && !first; }
    @Override public boolean available() { return !failed && handle != 0; }
    @Override public StorageImage depthImage() { return resources[1]; }
    @Override public StorageImage motionImage() { return resources[rayReconstruction ? 8 : 2]; }

    @Override
    public String label() {
        return rayReconstruction ? "NVIDIA DLSS-RR " + mode.shortName : "NVIDIA " + mode.label;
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
            for (int i = 0; i < resources.length; i++) {
                if (i != 3) resources[i].transition(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            try {
                // Positive ray shift displaces projected geometry negatively; NGX takes projection displacement.
                if (rayReconstruction) {
                    view.writeWorldToView(worldToView, 0);
                    view.writeViewToClip(viewToClip, 0);
                    Ngx.evaluateRr(handle, cmd.address(), ids, worldToView, viewToClip,
                            -view.jx(), -view.jy(), reset || first, dt);
                } else {
                    Ngx.evaluate(handle, cmd.address(), ids, -view.jx(), -view.jy(), reset || first, dt);
                }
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
                Config.LOG.info("VoxLumen | {} | NGX evaluate OK | {}x{} -> {}x{} | preset hint={}",
                        label(), input.width(), input.height(), width, height, preset);
            }
            first = false;
            return true;
        }
    }

    @Override
    public void close() {
        if (handle != 0) { Ngx.release(handle); handle = 0; }
        if (finish != 0) vkDestroyPipeline(gpu.d, finish, null);
        if (prepare != 0) vkDestroyPipeline(gpu.d, prepare, null);
        if (layout != 0) vkDestroyPipelineLayout(gpu.d, layout, null);
        if (pool != 0) vkDestroyDescriptorPool(gpu.d, pool, null);
        if (descriptors != 0) vkDestroyDescriptorSetLayout(gpu.d, descriptors, null);
        for (var im : resources) if (im != null) im.close();
        finish = prepare = layout = pool = descriptors = 0;
    }
}
