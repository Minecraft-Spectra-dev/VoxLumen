package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** One descriptor set per in-flight submission. No image read from the vanilla world renderer. */
final class Kernels implements AutoCloseable {
    final Gpu gpu;
    final long descriptors, layout, sampler, trace, indirect, local, resolve, exposure, precipitation, upscale, clouds, noiseSampler;
    private final StorageImage noise;
    private Gpu.Buffer weatherMap;
    private int weatherBytes;
    private final long volumetric, atmosphere, fog, coverage, refresh, airPrimary, shore, torch, lodMesh, glareSource, glare;
    private float lastSunY=Float.NaN, lastAltitude;
    private long progressive, offlineResolve;
    private long stageDebug;
    private long autofocus, dofReduce, dofBlur, dofFinish;
    private final Gpu.Buffer emptyWater;
    private final WaterPass.Programs water;
    final LightingWork lighting;
    private final CloudHistory cloudHistory = new CloudHistory();
    private final long orbitalTrace, traceRr, indirectRr, indirectOpen, indirectOpenDense, shoreRr, indirectNative, shoreNative, airNative, traceNative;
    private boolean noiseReady;

    Kernels(Gpu gpu) {
        this.gpu = gpu;
        try (var s = MemoryStack.stackPush()) {
            descriptors = descriptorLayout(gpu.d);
            long prepared = Pipelines.takeLayout(gpu.d);
            layout = prepared != VK_NULL_HANDLE ? prepared : pipelineLayout(gpu.d, descriptors);
            var out = s.callocLong(1);
            var si = VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_LINEAR)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR).minLod(0).maxLod(8)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_REPEAT).addressModeV(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_REPEAT);
            Gpu.check(vkCreateSampler(gpu.d, si, null, out), "scene sampler");
            sampler = out.get(0);
            si.magFilter(VK_FILTER_LINEAR).maxLod(0);
            Gpu.check(vkCreateSampler(gpu.d, si, null, out), "cloud noise sampler");
            noiseSampler = out.get(0);
        }
        noise = new StorageImage(gpu, CloudNoise.SIZE, CloudNoise.SIZE, CloudNoise.SIZE, VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        clouds = gpu.pipeline(layout, "clouds");
        trace = gpu.pipeline(layout, "trace");
        indirect = gpu.pipeline(layout, "indirect");
        local = gpu.pipeline(layout, "local");
        resolve = gpu.pipeline(layout, "resolve");
        exposure = gpu.pipeline(layout, "exposure");
        precipitation = gpu.pipeline(layout, "precipitation");
        upscale = gpu.pipeline(layout, "upscale");
        volumetric = gpu.pipeline(layout, "volumetric");
        atmosphere = gpu.pipeline(layout, "atmosphere");
        glareSource = gpu.pipeline(layout, "glare_source");
        glare = gpu.pipeline(layout, "glare");
        fog = gpu.pipeline(layout, "fog");
        emptyWater = gpu.buffer(16, Gpu.STORAGE);
        water = new WaterPass.Programs(gpu, layout);
        lighting = new LightingWork(gpu, layout);
        coverage = gpu.pipeline(layout, "coverage");
        refresh = gpu.pipeline(layout, "refresh");
        orbitalTrace = gpu.pipeline(layout, "trace_orbit");
        long specialized;
        try {
            specialized = gpu.pipeline(layout, "trace_rr");
        } catch (RuntimeException ex) {
            Config.LOG.warn("RR optical pipeline unavailable, using the general tracer", ex);
            specialized = 0;
        }
        traceRr = specialized;
        airPrimary = gpu.pipeline(layout, "air_primary");
        shore = gpu.pipeline(layout, "shore");
        torch = gpu.pipeline(layout, "torch");
        lodMesh = gpu.pipeline(layout, "lod_mesh");
        indirectRr = gpu.pipeline(layout, "indirect_rr");
        try {
            specialized = gpu.pipeline(layout, "indirect_open");
        } catch (RuntimeException ex) {
            Config.LOG.warn("Open-sky RR pipeline unavailable, using the regular RR shader", ex);
            specialized = 0;
        }
        indirectOpen = specialized;
        try {
            specialized = indirectOpen == 0 ? 0 : gpu.pipeline(layout, "indirect_open_dense");
        } catch (RuntimeException ex) {
            Config.LOG.warn("Opaque shadow pretest unavailable, using ordinary open-sky RR", ex);
            specialized = 0;
        }
        indirectOpenDense = specialized;
        shoreRr = gpu.pipeline(layout, "shore_rr");
        indirectNative = gpu.pipeline(layout, "indirect_native");
        shoreNative = gpu.pipeline(layout, "shore_native");
        airNative = gpu.pipeline(layout, "air_primary_native");
        traceNative = gpu.pipeline(layout, "trace_native");
    }

    static long descriptorLayout(VkDevice d) {
        try (var s = MemoryStack.stackPush()) {
            var bindings = VkDescriptorSetLayoutBinding.calloc(RayLayout.bindings(), s);
            for (int i = 0; i < RayLayout.bindings(); i++) bindings.get(i).binding(i).descriptorType(RayLayout.type(i))
                    .descriptorCount(RayLayout.count(i)).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            var di = VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings);
            var out = s.callocLong(1);
            Gpu.check(vkCreateDescriptorSetLayout(d, di, null, out), "descriptor layout");
            return out.get(0);
        }
    }

    static long pipelineLayout(VkDevice d, long descriptors) {
        try (var s = MemoryStack.stackPush()) {
            var push = VkPushConstantRange.calloc(1, s).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
            var li = VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(descriptors)).pPushConstantRanges(push);
            var out = s.callocLong(1);
            Gpu.check(vkCreatePipelineLayout(d, li, null, out), "pipeline layout");
            return out.get(0);
        }
    }

    private void initializeNoise(VkCommandBuffer cmd) {
        if (noiseReady) return;
        var staging = gpu.upload(CloudNoise.BYTES, Gpu.UPLOAD);
        CloudNoise.fill(staging.mapped);
        try (var s = MemoryStack.stackPush()) {
            noise.transition(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            var region = VkBufferImageCopy.calloc(1, s);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(CloudNoise.SIZE, CloudNoise.SIZE, CloudNoise.SIZE);
            vkCmdCopyBufferToImage(cmd, staging.handle, noise.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            noise.transition(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        gpu.later(staging::close);
        noiseReady = true;
    }

    /** Native display and frame-generation guides share a single pass. */
    private final class NativeGuides implements AutoCloseable {
        final StorageImage depth, motion;
        final long descLayout, pool, set, pipeLayout, finish;

        NativeGuides(int w, int h) {
            try (var s = MemoryStack.stackPush()) {
                int usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
                        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
                depth = new StorageImage(gpu, w, h, VK_FORMAT_R32_SFLOAT, usage);
                motion = new StorageImage(gpu, w, h, VK_FORMAT_R16G16_SFLOAT, usage);
                var bindings = VkDescriptorSetLayoutBinding.calloc(2, s);
                for (int i = 0; i < 2; i++) {
                    bindings.get(i).binding(i + 1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                }
                var out = s.callocLong(1);
                Gpu.check(vkCreateDescriptorSetLayout(gpu.d, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default()
                        .pBindings(bindings), null, out), "guide bindings");
                descLayout = out.get(0);
                var sizes = VkDescriptorPoolSize.calloc(1, s).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(2);
                Gpu.check(vkCreateDescriptorPool(gpu.d, VkDescriptorPoolCreateInfo.calloc(s).sType$Default()
                        .maxSets(1).pPoolSizes(sizes), null, out), "guide pool");
                pool = out.get(0);
                Gpu.check(vkAllocateDescriptorSets(gpu.d, VkDescriptorSetAllocateInfo.calloc(s).sType$Default()
                        .descriptorPool(pool).pSetLayouts(s.longs(descLayout)), out), "guide set");
                set = out.get(0);
                StorageImage[] imgs = {depth, motion};
                var writes = VkWriteDescriptorSet.calloc(2, s);
                for (int i = 0; i < 2; i++) {
                    var info = VkDescriptorImageInfo.calloc(1, s).imageView(imgs[i].view)
                            .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(i).sType$Default().dstSet(set).dstBinding(i + 1)
                            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(info).descriptorCount(1);
                }
                vkUpdateDescriptorSets(gpu.d, writes, null);
                Gpu.check(vkCreatePipelineLayout(gpu.d, VkPipelineLayoutCreateInfo.calloc(s).sType$Default()
                        .pSetLayouts(s.longs(descriptors, descLayout)), null, out), "guide layout");
                pipeLayout = out.get(0);
                finish = gpu.pipeline(pipeLayout, "native_finish");
            } catch (Throwable failure) {
                close();
                throw failure;
            }
        }

        void record(VkCommandBuffer cmd, Frame frame, int w, int h) {
            try (var s = MemoryStack.stackPush()) {
                depth.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
                motion.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0,
                        s.longs(frame.set, set), null);
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, finish);
                vkCmdDispatch(cmd, (w + 7) / 8, (h + 7) / 8, 1);
                depth.transition(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                motion.transition(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
        }

        @Override
        public void close() {
            if (finish != 0) vkDestroyPipeline(gpu.d, finish, null);
            if (pipeLayout != 0) vkDestroyPipelineLayout(gpu.d, pipeLayout, null);
            if (pool != 0) vkDestroyDescriptorPool(gpu.d, pool, null);
            if (descLayout != 0) vkDestroyDescriptorSetLayout(gpu.d, descLayout, null);
            if (depth != null) depth.close();
            if (motion != null) motion.close();
        }
    }

    final class Images implements AutoCloseable {
        final Gpu.Buffer samples, historyA, historyB, guides;
        final StorageImage output;
        private Gpu.Buffer pathNormals;
        Gpu.Buffer means;
        private ProgressiveHistory integration;
        private boolean allocationFailed;
        private final int glareBytes, layerBytes;
        final int width, height, pixelBytes, exposureOffset, queueOffset, shoreOffset;
        private long lastExposureNanos, lastFocusNanos;
        private boolean lensAllocationFailed;
        private int lastExposureMode;
        int strikeSignature;
        final RenderSize input;
        final Upscaler.Backend requestedBackend;
        final DlssPreset dlssPreset;
        final FsrVersion fsrVersion;
        final Reconstruction request;
        final long libraryGeneration;
        Upscaler upscaler;
        private NativeGuides nativeGuides;
        private StageDebug debug;
        boolean debugChinese;
        private boolean debugFailed;
        private Nrd nrd;
        final DirectReservoirs direct;
        final IndirectReservoirs gi;
        private int failedDenoiser, activeDenoiser = -1;

        int denoiser() { return activeDenoiser; }

        private void planDebug(boolean enabled) {
            if (!enabled) {
                if (debug != null) gpu.later(debug::close);
                debug = null;
                debugFailed = false;
            } else if (!debugFailed && (debug == null || debug.chinese != debugChinese)) {
                try {
                    if (stageDebug == 0) stageDebug = gpu.pipeline(layout, "stage_debug");
                    if (debug == null) debug = new StageDebug(gpu, width, height, input, debugChinese);
                    else debug.updateLabels(gpu, debugChinese);
                } catch (RuntimeException | LinkageError ex) {
                    if (debug != null) gpu.later(debug::close);
                    debug = null;
                    debugFailed = true;
                    Config.LOG.warn("Render stage view unavailable, keeping the full image", ex);
                }
            }
        }

        String denoiserName() {
            if (isRayReconstruction()) return "DLSS-RR";
            if (means != null) return "Offline rendering";
            if (nrd != null) return nrd.name();
            return switch (activeDenoiser) {
                case 0 -> "Off";
                case 1 -> "Standard";
                default -> failedDenoiser == 0 ? "Strong" : "Strong (NRD unavailable)";
            };
        }

        private void retireNrd() {
            if (nrd != null) gpu.later(nrd::close);
            nrd = null;
        }

        private void planDenoiser(Frame frame, boolean bounce, boolean reset, long now) {
            var view = frame.sceneUpload.mapped;
            int flags = view.getInt(Frame.FLAGS_OFFSET);
            int requested = flags & 255;
            int mode = requested;
            if (requested != failedDenoiser) failedDenoiser = 0;
            if (mode >= Nrd.REBLUR && (!bounce || isRayReconstruction() ||
                    (view.getInt(Frame.EFFECTS) & Frame.PROGRESSIVE) != 0 || failedDenoiser != 0)) mode = 2;
            if (nrd != null && mode != nrd.mode) retireNrd();
            if (mode >= Nrd.REBLUR) {
                try {
                    if (nrd == null) nrd = new Nrd(gpu, descriptors, input, mode);
                    nrd.plan(frame, reset || view.getFloat(108) == 0 ||
                            view.getInt(Lightning.SIGNATURE) != strikeSignature, now);
                } catch (java.io.IOException | RuntimeException | LinkageError failure) {
                    retireNrd();
                    failedDenoiser = requested;
                    mode = 2;
                    Config.LOG.warn("NRD mode {} unavailable, using strong denoising", requested, failure);
                }
            }
            // uploadScene records a copy from this frame's coherent staging buffer.
            // Its bytes remain CPU-owned until submission, including a failed plan.
            if (mode != requested) view.putInt(Frame.FLAGS_OFFSET, (flags & ~255) | mode);
            if (activeDenoiser >= Nrd.REBLUR && mode < Nrd.REBLUR) view.putFloat(108, 0);
            activeDenoiser = mode;
        }

        Images(int w, int h, Reconstruction requested) {
            this(w, h, requested == Reconstruction.NATIVE ? Upscaler.Backend.NATIVE : Upscaler.Backend.DLSS, requested, false);
        }

        Images(int w, int h, Upscaler.Backend backend, Reconstruction requested, boolean needGuides) {
            this(w, h, backend, requested, needGuides, DlssPreset.AUTO, FsrVersion.AUTO);
        }

        Images(int w, int h, Upscaler.Backend backend, Reconstruction requested, boolean needGuides,
               DlssPreset dlssPreset, FsrVersion fsrVersion) {
            this.dlssPreset = dlssPreset;
            this.fsrVersion = fsrVersion;
            width = w;
            height = h;
            requestedBackend = backend;
            request = requested;
            libraryGeneration = RuntimeLibraries.generation();
            if (backend != Upscaler.Backend.NATIVE && request != Reconstruction.NATIVE) {
                try {
                    upscaler = switch (backend) {
                        case DLSS, DLSS_RR -> new Dlss(gpu, descriptors, backend, request, width, height, dlssPreset);
                        case FSR -> new Fsr(gpu, descriptors, request, width, height, fsrVersion);
                        case NATIVE -> null;
                    };
                } catch (java.io.IOException | RuntimeException | LinkageError e) {
                    Config.LOG.warn("{} {} unavailable, rendering at native resolution. {}",
                            backend.label, request.shortName, e.toString());
                }
            }
            input = upscaler == null ? new RenderSize(w, h) : upscaler.input();
            direct = new DirectReservoirs(gpu, input);
            gi = new IndirectReservoirs(gpu);
            if (needGuides) enableNativeGuides(true);
            long frameBytes = 16L * input.width() * input.height();
            long outBytes = 4L * w * h;
            long extra = NativeTiles.metadataBytes(input.width(), input.height());
            if (Math.max(frameBytes + 16, outBytes) > gpu.maxStorage)
                throw new IllegalArgumentException("VoxLumen: framebuffer exceeds maxStorageBufferRange");
            pixelBytes = (int) outBytes;
            // Two packed RGB planes at 1/8 scale fit inside the inactive normals buffer
            // at native resolution. Precipitation owns the leading output-sized range.
            glareBytes = 8 * Math.ceilDiv(input.width(), 8) * Math.ceilDiv(input.height(), 8);
            layerBytes = outBytes + glareBytes <= gpu.maxStorage ? pixelBytes + glareBytes : pixelBytes;
            // Per-pixel samples, exposure meter, tile metadata, indirect dispatch
            // command, work list and shore command. Devices near their SSBO limit keep the
            // original allocation and use the full-frame path instead.
            exposureOffset = (int) frameBytes;
            int meterEnd = exposureOffset + 16;
            boolean fits = meterEnd + extra <= gpu.maxStorage;
            queueOffset = fits ? meterEnd + (int) ((extra - 32) / 2) : 0;
            shoreOffset = fits ? meterEnd + (int) extra - 16 : 0;
            samples = gpu.buffer(fits ? meterEnd + (int) extra : meterEnd,
                    Gpu.STORAGE | Gpu.UPLOAD | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
            guides = gpu.buffer((int) frameBytes, Gpu.STORAGE | Gpu.UPLOAD);
            historyA = gpu.buffer((int) frameBytes, Gpu.STORAGE | Gpu.COPY | Gpu.UPLOAD);
            historyB = gpu.buffer((int) frameBytes, Gpu.STORAGE | Gpu.COPY | Gpu.UPLOAD);
            // Keep packed RGBA bytes in optimal image tiling, including SR's previous output bin.
            // The final copy is bit-preserving between the two 32-bit color formats.
            output = new StorageImage(gpu, w, h, VK_FORMAT_R32_UINT,
                    VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
        }

        void enableNativeGuides(boolean enabled) {
            if (upscaler != null) return;
            if (enabled && nativeGuides == null) {
                nativeGuides = new NativeGuides(width, height);
            } else if (!enabled && nativeGuides != null) {
                gpu.later(nativeGuides::close);
                nativeGuides = null;
            }
        }

        Gpu.Buffer scratch(boolean bounce, boolean wet, Gpu.Buffer previousHistory) {
            // Indirect lighting finishes before precipitation starts. Reuse its normals
            // for the output-resolution weather layer, never the live RR input samples.
            // Without bounces or with RR, the old history is also scratch after resolve.
            if ((!bounce || isRayReconstruction()) && (!wet || previousHistory.bytes >= layerBytes)) {
                return previousHistory;
            }
            return normals();
        }

        private Gpu.Buffer normals() { return normals(0); }

        private Gpu.Buffer normals(int minimum) {
            if (pathNormals == null || pathNormals.bytes < minimum) {
                var old = pathNormals;
                pathNormals = gpu.buffer(Math.max(minimum, Math.max(exposureOffset, layerBytes)), Gpu.STORAGE | Gpu.COPY);
                if (old != null) gpu.later(old::close);
            }
            return pathNormals;
        }

        // Match the planes in dof.glsl. The weather and glare planes must survive until display.
        private long lensBytes(boolean wet) {
            return (wet ? (long)pixelBytes : 0) + glareBytes + 2L*pixelBytes
                    + 24L*Math.ceilDiv(width,2)*Math.ceilDiv(height,2)
                    + (height>=792 ? 8L*Math.ceilDiv(width,4)*Math.ceilDiv(height,4) : 0)
                    + 4L*Math.ceilDiv(width,16)*Math.ceilDiv(height,16);
        }

        private Gpu.Buffer lensScratch(Gpu.Buffer scratch, boolean wet, boolean enabled) {
            if (!enabled) {
                lensAllocationFailed = false;
                return scratch;
            }
            long bytes = lensBytes(wet);
            if (scratch.bytes >= bytes || lensAllocationFailed) return scratch;
            try {
                if (bytes > gpu.maxStorage) throw new IllegalArgumentException("Lens buffer exceeds maxStorageBufferRange");
                return normals((int)bytes);
            } catch (RuntimeException ex) {
                // Both CPU and shader check the actual descriptor range before using it.
                lensAllocationFailed = true;
                Config.LOG.warn("Depth of field unavailable at {}x{}, keeping sharp output",width,height,ex);
                return scratch;
            }
        }

        private void focus(VkCommandBuffer cmd, boolean auto, boolean reset, long now) {
            if (!auto) {
                lastFocusNanos = 0;
                return;
            }
            if (autofocus == 0) autofocus = gpu.pipeline(layout, "autofocus");
            float seconds = reset || lastFocusNanos == 0 ? -1f : Math.clamp((now-lastFocusNanos)*1e-9f,0f,.5f);
            lastFocusNanos = now;
            try (var s = MemoryStack.stackPush()) {
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.floats(seconds));
            }
            dispatch(cmd, autofocus, 8, 8);
            next(cmd);
        }

        private void defocus(VkCommandBuffer cmd, Frame frame) {
            if (dofReduce == 0) dofReduce = gpu.pipeline(layout, "dof_reduce");
            if (dofBlur == 0) dofBlur = gpu.pipeline(layout, "dof_blur");
            if (dofFinish == 0) dofFinish = gpu.pipeline(layout, "dof_finish");
            // The native guide and SR passes use different pipeline layouts.
            try (var s = MemoryStack.stackPush()) {
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, s.longs(frame.set), null);
            }
            next(cmd);
            dispatch(cmd, dofReduce, Math.ceilDiv(width,2), Math.ceilDiv(height,2));
            next(cmd);
            dispatch(cmd, dofBlur, Math.ceilDiv(width,2), Math.ceilDiv(height,2));
            next(cmd);
            dispatch(cmd, dofFinish, width, height);
        }

        // Only the optional integration path pays for FP32 history and its pipeline.
        // A buffer device address keeps the real-time descriptor limits unchanged.
        private Gpu.Buffer enableProgressive(int effects, boolean bounce, Gpu.Buffer scratch, Gpu.Buffer previous) {
            boolean enabled = (effects & Frame.PROGRESSIVE) != 0;
            boolean offline = (effects & Frame.FROZEN) != 0;
            // RR normally overwrites the previous history with path normals.
            // The integrator needs its depth and geometry until after resolve.
            boolean separate = bounce && scratch == previous;
            if (!enabled) {
                if (means == null && !allocationFailed) return scratch;
                if (means != null) gpu.later(means::close);
                means = null;
                integration = null;
                allocationFailed = false;
            } else if (!allocationFailed) {
                try {
                    if (progressive == 0) progressive = gpu.pipeline(layout, "progressive");
                    if (offline && offlineResolve == 0) offlineResolve = gpu.pipeline(layout, "offline_resolve");
                    if (separate) normals();
                    // Offline film appends one FP32 luminance moment after the RGBA mean plane.
                    int bytes = offline ? Math.addExact(exposureOffset, exposureOffset / 4) : exposureOffset;
                    if (means == null || means.bytes != bytes) {
                        var old = means;
                        means = gpu.buffer(bytes, Gpu.STORAGE | Gpu.UPLOAD);
                        if (old != null) gpu.later(old::close);
                        integration = new ProgressiveHistory();
                    }
                    return separate ? pathNormals : scratch;
                } catch (RuntimeException | LinkageError ex) {
                    if (means != null) gpu.later(means::close);
                    means = null;
                    integration = null;
                    allocationFailed = true;
                    Config.LOG.warn("Progressive rendering unavailable, using real-time lighting at the same resolution", ex);
                }
            }
            if (pathNormals != null && pathNormals != scratch) {
                gpu.later(pathNormals::close);
                pathNormals = null;
            }
            return scratch;
        }

        private void accumulate(VkCommandBuffer cmd, Frame frame, boolean reset) {
            var view = frame.sceneUpload.mapped;
            // A frozen flash, moving actor or held light belongs to every sample of this still.
            boolean clear = (view.getInt(Frame.EFFECTS) & Frame.FROZEN) != 0
                    ? reset : integration.restart(view, frame.sceneRevision, reset);
            try (var s = MemoryStack.stackPush()) {
                long p = means.address;
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                        s.ints((int) p, (int) (p >>> 32), clear ? 1 : 0));
            }
            dispatch(cmd, progressive, input.width(), input.height());
            next(cmd);
            if (frame.finishOffline) {
                // Both real-time history planes are free. Even pass count returns to binding 6.
                try (var s = MemoryStack.stackPush()) {
                    var pass = s.ints(0);
                    for (int level = 0; level < 4; level++) {
                        vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pass.put(0, level));
                        dispatch(cmd, offlineResolve, input.width(), input.height());
                        next(cmd);
                    }
                }
                resetExposure();
            }
        }

        void resetExposure() { lastExposureMode = 0; }

        private void meter(VkCommandBuffer cmd, int mode, long now) {
            if (mode == 0) {
                resetExposure();
                return;
            }
            // Camera motion can invalidate reprojection without invalidating the meter.
            float seconds = lastExposureMode == mode ? Math.clamp((now - lastExposureNanos) * 1e-9f, 0f, .25f) : -1f;
            lastExposureNanos = now;
            lastExposureMode = mode;
            try (var s = MemoryStack.stackPush()) {
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.floats(seconds));
            }
            dispatch(cmd, exposure, 8, 8);
            next(cmd);
        }

        Reconstruction jitterMode() {
            return upscaler != null && upscaler.available() ? request : Reconstruction.NATIVE;
        }

        int jitterPhases() {
            return upscaler != null && upscaler.available() ? upscaler.jitterPhases() : 1;
        }

        boolean isUpscaling() {
            return upscaler != null && upscaler.available();
        }

        boolean isRayReconstruction() {
            return upscaler != null && upscaler.available() && upscaler.isRayReconstruction();
        }

        StorageImage depthImage() {
            return upscaler != null ? upscaler.depthImage() : (nativeGuides != null ? nativeGuides.depth : null);
        }

        StorageImage motionImage() {
            return upscaler != null ? upscaler.motionImage() : (nativeGuides != null ? nativeGuides.motion : null);
        }

        String mode() {
            if (requestedBackend == Upscaler.Backend.NATIVE || request == Reconstruction.NATIVE) return "Native";
            if (upscaler == null) return "Native (" + requestedBackend.label + " unavailable)";
            return upscaler.active() ? upscaler.label() : "Spatial fallback";
        }

        @Override
        public void close() {
            if (upscaler != null) upscaler.close();
            if (nrd != null) nrd.close();
            direct.close();
            gi.close();
            if (nativeGuides != null) nativeGuides.close();
            if (debug != null) debug.close();
            samples.close();
            guides.close();
            historyA.close();
            historyB.close();
            output.close();
            if (pathNormals != null) pathNormals.close();
            if (means != null) means.close();
        }
    }

    private void writeBuffer(MemoryStack s, VkWriteDescriptorSet write, Gpu.Buffer buffer) {
        var bi = VkDescriptorBufferInfo.calloc(1, s).buffer(buffer.handle).offset(0).range(buffer.bytes);
        write.pBufferInfo(bi).descriptorCount(1);
    }

    private void writeTextures(MemoryStack s, VkWriteDescriptorSet texturesWrite, VkWriteDescriptorSet samplerWrite,
                               long[] views) {
        var textures = VkDescriptorImageInfo.calloc(views.length, s);
        for (int i = 0; i < views.length; i++) textures.get(i).imageView(views[i]).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
        texturesWrite.pImageInfo(textures).descriptorCount(views.length);
        samplerWrite.pImageInfo(VkDescriptorImageInfo.calloc(1, s).sampler(sampler)).descriptorCount(1);
    }

    long classifyActors(VkCommandBuffer cmd, Frame frame, long[] views, int count) {
        try (var s = MemoryStack.stackPush()) {
            var writes = VkWriteDescriptorSet.calloc(3, s);
            for (int i = 0; i < 3; i++) writes.get(i).sType$Default().dstSet(frame.coverageSet)
                    .dstBinding(i + 2).descriptorType(RayLayout.type(i + 2));
            writeTextures(s, writes.get(0), writes.get(1), views);
            var indices = frame.actorIndices(count);
            writeBuffer(s, writes.get(2), indices);
            vkUpdateDescriptorSets(gpu.d, writes, null);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, s.longs(frame.coverageSet), null);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, coverage);
            long address = frame.dynamic.address;
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    s.ints((int) address, (int) (address >>> 32), count));
            vkCmdDispatch(cmd, (count + 63) / 64, 1, 1);
            return indices.address;
        }
    }

    void distantMesh(VkCommandBuffer cmd, Frame frame, long[] views, Gpu.Buffer vertices, int columns, int rows,
                     Gpu.Buffer detail, int faces, int levels, boolean reuse) {
        try (var s = MemoryStack.stackPush()) {
            var writes = VkWriteDescriptorSet.calloc(5, s);
            for (int i = 0; i < 5; i++) writes.get(i).sType$Default().dstSet(frame.distantSet)
                    .dstBinding(i + 1).descriptorType(RayLayout.type(i + 1));
            writeBuffer(s, writes.get(0), frame.scene);
            writeTextures(s, writes.get(1), writes.get(2), views);
            writeBuffer(s, writes.get(3), vertices);
            writeBuffer(s, writes.get(4), detail);
            vkUpdateDescriptorSets(gpu.d, writes, null);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, s.longs(frame.distantSet), null);
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.ints(columns, rows, faces, levels));
            // Keep the face prefix and coverage lookup in the push constants.
            // Padding in a partial last group can only rewrite identical faces.
            dispatch(cmd, lodMesh, columns, rows + (reuse ? 0 : Math.ceilDiv(faces, columns)));
        }
    }

    private Gpu.Buffer bind(VkCommandBuffer cmd, Frame frame, Accel.Structure tlas, long[] views, Images images,
                            boolean odd, boolean bounce, boolean wet) {
        try (var s = MemoryStack.stackPush()) {
            var writes = VkWriteDescriptorSet.calloc(RayLayout.bindings(), s);
            for (int i = 0; i < RayLayout.bindings(); i++) writes.get(i).sType$Default().dstSet(frame.set).dstBinding(i)
                    .descriptorType(RayLayout.type(i)).descriptorCount(RayLayout.count(i));
            var acceleration = VkWriteDescriptorSetAccelerationStructureKHR.calloc(s).sType$Default()
                    .pAccelerationStructures(s.longs(tlas.handle));
            writes.get(0).pNext(acceleration);
            writeBuffer(s, writes.get(1), frame.scene);
            writeTextures(s, writes.get(2), writes.get(3), views);
            writeBuffer(s, writes.get(4), images.samples);
            var previousHistory = odd ? images.historyB : images.historyA;
            writeBuffer(s, writes.get(5), previousHistory);
            // The current history slot holds ray origins only until resolve overwrites it.
            writeBuffer(s, writes.get(6), odd ? images.historyA : images.historyB);
            writes.get(7).pImageInfo(VkDescriptorImageInfo.calloc(1, s).imageView(images.output.view)
                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL)).descriptorCount(1);
            writeBuffer(s, writes.get(8), images.guides);
            writeBuffer(s, writes.get(9), weatherMap);
            writes.get(10).pImageInfo(VkDescriptorImageInfo.calloc(1, s).imageView(noise.view)
                    .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)).descriptorCount(1);
            writes.get(11).pImageInfo(VkDescriptorImageInfo.calloc(1, s).sampler(noiseSampler)).descriptorCount(1);
            writeBuffer(s, writes.get(12), frame.water == null ? emptyWater : frame.water.field());
            var scratch = images.scratch(bounce, wet, previousHistory);
            var view = frame.sceneUpload.mapped;
            int effects = view.getInt(Frame.EFFECTS);
            boolean integrate = (effects & Frame.PROGRESSIVE) != 0;
            scratch = images.enableProgressive(effects, bounce, scratch, previousHistory);
            // Without accumulation, RR never replaces path origins with raw samples in binding 6.
            if (integrate && images.means == null) view.putInt(Frame.EFFECTS, effects & ~(Frame.PROGRESSIVE | Frame.FROZEN));
            scratch = images.lensScratch(scratch, wet, view.getFloat(Frame.LENS) > 0);
            writeBuffer(s, writes.get(13), scratch);
            vkUpdateDescriptorSets(gpu.d, writes, null);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, s.longs(frame.set), null);
            return scratch;
        }
    }

    private static void dispatch(VkCommandBuffer cmd, long pipeline, int w, int h) {
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
        vkCmdDispatch(cmd, (w + 7) / 8, (h + 7) / 8, 1);
    }

    // RR uses the actual sky grid even when the camera is under a roof.
    static boolean diffuseRr(java.nio.ByteBuffer view, int flags) {
        return (flags & (View.RR_MODE_BIT | NativeTiles.TRACK | NativeTiles.REUSE)) == View.RR_MODE_BIT
                && view.getInt(Frame.MEDIUM_OFFSET) == CameraMedium.AIR.ordinal() && integratedPair(view);
    }

    // Strong filter at one sample, shared by native and ordinary SR. Only native uses the tile cache.
    static boolean diffuseNative(java.nio.ByteBuffer view, int flags) {
        return (flags & (View.RR_MODE_BIT | 0x7ff)) == (2 | (1 << 8))
                && nativePair(view);
    }

    // The primary shader has no diffuse sample loop. Keep the 2 spp
    // bounce pass on the ordinary pipeline, including optical retries.
    static boolean submergedPrimary(java.nio.ByteBuffer view, int flags) {
        int mode = flags & (View.RR_MODE_BIT | 0x7ff);
        return (mode == (2 | (1 << 8)) || mode == (2 | (2 << 8))) && nativePair(view);
    }

    private static boolean nativePair(java.nio.ByteBuffer view) {
        return (view.getInt(Frame.EFFECTS) & (Frame.RESTIR_GI | Frame.NO_ADAPTIVE |
                    DistantTerrain.ENABLED | DistantTerrain.RAY_MESH | DistantTerrain.OPAQUE)) == 0
                && view.getInt(Frame.HEIGHTS + 12) == 0 && view.getInt(Frame.DISTANT + 12) == 0
                && view.getFloat(SkyOcclusion.INDEX) == 0 && integratedPair(view);
    }

    private static boolean integratedPair(java.nio.ByteBuffer view) {
        if (view.getInt(Frame.PATH_DEPTH_OFFSET) != 2 || (view.getInt(Frame.EFFECTS) & Frame.PROGRESSIVE) != 0)
            return false;
        for (int i = Frame.MATERIALS; i < Frame.LIGHT_GRID; i += Long.BYTES)
            if (view.getLong(i) != 0) return false;
        return true;
    }

    static boolean opticalRr(boolean integratedRr, boolean orbital, int effects) {
        return integratedRr && !orbital && (effects & (DistantTerrain.ENABLED | DistantTerrain.RAY_MESH)) == 0;
    }

    // The shader specializes the existing filter, sample count and shadow
    // budget. Neither camera height nor biome identifies an open sky. Check
    // the actual occlusion and far terrain inputs on every frame.
    static boolean openDiffuseRr(java.nio.ByteBuffer view, int flags, boolean integratedRr) {
        float radius = view.getFloat(Frame.SHADOW_OFFSET);
        return opticalRr(integratedRr, view.getFloat(Frame.ORBIT + 12) != 0, view.getInt(Frame.EFFECTS))
                && (flags & 0x7ff) == (2 << 8 | 2) && radius >= 0 && radius <= View.LOW_SUN_RADIUS
                && view.getFloat(SkyOcclusion.INDEX) == 0 && view.getInt(Frame.HEIGHTS + 12) == 0;
    }

    // Two traversals only pay off near dense emitters. Leave sparse views
    // and frames without a dedicated shadow index on the original pipeline.
    static boolean pretestOpaque(java.nio.ByteBuffer view) {
        return view.getLong(Frame.SHADOWS) != 0 && view.getInt(Frame.LIGHT_GRID) != 0 &&
                LightGrid.eyeCount(view) >= 24;
    }

    private void paths(VkCommandBuffer cmd, long pipeline, Images images, boolean queued) {
        if (!queued) {
            dispatch(cmd, pipeline, images.input.width(), images.input.height());
        } else {
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdDispatchIndirect(cmd, images.samples.handle, images.queueOffset);
        }
    }

    static void next(VkCommandBuffer cmd) {
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    }

    static void queueReady(VkCommandBuffer cmd) {
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    }

    void record(VkCommandBuffer cmd, Frame frame, Accel.Structure tlas, long[] views, Images images,
                RenderSize size, boolean odd, long target, float jx, float jy, boolean reset, long now) {
        View fallbackView = new View(net.minecraft.world.phys.Vec3.ZERO,
                new org.joml.Vector3f(1, 0, 0), new org.joml.Vector3f(0, 1, 0), new org.joml.Vector3f(0, 0, -1),
                1.2f, .675f, jx, jy, size, CameraMedium.AIR, 0f);
        record(cmd, frame, tlas, views, images, size, odd, target, fallbackView, reset, now);
    }

    void record(VkCommandBuffer cmd, Frame frame, Accel.Structure tlas, long[] views, Images images,
                RenderSize size, boolean odd, long target, View viewState, boolean reset) {
        record(cmd, frame, tlas, views, images, size, odd, target, viewState, reset, System.nanoTime());
    }

    void record(VkCommandBuffer cmd, Frame frame, Accel.Structure tlas, long[] views, Images images,
                RenderSize size, boolean odd, long target, View viewState, boolean reset, long now) {
        var view = frame.sceneUpload.mapped;
        initializeNoise(cmd);
        images.output.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
        int bytes = Volumetrics.bytes(view);
        // Keep the history invalidation boundary separate from spare space.
        boolean refreshSky = reset || bytes > weatherBytes;
        if (refreshSky) {
            int capacity = Volumetrics.capacity(view, gpu.maxStorage);
            if (weatherMap == null || weatherMap.bytes < capacity || (reset && weatherMap.bytes > capacity)) {
                var old = weatherMap;
                weatherMap = gpu.buffer(capacity, Gpu.STORAGE);
                if (old != null) gpu.later(old::close);
            }
            weatherBytes = bytes;
        }
        boolean bounce = view.getInt(Frame.PATH_DEPTH_OFFSET) > 1;
        images.planDebug((view.getInt(Frame.EFFECTS) & Frame.STAGE_DEBUG) != 0);
        images.planDenoiser(frame, bounce, reset, now);
        images.direct.plan(view, reset);
        int radius = (int) view.getFloat(Frame.WEATHER_OFFSET + 12);
        var scratch = bind(cmd, frame, tlas, views, images, odd, bounce, radius > 0);
        // Sky view is parameterized relative to the sun. Camera rotation and
        // solar azimuth are free, and the table is independent of cloud cover.
        float sunY=view.getFloat(Frame.SUN_OFFSET+4), altitude=view.getFloat(Frame.VIEW_BYTES-56);
        if (refreshSky) lastSunY=Float.NaN;
        if (view.getFloat(Frame.SKY_OFFSET+12) >= .5f &&
                (reset || sunY!=lastSunY || Math.abs(altitude-lastAltitude)>1)) {
            dispatch(cmd, atmosphere, Volumetrics.SKY_WIDTH, Volumetrics.SKY_HEIGHT);
            next(cmd);
            lastSunY=sunY;
            lastAltitude=altitude;
        }
        frame.mark(cmd, FrameStats.Stage.SKY);
        int stride = cloudHistory.stride(view, refreshSky);
        int focusWidth = cloudHistory.focusUpdate(view, stride);
        if (stride > 0 || focusWidth > 0) {
            int side = (int) view.getFloat(CloudHistory.SIDE);
            try (var s = MemoryStack.stackPush()) {
                if (stride > 0) {
                    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.ints(0));
                    dispatch(cmd, clouds, side / stride, side / stride * CloudHistory.hemispheres(view));
                }
                if (focusWidth > 0) {
                    int offset = view.getInt(Volumetrics.GRID + 12) - focusWidth * (side / 2);
                    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.ints(offset));
                    dispatch(cmd, clouds, focusWidth, side / 2);
                }
            }
            next(cmd);
        }
        frame.mark(cmd, FrameStats.Stage.CLOUDS);
        if (frame.water != null && frame.replaySource == null) frame.water.record(cmd, water, layout);
        frame.mark(cmd, FrameStats.Stage.WAVES);
        int flags = view.getInt(Frame.FLAGS_OFFSET);
        boolean integratedRr = diffuseRr(view, flags);
        boolean integratedNative = diffuseNative(view, flags);
        boolean open = indirectOpen != 0 && openDiffuseRr(view, flags, integratedRr);
        long selected = open ? indirectOpen : integratedRr ? indirectRr : integratedNative ? indirectNative : indirect;
        if (open && indirectOpenDense != 0 && pretestOpaque(view)) selected = indirectOpenDense;
        long indirectProgram = images.gi.program(layout, view, selected);
        // A failed lazy compilation must also use ordinary primary flags and temporal filtering.
        int effects = view.getInt(Frame.EFFECTS);
        if ((effects & Frame.RESTIR_GI) != 0 && !images.gi.active) view.putInt(Frame.EFFECTS, effects & ~Frame.RESTIR_GI);
        int reflectionCapacity = lighting.prepare(cmd, frame, viewState);
        // The layered path depends on a successful shadow table allocation.
        int primary = LightingWork.primaryFlags(view, flags, frame.visibility.broad);
        boolean layeredWater = primary != flags;
        if (layeredWater) {
            flags = primary;
            view.putInt(Frame.FLAGS_OFFSET, flags);
        }
        int banks = view.getInt(Frame.FOG_GRID);
        if (banks > 0) dispatch(cmd, fog, banks, view.getInt(Frame.FOG_GRID+4));
        if (view.getInt(Volumetrics.GRID) > 0) {
            int columns = view.getInt(Volumetrics.GRID);
            if ((flags & NativeTiles.REUSE) != 0) columns = Math.ceilDiv(columns, 2);
            dispatch(cmd, volumetric, columns, view.getInt(Volumetrics.GRID + 4));
        }
        if (banks > 0 || view.getInt(Volumetrics.GRID) > 0) next(cmd);
        frame.mark(cmd, FrameStats.Stage.VOLUME);
        boolean orbital = view.getFloat(Frame.ORBIT + 12) != 0;
        boolean split = (flags & NativeTiles.AIR_PRIMARY) != 0;
        if (split || (flags & (NativeTiles.SEED | NativeTiles.REUSE)) != 0) {
            try (var s = MemoryStack.stackPush()) {
                if (split || (flags & NativeTiles.REUSE) != 0) {
                    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.ints(0, 0, 0, 2));
                    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, refresh);
                    vkCmdDispatch(cmd, 1, 1, 1);
                    next(cmd);
                }
                if ((flags & NativeTiles.REUSE) != 0 && frame.worldQuads > 0) {
                    long address = frame.dynamic.address;
                    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                            s.ints((int) address, (int) (address >>> 32), frame.worldQuads, 0));
                    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, refresh);
                    vkCmdDispatch(cmd, Math.ceilDiv(frame.worldQuads, 4), 1, 1);
                    next(cmd);
                }
                if (split) {
                    boolean submerged = view.getInt(Frame.MEDIUM_OFFSET) == CameraMedium.WATER.ordinal();
                    dispatch(cmd, integratedNative || submerged ? airNative : airPrimary, size.width(), size.height());
                } else {
                    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.ints(0, 0, frame.skyPeriod, 1));
                    dispatch(cmd, refresh, Math.ceilDiv(size.width(), 8), Math.ceilDiv(size.height(), 8));
                }
                queueReady(cmd);
            }
        }
        // Only the complex primary rays consume this queue. After a split,
        // indirect lighting still runs on every pixel, including fast hits.
        boolean reuse = (flags & NativeTiles.REUSE) != 0;
        if ((flags & NativeTiles.SHORE) != 0) {
            if ((flags & NativeTiles.TRACK) == 0) {
                // Only unresolved SR tiles continue to the full optical pass.
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, split && integratedRr ? lighting.shoreProgram(shoreRr) : integratedNative ? shoreNative : shore);
                vkCmdDispatchIndirect(cmd, images.samples.handle, images.shoreOffset);
                queueReady(cmd);
            } else {
                paths(cmd, integratedNative ? shoreNative : shore, images, true);
                next(cmd);
            }
        }
        boolean fastOptics = traceRr != 0 && opticalRr(integratedRr, orbital, effects);
        boolean layered = lighting.layers.prepare(fastOptics && !split && !reuse && layeredWater,
                reflectionCapacity);
        lighting.beginReflections(cmd, reflectionCapacity, frame.visibility);
        if (layered) lighting.layers.trace(cmd, size, traceRr,
                LayeredReflections.sheltered(frame.skyOcclusion, flags, view.getInt(Lightning.COUNT)));
        else paths(cmd, fastOptics ? traceRr : orbital ? orbitalTrace : integratedNative ? traceNative : trace, images, split || reuse);
        if (reflectionCapacity > 0) {
            queueReady(cmd);
            indirectProgram = lighting.finishReflections(cmd,frame.visibility,size,reflectionCapacity,indirectProgram);
        } else next(cmd);
        if (frame.torchCount != 0) {
            try (var s = MemoryStack.stackPush()) {
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                        s.ints(frame.torchOffset, frame.torchCount));
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, torch);
                vkCmdDispatch(cmd, Math.ceilDiv(frame.torchCount, 2), 1, 1);
                next(cmd);
            }
        }
        frame.mark(cmd, FrameStats.Stage.TRACE);
        int localMode = view.getInt(Frame.VIEW_BYTES - 8);
        boolean scatter = frame.water != null && frame.water.scatter();
        if (bounce) {
            try (var s = MemoryStack.stackPush()) {
                long ao = images.debug == null ? 0 : images.debug.aoAddress();
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.longs(ao));
            }
            paths(cmd, indirectProgram, images, reuse);
            // Layered and open-sky RR both exclude tile reuse. Indirect light
            // writes noisy pixels and guides, while water_volume consumes only
            // the primary water paths and writes its results back to sea.paths.
            // The barrier after scatter makes both results visible to RR.
            boolean independent = layered || open && (indirectProgram == indirectOpen || indirectProgram == indirectOpenDense);
            if (!independent || !scatter || localMode != 0) next(cmd);
        }
        frame.mark(cmd, FrameStats.Stage.INDIRECT);
        if (localMode != 0) {
            images.direct.bind(cmd, layout, localMode == 2);
            dispatch(cmd, local, (size.width() + 1) / 2, (size.height() + 1) / 2);
            next(cmd);
        }
        frame.mark(cmd, FrameStats.Stage.LOCAL);
        if (scatter) {
            // water_volume uses 16 lanes per path, four horizontal paths per workgroup.
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                    WaterPass.gridVolume(view) ? water.volumeGrid : water.volume);
            vkCmdDispatch(cmd, Math.ceilDiv(size.width(), 4 * WaterPass.SCALE),
                    Math.ceilDiv(size.height(), WaterPass.SCALE), 1);
            next(cmd);
        }
        frame.mark(cmd, FrameStats.Stage.SCATTER);
        // Ray reconstruction performs its own filtering. Fuse water scattering into rr_prepare
        // and skip a full image copy. Keep resolve available on the very first failed evaluation.
        boolean rr = images.isRayReconstruction();
        if (!rr) {
            dispatch(cmd, resolve, size.width(), size.height());
            next(cmd);
            if (images.nrd != null) images.nrd.record(cmd, frame, layout);
        }
        if (images.means != null) images.accumulate(cmd, frame, reset);
        frame.mark(cmd, FrameStats.Stage.RESOLVE);
        images.meter(cmd, (view.getInt(Frame.FLAGS_OFFSET) >>> Frame.EXPOSURE_SHIFT) & 7, now);
        boolean dof = view.getFloat(Frame.LENS) > 0 && scratch.bytes >= images.lensBytes(radius > 0);
        images.focus(cmd, dof && view.getFloat(Frame.LENS + 4) == 0, reset || frame.finishOffline, now);
        if (radius > 0) {
            Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdFillBuffer(cmd, scratch.handle, 0, images.pixelBytes, 0);
            Gpu.barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            int span = 2 * radius + 3; // Include a cell for drift.
            // Rain streaks grow with the output height. Split the same 64 drops
            // across more lanes, keeping one independent snow group per cell.
            int lanes = images.height >= 1800 ? 32 : images.height >= 900 ? 16 : 8;
            dispatch(cmd, precipitation, span * (lanes + 1) * 8, span * 8);
            next(cmd);
        }
        // Read visible HDR sources after resolve but before reconstruction. Their
        // contribution never enters history, the exposure meter or the vanilla HUD.
        boolean optics = view.getFloat(Frame.EFFECTS + 24) > -1 || view.getFloat(Frame.EFFECTS + 28) > -1;
        if (optics && scratch.bytes - (radius > 0 ? images.pixelBytes : 0) >= images.glareBytes) {
            int columns = Math.ceilDiv(size.width(), 8);
            dispatch(cmd, glareSource, columns, size.height());
            next(cmd);
            dispatch(cmd, glare, columns, Math.ceilDiv(size.height(), 8));
            next(cmd);
        }
        frame.mark(cmd, FrameStats.Stage.METER_WEATHER);
        int signature = view.getInt(Lightning.SIGNATURE);
        boolean sr = images.upscaler != null && images.upscaler.record(cmd, frame, viewState,
                reset || signature != images.strikeSignature);
        images.strikeSignature = signature;
        if (!sr) {
            if (images.upscaler != null) try (var s = MemoryStack.stackPush()) {
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, s.longs(frame.set), null);
            }
            if (rr) {
                dispatch(cmd, resolve, size.width(), size.height());
                next(cmd);
            }
            if (images.nativeGuides != null) {
                images.nativeGuides.record(cmd, frame, size.width(), size.height());
            } else {
                dispatch(cmd, upscale, images.width, images.height);
            }
        }
        if (dof) images.defocus(cmd, frame);
        frame.mark(cmd, FrameStats.Stage.RECONSTRUCT);
        if (images.debug != null) {
            // The first failed RR evaluation already ran resolve on these guides.
            if (rr && !sr) view.putInt(Frame.EFFECTS, view.getInt(Frame.EFFECTS) | Frame.DEBUG_RR_FALLBACK);
            next(cmd);
            images.debug.record(cmd, frame.set, layout, stageDebug);
        }
        present(cmd, images, target);
        frame.mark(cmd, FrameStats.Stage.COPY);
    }

    void present(VkCommandBuffer cmd, Images images, long target) {
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        if (images.debug != null) {
            images.debug.copy(cmd, target);
        } else try (var s = MemoryStack.stackPush()) {
            var region = VkImageCopy.calloc(1, s);
            region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.extent().set(images.width, images.height, 1);
            vkCmdCopyImage(cmd, images.output.image, VK_IMAGE_LAYOUT_GENERAL, target, VK_IMAGE_LAYOUT_GENERAL, region);
        }
        Gpu.sync(cmd);
    }

    @Override
    public void close() {
        water.close();
        lighting.close();
        if (stageDebug != 0) vkDestroyPipeline(gpu.d, stageDebug, null);
        if (progressive != 0) vkDestroyPipeline(gpu.d, progressive, null);
        if (offlineResolve != 0) vkDestroyPipeline(gpu.d, offlineResolve, null);
        if (autofocus != 0) vkDestroyPipeline(gpu.d, autofocus, null);
        if (dofReduce != 0) vkDestroyPipeline(gpu.d, dofReduce, null);
        if (dofBlur != 0) vkDestroyPipeline(gpu.d, dofBlur, null);
        if (dofFinish != 0) vkDestroyPipeline(gpu.d, dofFinish, null);
        vkDestroyPipeline(gpu.d, glare, null);
        vkDestroyPipeline(gpu.d, glareSource, null);
        vkDestroyPipeline(gpu.d, coverage, null);
        vkDestroyPipeline(gpu.d, refresh, null);
        vkDestroyPipeline(gpu.d, airPrimary, null);
        vkDestroyPipeline(gpu.d, shore, null);
        vkDestroyPipeline(gpu.d, shoreRr, null);
        vkDestroyPipeline(gpu.d, shoreNative, null);
        vkDestroyPipeline(gpu.d, airNative, null);
        vkDestroyPipeline(gpu.d, traceNative, null);
        vkDestroyPipeline(gpu.d, indirectNative, null);
        vkDestroyPipeline(gpu.d, torch, null);
        vkDestroyPipeline(gpu.d, lodMesh, null);
        emptyWater.close();
        vkDestroyPipeline(gpu.d, atmosphere, null);
        vkDestroyPipeline(gpu.d, fog, null);
        vkDestroyPipeline(gpu.d, clouds, null);
        vkDestroyPipeline(gpu.d, volumetric, null);
        if (weatherMap != null) weatherMap.close();
        noise.close();
        vkDestroySampler(gpu.d, noiseSampler, null);
        vkDestroyPipeline(gpu.d, upscale, null);
        vkDestroyPipeline(gpu.d, precipitation, null);
        vkDestroyPipeline(gpu.d, exposure, null);
        vkDestroyPipeline(gpu.d, resolve, null);
        vkDestroyPipeline(gpu.d, local, null);
        vkDestroyPipeline(gpu.d, indirect, null);
        vkDestroyPipeline(gpu.d, indirectRr, null);
        if (indirectOpen != 0) vkDestroyPipeline(gpu.d, indirectOpen, null);
        if (indirectOpenDense != 0) vkDestroyPipeline(gpu.d, indirectOpenDense, null);
        vkDestroyPipeline(gpu.d, orbitalTrace, null);
        if (traceRr != 0) vkDestroyPipeline(gpu.d, traceRr, null);
        vkDestroyPipeline(gpu.d, trace, null);
        vkDestroySampler(gpu.d, sampler, null);
        vkDestroyPipelineLayout(gpu.d, layout, null);
        vkDestroyDescriptorSetLayout(gpu.d, descriptors, null);
    }
}
