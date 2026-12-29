package dev.voxlumen;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** One NRD history at internal resolution. The SDK supplies SPIR-V and pass order,
 * while the game's compute queue owns every image, dispatch and lifetime. */
final class Nrd implements AutoCloseable {
    static final int REBLUR = 3, RELAX = 4;
    private static final int[] FORMATS = {
            VK_FORMAT_R16G16_SFLOAT, VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_R32_SFLOAT,
            VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R16G16B16A16_SFLOAT,
            VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R16G16B16A16_SFLOAT
    };
    private static final int MAX_PASSES = 128;
    private static final int STORAGE = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, SAMPLED = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE;
    private static final int UNIFORM = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC;
    private static final int COMPUTE = VK_SHADER_STAGE_COMPUTE_BIT;
    private static boolean loaded;
    private static native long create(boolean relax, ByteBuffer info);
    private static native ByteBuffer shader(long handle, int index);
    private static native int dispatches(long handle, ByteBuffer scene, int frame, float dt, boolean reset, ByteBuffer plan);
    private static native void destroy(long handle);

    private static synchronized void load(Gpu gpu) throws IOException {
        if (loaded) return;
        if (!System.getProperty("os.name").startsWith("Windows") ||
                !List.of("amd64", "x86_64").contains(System.getProperty("os.arch")))
            throw new IOException("NRD bridge requires Windows x64");
        try (var in = Nrd.class.getResourceAsStream("/voxlumen/win64/nrd.sha256")) {
            if (in == null) throw new IOException("NRD not included in this build");
            String hash = new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
            if (!hash.matches("[0-9a-f]{64}")) throw new IOException("Invalid NRD bridge hash");
            var dir = RuntimeLibraries.bridgeDirectory(gpu, "nrd", hash);
            System.load(Ngx.extractBinary(dir, "voxlumen_nrd.dll", hash).toString());
            loaded = true;
        }
    }

    private final Gpu gpu;
    private final VkDevice device;
    private final int width, height;
    final int mode;
    private final long[] samplers = new long[2];
    private final ByteBuffer plan = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.nativeOrder());
    private final List<Binding> bindings = new ArrayList<>();
    private final Binding[] calls = new Binding[MAX_PASSES];
    private final int[] gridX = new int[MAX_PASSES], gridY = new int[MAX_PASSES], offsets = new int[MAX_PASSES];
    private StorageImage[] images;
    private Gpu.Buffer constants;
    private ByteBuffer uploads;
    private Program[] programs;
    private long handle, pool, uniformsLayout, uniformSet, ioLayout, ioSet, ioPipelineLayout, prepare, finish;
    private int textureBase, storageBase, alignment, maxConstantSize, count, index;
    private long lastTime;
    private float previousPower;

    Nrd(Gpu gpu, long mainLayout, RenderSize size, int mode) throws IOException {
        this.gpu = gpu;
        device = gpu.d;
        this.mode = mode;
        width = size.width();
        height = size.height();
        load(gpu);
        try (var s = MemoryStack.stackPush()) {
            var properties = VkPhysicalDeviceProperties.calloc(s);
            vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), properties);
            var limits = properties.limits();
            var features10 = VkPhysicalDeviceFeatures.calloc(s);
            vkGetPhysicalDeviceFeatures(device.getPhysicalDevice(), features10);
            int slots = FORMATS.length + RayLayout.required(STORAGE);
            if (!features10.shaderStorageImageExtendedFormats() || !features10.shaderStorageImageWriteWithoutFormat()
                    || Integer.toUnsignedLong(limits.maxPerStageDescriptorStorageImages()) < slots
                    || Integer.toUnsignedLong(limits.maxDescriptorSetStorageImages()) < slots
                    || Integer.toUnsignedLong(limits.maxPerStageResources()) < RayLayout.bindings() + Dynamic.TEXTURES - 1 + FORMATS.length)
                throw new IOException("Insufficient Vulkan image features or descriptors for NRD");
            alignment = Math.max(4, (int) limits.minUniformBufferOffsetAlignment());
            handle = create(mode == RELAX, plan);
            if (handle == 0) throw new IOException("NRD has no instance");
            int sampler = plan.getInt(), cb = plan.getInt();
            textureBase = plan.getInt();
            storageBase = plan.getInt();
            maxConstantSize = plan.getInt();
            programs = new Program[plan.getInt()];
            images = new StorageImage[FORMATS.length + plan.getInt()];
            for (int i = 0; i < images.length; i++) {
                int format = i < FORMATS.length ? FORMATS[i] : plan.getInt();
                int scale = i < FORMATS.length ? 1 : plan.getInt();
                var features = VkFormatProperties.calloc(s);
                vkGetPhysicalDeviceFormatProperties(device.getPhysicalDevice(), format, features);
                int required = VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
                if ((features.optimalTilingFeatures() & required) != required)
                    throw new IOException("Unsupported NRD image format " + format);
                images[i] = new StorageImage(gpu, Math.ceilDiv(width, scale), Math.ceilDiv(height, scale), format,
                        VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
            }
            int bytes = MAX_PASSES * aligned(maxConstantSize);
            constants = gpu.buffer(bytes, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | Gpu.COPY);
            uploads = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
            var sizes = VkDescriptorPoolSize.calloc(4, s);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(2);
            sizes.get(1).type(UNIFORM).descriptorCount(1);
            sizes.get(2).type(STORAGE).descriptorCount(768);
            sizes.get(3).type(SAMPLED).descriptorCount(2048);
            var out = s.callocLong(1);
            Gpu.check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(s).sType$Default()
                    .maxSets(MAX_PASSES * 2 + 2).pPoolSizes(sizes), null, out), "NRD descriptor pool");
            pool = out.get(0);
            createUniforms(s, sampler, cb);
            int[] io = new int[FORMATS.length];
            for (int i=0; i<io.length; ++i) io[i] = i | Integer.MIN_VALUE;
            ioLayout = imageLayout(io, 0, 0);
            ioSet = bindImages(ioLayout, io, 0, 0);
            ioPipelineLayout = pipelineLayout(mainLayout, ioLayout);
            prepare = gpu.pipeline(ioPipelineLayout, "nrd_prepare");
            finish = gpu.pipeline(ioPipelineLayout, "nrd_finish");
        } catch (Throwable failure) {
            close();
            throw failure;
        }
    }

    String name() { return mode == RELAX ? "NRD RELAX" : "NRD REBLUR"; }
    private int aligned(int n) { return Math.ceilDiv(n, alignment) * alignment; }

    private long setLayout(VkDescriptorSetLayoutBinding.Buffer entries) {
        try (var s = MemoryStack.stackPush()) {
            var out = s.callocLong(1);
            Gpu.check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default()
                    .pBindings(entries), null, out), "NRD set layout");
            return out.get(0);
        }
    }

    private long allocate(long layout) {
        try (var s = MemoryStack.stackPush()) {
            var out = s.callocLong(1);
            Gpu.check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(s).sType$Default()
                    .descriptorPool(pool).pSetLayouts(s.longs(layout)), out), "NRD descriptors");
            return out.get(0);
        }
    }

    private long pipelineLayout(long first, long second) {
        try (var s = MemoryStack.stackPush()) {
            var out = s.callocLong(1);
            Gpu.check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(s).sType$Default()
                    .pSetLayouts(s.longs(first, second)), null, out), "NRD pipeline layout");
            return out.get(0);
        }
    }

    private void createUniforms(MemoryStack s, int base, int cb) {
        var entries = VkDescriptorSetLayoutBinding.calloc(3, s);
        var out = s.callocLong(1);
        for (int i = 0; i < 2; i++) {
            int filter = i == 0 ? VK_FILTER_NEAREST : VK_FILTER_LINEAR;
            var info = VkSamplerCreateInfo.calloc(s).sType$Default().minFilter(filter).magFilter(filter)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            Gpu.check(vkCreateSampler(device, info, null, out), "NRD clamp sampler");
            samplers[i] = out.get(0);
            entries.get(i).binding(base+i).descriptorType(VK_DESCRIPTOR_TYPE_SAMPLER)
                    .descriptorCount(1).stageFlags(COMPUTE).pImmutableSamplers(s.longs(samplers[i]));
        }
        entries.get(2).binding(cb).descriptorType(UNIFORM).descriptorCount(1).stageFlags(COMPUTE);
        uniformsLayout = setLayout(entries);
        uniformSet = allocate(uniformsLayout);
        var bi = VkDescriptorBufferInfo.calloc(1, s).buffer(constants.handle).range(maxConstantSize);
        var write = VkWriteDescriptorSet.calloc(1, s).sType$Default().dstSet(uniformSet).dstBinding(cb)
                .descriptorType(UNIFORM).pBufferInfo(bi).descriptorCount(1);
        vkUpdateDescriptorSets(device, write, null);
    }

    private long imageLayout(int[] refs, int srv, int uav) {
        try (var s = MemoryStack.stackPush()) {
            var entries = VkDescriptorSetLayoutBinding.calloc(refs.length, s);
            for (int i = 0; i < refs.length; i++) {
                boolean write = refs[i] < 0;
                entries.get(i).binding(write ? uav++ : srv++).descriptorType(write ? STORAGE : SAMPLED)
                        .descriptorCount(1).stageFlags(COMPUTE);
            }
            return setLayout(entries);
        }
    }

    private long bindImages(long layout, int[] refs, int srv, int uav) {
        try (var s = MemoryStack.stackPush()) {
            long set = allocate(layout);
            var writes = VkWriteDescriptorSet.calloc(refs.length, s);
            for (int i = 0; i < refs.length; i++) {
                boolean write = refs[i] < 0;
                var image = images[refs[i] & Integer.MAX_VALUE];
                var info = VkDescriptorImageInfo.calloc(1, s).imageView(image.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                writes.get(i).sType$Default().dstSet(set).dstBinding(write ? uav++ : srv++)
                        .descriptorType(write ? STORAGE : SAMPLED).pImageInfo(info).descriptorCount(1);
            }
            vkUpdateDescriptorSets(device, writes, null);
            return set;
        }
    }

    private final class Program implements AutoCloseable {
        long resources, layout, pipeline;

        Program(int id, int[] refs) {
            try {
                resources = imageLayout(refs, textureBase, storageBase);
                layout = pipelineLayout(resources, uniformsLayout);
                var code = shader(handle, id);
                if (code == null) throw new IllegalStateException("Missing NRD SPIR-V");
                pipeline = Gpu.pipeline(device, Pipelines.cache(device), layout, name() + " " + id, code);
            } catch (Throwable t) {
                close();
                throw t;
            }
        }

        @Override public void close() {
            if (pipeline != 0) vkDestroyPipeline(device, pipeline, null);
            if (layout != 0) vkDestroyPipelineLayout(device, layout, null);
            if (resources != 0) vkDestroyDescriptorSetLayout(device, resources, null);
        }
    }

    private record Binding(Program program, int[] refs, long set) {
        boolean matches(ByteBuffer src, int length) {
            if (refs.length != length) return false;
            for (int i=0; i<length; ++i)
                if (refs[i] != src.getInt(src.position()+4*i)) return false;
            return true;
        }
    }

    // Immutable sets for the two ping-pong permutations, repeated A-trous
    // iterations and first-frame clears can safely outlive in-flight frames.
    private Binding binding(int id, int length) {
        var program = programs[id];
        if (program != null) {
            for (int i=0; i<bindings.size(); i++) {
                var b = bindings.get(i);
                if (b.program == program && b.matches(plan, length)) {
                    plan.position(plan.position()+length*4);
                    return b;
                }
            }
        }
        int[] refs = new int[length];
        for (int i=0; i<length; ++i) refs[i] = plan.getInt();
        if (program == null) programs[id] = program = new Program(id, refs);
        var b = new Binding(program, refs, bindImages(program.resources, refs, textureBase, storageBase));
        bindings.add(b);
        return b;
    }

    // Build the complete plan before recording any work. A failed allocation
    // or incompatible SDK can therefore fall back without partial execution.
    void plan(Frame frame, boolean reset, long now) {
        var view = frame.sceneUpload.mapped;
        float dt = frame.upscalerMillis(lastTime, now);
        lastTime = frame.exportFrameMillis > 0 ? 0 : now;
        // A sudden switch can leave a long, spatially stable afterglow.
        // Compare energy, independent of camera motion and light list order.
        float power = 0;
        int lights = (int)view.getFloat(Frame.VIEW_BYTES-4);
        for (int i=0; i<lights; i++) power += view.getFloat(Frame.VIEW_BYTES+32*i+12);
        reset |= Math.abs(previousPower-power) > .35f*Math.max(previousPower,power);
        previousPower = power;
        plan.clear();
        count = dispatches(handle, view, index++, dt, reset || index==1, plan);
        if (count <= 0 || count > MAX_PASSES) throw new IllegalStateException("Invalid NRD pass count " + count);
        uploads.clear();
        for (int i=0; i<count; i++) {
            int id = plan.getInt();
            gridX[i] = plan.getInt();
            gridY[i] = plan.getInt();
            calls[i] = binding(id, plan.getInt());
            int size = plan.getInt();
            if (size > maxConstantSize || (size & 3)!=0) throw new IllegalStateException("Invalid NRD constants");
            offsets[i] = aligned(uploads.position());
            uploads.put(offsets[i], plan, plan.position(), size);
            uploads.position(offsets[i]+size);
            plan.position(plan.position()+size);
        }
        uploads.flip();
    }

    void record(VkCommandBuffer cmd, Frame frame, long mainLayout) {
        // vkCmdUpdateBuffer copies its payload at recording time. Order GPU
        // writes after the preceding frame's reads, even with several queued.
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_UNIFORM_READ_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        for (int start=0; start<uploads.limit(); start+=65536)
            vkCmdUpdateBuffer(cmd, constants.handle, start, uploads.slice(start, Math.min(65536, uploads.limit()-start)));
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_UNIFORM_READ_BIT);
        for (StorageImage image : images) image.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
        try (var s = MemoryStack.stackPush()) {
            var sets = s.longs(frame.set, ioSet);
            var pair = s.longs(0, uniformSet);
            var offset = s.ints(0);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ioPipelineLayout, 0, sets, null);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, prepare);
            vkCmdDispatch(cmd, Math.ceilDiv(width,8), Math.ceilDiv(height,8), 1);
            for (int i=0; i<count; i++) {
                Kernels.next(cmd);
                var b = calls[i];
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, b.program.layout, 0,
                        pair.put(0, b.set), offset.put(0, offsets[i]));
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, b.program.pipeline);
                vkCmdDispatch(cmd, gridX[i], gridY[i], 1);
            }
            Kernels.next(cmd);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ioPipelineLayout, 0, sets, null);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, finish);
            vkCmdDispatch(cmd, Math.ceilDiv(width,8), Math.ceilDiv(height,8), 1);
            Kernels.next(cmd);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, mainLayout, 0, s.longs(frame.set), null);
        }
        if (index == 1) Config.LOG.info("VoxLumen | {} 4.18.0 | {}x{} | {} initial dispatches",
                name(), width, height, count);
    }

    @Override public void close() {
        if (pool != 0) vkDestroyDescriptorPool(device, pool, null);
        if (programs != null) for (var p : programs) if (p != null) p.close();
        if (prepare != 0) vkDestroyPipeline(device, prepare, null);
        if (finish != 0) vkDestroyPipeline(device, finish, null);
        if (ioPipelineLayout != 0) vkDestroyPipelineLayout(device, ioPipelineLayout, null);
        if (ioLayout != 0) vkDestroyDescriptorSetLayout(device, ioLayout, null);
        if (uniformsLayout != 0) vkDestroyDescriptorSetLayout(device, uniformsLayout, null);
        for (long sampler : samplers) if (sampler != 0) vkDestroySampler(device, sampler, null);
        if (constants != null) constants.close();
        if (images != null) for (var image : images) if (image != null) image.close();
        if (handle != 0) destroy(handle);
    }
}
