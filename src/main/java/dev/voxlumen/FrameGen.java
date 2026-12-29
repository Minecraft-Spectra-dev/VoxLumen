package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.*;
import static org.lwjgl.vulkan.VK12.*;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Unified Frame Generation runtime supporting NVIDIA DLSS-FG (2x / 3x / 4x MFG) and
 * AMD FidelityFX Frame Generation (FSR-FG 2x) over Vulkan.
 *
 * When the device exposes a dedicated async compute queue (e.g. NVIDIA/AMD compute family),
 * snapshot textures and command buffers are double-buffered so frame generation and Y-flip
 * execute concurrently on the compute queue while the graphics queue immediately starts
 * ray tracing the next real frame.
 */
public final class FrameGen {
    /** Serializes WSI, compute and latency calls. A distinct graphics queue can
     * submit the next world while the display driver is consuming the last. */
    public static final ReentrantLock QUEUE_LOCK = new ReentrantLock();
    private static final ReentrantLock GRAPHICS_LOCK = new ReentrantLock();
    private static volatile long independentGraphics;

    static void trackQueues(VkQueue graphics, VkQueue present) {
        independentGraphics = graphics.address() == present.address() ? 0L : graphics.address();
    }

    static void releaseQueues(VkQueue graphics) {
        if (independentGraphics == graphics.address()) independentGraphics = 0L;
    }

    public static ReentrantLock submissionLock(VkQueue queue) {
        return queue.address() == independentGraphics ? GRAPHICS_LOCK : QUEUE_LOCK;
    }

    public enum Backend {
        OFF(null, "Off"),
        DLSS_FG(RuntimeLibraries.Pack.DLSS_FG, "NVIDIA DLSS-FG"),
        FSR_FG(RuntimeLibraries.Pack.FSR_FG, "AMD FSR-FG");

        final RuntimeLibraries.Pack library;
        final String label;

        Backend(RuntimeLibraries.Pack library, String label) {
            this.library = library;
            this.label = label;
        }

        String key() {
            return "voxlumen.frameGen." + name().toLowerCase(Locale.ROOT);
        }

        static Backend parse(String s) {
            if (s != null && !s.isBlank()) {
                try { return valueOf(s.strip().toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException ignored) {}
            }
            return OFF;
        }
    }

    private static final class SlotMeta {
        View view, prevView;
        boolean reset;
        float deltaMs = 16.666f;
        long doneSeq;
    }

    static final class Session implements AutoCloseable {
        static final int SLOTS = 2;

        final Gpu gpu;
        final Backend backend;
        final int width, height, renderW, renderH, vkFormat;
        final int maxMultiFrame;
        final long libraryGeneration;
        final boolean asyncCompute;

        // Per-slot snapshots (2 slots when asyncCompute; slot 0 used in single-queue mode)
        final StorageImage[] hudless;
        final StorageImage[] backbuffer;
        final StorageImage[] depthSnap;
        final StorageImage[] motionSnap;
        // Async compute flips each output into its own swapchain image before the next
        // evaluation. Only the single-queue path needs every generated image at once.
        final StorageImage[] generated;
        private StorageImage presentStaging; // used by compute only when WSI lacks STORAGE_BIT

        private final SlotMeta[] meta;
        private long handle;
        private boolean first = true, failed, hasWorldFrame;
        private int capturedSlot;
        private long nextSeq, nextStageSeq, lastSubmittedSeq;
        private long worldBudgetNs, graphicsSubmitNs, pacedSeq;
        private StorageImage lastDepth, lastMotion;
        private long lastFrameNs;

        // Timeline semaphores: graphics -> compute -> present pacer
        long presentReadySem;
        private long graphicsReadySem, computeDoneSem;

        // Async compute command & Y-flip pipeline resources
        private long computePool;
        private VkCommandBuffer[][] computeCmds; // [SLOTS][maxMultiFrame + 1]
        private long flipDescLayout, flipPipeLayout, flipPipeline, flipDescPool;
        private long[][] flipSets; // [SLOTS][maxMultiFrame + 1]

        private final float[] matrices = new float[64];
        private final float[] dlssCamera = new float[20];
        private final float[] fsrCamera = new float[12];
        private final long[] dlssImages = new long[10];

        Session(Gpu gpu, Backend backend, int width, int height, int renderW, int renderH, int vkFormat) throws IOException {
            this.gpu = gpu;
            this.backend = backend;
            this.width = width;
            this.height = height;
            this.renderW = renderW;
            this.renderH = renderH;
            this.vkFormat = vkFormat;
            this.libraryGeneration = RuntimeLibraries.generation();
            this.asyncCompute = gpu.hasAsyncCompute();
            int slots = asyncCompute ? SLOTS : 1;
            int[] shared = asyncCompute ? gpu.sharedFamilies() : null;
            int maxMulti = 1;
            try {
                if (backend == Backend.DLSS_FG) {
                    int[] caps = new int[1];
                    handle = Ngx.startFg(gpu, width, height, renderW, renderH, vkFormat, caps);
                    if (handle == 0) throw new IOException("NGX did not return a DLSS-FG session");
                    maxMulti = Math.clamp(caps[0], 1, 3);
                } else if (backend == Backend.FSR_FG) {
                    try (var stack = MemoryStack.stackPush()) {
                        var props = VkFormatProperties.calloc(stack);
                        vkGetPhysicalDeviceFormatProperties(gpu.d.getPhysicalDevice(), VK_FORMAT_B10G11R11_UFLOAT_PACK32, props);
                        int required = VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
                                | VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
                        if (!asyncCompute) required |= VK_FORMAT_FEATURE_BLIT_SRC_BIT;
                        if ((props.optimalTilingFeatures() & required) != required) {
                            throw new IOException("FSR-FG RGB interpolation format unavailable");
                        }
                    }
                    handle = Ffx.startFg(gpu, width, height, renderW, renderH, vkFormat);
                    if (handle == 0) throw new IOException("AMD FidelityFX did not return an FSR-FG session");
                    maxMulti = 1;
                } else {
                    throw new IllegalArgumentException("FrameGen.Session requires an active backend");
                }
                this.maxMultiFrame = maxMulti;
                // FidelityFX writes three components. Keep one 32-bit RGB texel
                // per pixel, and restore opaque alpha when converting for presentation.
                int generatedFormat = backend == Backend.FSR_FG ? VK_FORMAT_B10G11R11_UFLOAT_PACK32 : vkFormat;
                this.hudless = new StorageImage[slots];
                this.backbuffer = new StorageImage[slots];
                this.depthSnap = new StorageImage[slots];
                this.motionSnap = new StorageImage[slots];
                this.generated = new StorageImage[asyncCompute ? 1 : maxMulti];
                this.meta = new SlotMeta[slots];

                int usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
                        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
                for (int sl = 0; sl < slots; sl++) {
                    meta[sl] = new SlotMeta();
                    hudless[sl] = new StorageImage(gpu, width, height, vkFormat, usage, shared);
                    backbuffer[sl] = new StorageImage(gpu, width, height, vkFormat, usage, shared);
                    if (asyncCompute) {
                        depthSnap[sl] = new StorageImage(gpu, renderW, renderH, VK_FORMAT_R32_SFLOAT, usage, shared);
                        motionSnap[sl] = new StorageImage(gpu, renderW, renderH, VK_FORMAT_R16G16_SFLOAT, usage, shared);
                    }
                }
                for (int i = 0; i < generated.length; i++) {
                    generated[i] = new StorageImage(gpu, width, height, generatedFormat, usage);
                }

                this.presentReadySem = createTimelineSemaphore(gpu.d);
                if (asyncCompute) {
                    graphicsReadySem = createTimelineSemaphore(gpu.d);
                    computeDoneSem = createTimelineSemaphore(gpu.d);
                    initAsyncComputeResources(slots, maxMulti);
                }
            } catch (Throwable e) {
                close();
                throw e;
            }
        }

        static long createTimelineSemaphore(VkDevice device) {
            try (var s = MemoryStack.stackPush()) {
                var type = VkSemaphoreTypeCreateInfo.calloc(s).sType$Default()
                        .semaphoreType(VK_SEMAPHORE_TYPE_TIMELINE).initialValue(0L);
                var ci = VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(type);
                var out = s.callocLong(1);
                Gpu.check(vkCreateSemaphore(device, ci, null, out), "create timeline semaphore");
                return out.get(0);
            }
        }

        private void initAsyncComputeResources(int slots, int maxMulti) {
            int stagesPerSlot = maxMulti + 1;
            int totalSets = slots * stagesPerSlot;
            try (var s = MemoryStack.stackPush()) {
                var out = s.callocLong(1);
                Gpu.check(vkCreateCommandPool(gpu.d, VkCommandPoolCreateInfo.calloc(s).sType$Default()
                        .queueFamilyIndex(gpu.computeFamily)
                        .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT), null, out), "FG compute pool");
                computePool = out.get(0);

                computeCmds = new VkCommandBuffer[slots][stagesPerSlot];
                var alloc = VkCommandBufferAllocateInfo.calloc(s).sType$Default()
                        .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandPool(computePool)
                        .commandBufferCount(totalSets);
                var ptrs = s.mallocPointer(totalSets);
                Gpu.check(vkAllocateCommandBuffers(gpu.d, alloc, ptrs), "FG compute cmds");
                for (int sl = 0; sl < slots; sl++) {
                    for (int i = 0; i < stagesPerSlot; i++) {
                        computeCmds[sl][i] = new VkCommandBuffer(ptrs.get(sl * stagesPerSlot + i), gpu.d);
                    }
                }

                var bindings = VkDescriptorSetLayoutBinding.calloc(2, s);
                bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                Gpu.check(vkCreateDescriptorSetLayout(gpu.d, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default()
                        .pBindings(bindings), null, out), "FG flip layout");
                flipDescLayout = out.get(0);

                var push = VkPushConstantRange.calloc(1, s).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(4);
                Gpu.check(vkCreatePipelineLayout(gpu.d, VkPipelineLayoutCreateInfo.calloc(s).sType$Default()
                        .pSetLayouts(s.longs(flipDescLayout)).pPushConstantRanges(push), null, out), "FG flip pipe layout");
                flipPipeLayout = out.get(0);
                flipPipeline = gpu.pipeline(flipPipeLayout, "fg_flip");

                var poolSizes = VkDescriptorPoolSize.calloc(2, s);
                poolSizes.get(0).type(VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(totalSets);
                poolSizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(totalSets);
                Gpu.check(vkCreateDescriptorPool(gpu.d, VkDescriptorPoolCreateInfo.calloc(s).sType$Default()
                        .maxSets(totalSets).pPoolSizes(poolSizes), null, out), "FG flip pool");
                flipDescPool = out.get(0);

                var layouts = s.mallocLong(totalSets);
                for (int i = 0; i < totalSets; i++) layouts.put(i, flipDescLayout);
                var sets = s.mallocLong(totalSets);
                Gpu.check(vkAllocateDescriptorSets(gpu.d, VkDescriptorSetAllocateInfo.calloc(s).sType$Default()
                        .descriptorPool(flipDescPool).pSetLayouts(layouts), sets), "FG flip sets");
                flipSets = new long[slots][stagesPerSlot];
                for (int sl = 0; sl < slots; sl++) {
                    for (int i = 0; i < stagesPerSlot; i++) {
                        flipSets[sl][i] = sets.get(sl * stagesPerSlot + i);
                    }
                }
            }
        }

        boolean available() { return !failed && handle != 0; }
        boolean active() { return !failed && !first; }
        boolean hasPendingFrame() { return hasWorldFrame && available(); }
        int lastCapturedSlot() { return capturedSlot; }
        long nextStageSequence() { return ++nextStageSeq; }
        long graphicsReadySemaphore() { return graphicsReadySem; }
        long computeDoneSemaphore() { return computeDoneSem; }
        long nextSlotPrevDoneSeq() { return meta[(int) (nextSeq & 1L)].doneSeq; }

        void observeWorldTime(double millis) {
            if (!asyncCompute || !(millis > 0) || !Double.isFinite(millis)) return;
            long sample = Math.round(millis * 1_000_000.0);
            // Avoid chasing short chunk rebuilds and changes of reconstruction mode.
            if (worldBudgetNs == 0) worldBudgetNs = sample;
            else worldBudgetNs += Math.clamp(sample - worldBudgetNs, -worldBudgetNs / 6, worldBudgetNs / 6) / 4;
        }

        void graphicsSubmitted() {
            graphicsSubmitNs = System.nanoTime();
        }

        /** Only used for uncapped async FG. The render thread must not wait for the
         * trailing interpolated presents once graphics can accept the next world. */
        boolean waitForInput(VkDevice device, long sleep, long value, long maxNs) {
            if (device != gpu.d || !asyncCompute || failed || graphicsSubmitNs == 0
                    || lastSubmittedSeq == 0 || pacedSeq == lastSubmittedSeq) return false;
            pacedSeq = lastSubmittedSeq;
            long waitNs = Reflex.inputWaitNs(worldBudgetNs, System.nanoTime() - graphicsSubmitNs, maxNs);
            if (waitNs == 0) return true;
            try (var s = MemoryStack.stackPush()) {
                var info = VkSemaphoreWaitInfo.calloc(s).sType$Default().flags(VK_SEMAPHORE_WAIT_ANY_BIT)
                        .semaphoreCount(2).pSemaphores(s.longs(sleep, graphicsReadySem))
                        .pValues(s.longs(value, lastSubmittedSeq));
                int result = vkWaitSemaphores(device, info, waitNs);
                if (result != VK_TIMEOUT) Gpu.check(result, "wait for Reflex or graphics");
            }
            return true;
        }

        /** How many total output frames (real + generated) this pending frame will produce. */
        int plannedOutputCount(int requestedMultiplier) {
            if (!hasWorldFrame || failed) return 1;
            var m = meta[capturedSlot];
            if (first || m.reset) return 1;
            return Math.clamp(requestedMultiplier, 1, maxMultiFrame + 1);
        }

        /** GPU-only wait on graphicsQueue before overwriting the next snapshot slot (Frame N-2). */
        void waitSlotOnEncoder(VulkanCommandEncoder encoder) {
            if (!asyncCompute || failed) return;
            int nextSlot = (int) (nextSeq & 1L);
            long prevDone = meta[nextSlot].doneSeq;
            if (prevDone > 0L) {
                encoder.waitSemaphore(computeDoneSem, prevDone, VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR);
            }
        }

        /** Snapshot HUD-less world color (and depth/motion when async) before vanilla HUD/GUI draws. */
        void captureWorld(VkCommandBuffer cmd, long worldColorImage, StorageImage depth, StorageImage motion,
                          View view, View previous, boolean reset) {
            if (failed || depth == null || motion == null || view == null) {
                hasWorldFrame = false;
                return;
            }
            long now = System.nanoTime();
            float deltaMs = lastFrameNs == 0 ? 16.666f : Math.clamp((now - lastFrameNs) * 1e-6f, 0.5f, 250f);
            lastFrameNs = now;

            int slot = asyncCompute ? (int) (nextSeq & 1L) : 0;
            capturedSlot = slot;
            var m = meta[slot];
            m.view = view;
            m.prevView = previous;
            m.reset = reset;
            m.deltaMs = deltaMs;

            // Make world compute output visible to transfer read.
            barrierImage(cmd, worldColorImage,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
            copyFreshImage(cmd, worldColorImage, VK_IMAGE_LAYOUT_GENERAL, hudless[slot], width, height);
            barrierImage(cmd, hudless[slot].image,
                    VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);

            if (asyncCompute) {
                // Copy depth + motion into this slot so graphicsQueue can safely reuse main targets for frame N+1.
                barrierImage(cmd, depth.image,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                        VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_SHADER_READ_BIT_KHR,
                        VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                        depth.layout(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                barrierImage(cmd, motion.image,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                        VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_SHADER_READ_BIT_KHR,
                        VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                        motion.layout(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                copyFreshImage(cmd, depth.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, depthSnap[slot], renderW, renderH);
                copyFreshImage(cmd, motion.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, motionSnap[slot], renderW, renderH);
                barrierImage(cmd, depth.image,
                        VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_SHADER_READ_BIT_KHR,
                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, depth.layout());
                barrierImage(cmd, motion.image,
                        VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_SHADER_READ_BIT_KHR,
                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, motion.layout());
                barrierImage(cmd, depthSnap[slot].image,
                        VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                        VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                barrierImage(cmd, motionSnap[slot].image,
                        VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                        VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            } else {
                lastDepth = depth;
                lastMotion = motion;
            }
            hasWorldFrame = true;
        }

        /**
         * Graphics-queue handoff (called inside FrameGenSurface.blitFromTexture): copies final HUD color
         * into backbuffer[slot] and signals graphicsReadySem so computeQueue can run FG + flips asynchronously.
         */
        long prepareAsyncHandoff(VulkanCommandEncoder encoder, long finalColorImage) {
            var cmd = encoder.allocateAndBeginTransientCommandBuffer();
            long seq = recordAsyncHandoff(cmd, finalColorImage);
            Gpu.check(vkEndCommandBuffer(cmd), "end FG backbuffer copy");
            encoder.execute(cmd);
            encoder.signalSemaphore(graphicsReadySem, seq, VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR);
            return seq;
        }

        /** Records backbuffer snapshot copy on graphicsQueue; caller submits with signal graphicsReadySem=seq. */
        long recordAsyncHandoff(VkCommandBuffer cmd, long finalColorImage) {
            int slot = capturedSlot;
            long seq = ++nextSeq;
            hasWorldFrame = false;
            barrierImage(cmd, finalColorImage,
                    VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT_KHR | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR | VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
            copyFreshImage(cmd, finalColorImage, VK_IMAGE_LAYOUT_GENERAL, backbuffer[slot], width, height);
            barrierImage(cmd, backbuffer[slot].image,
                    VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            return seq;
        }

        /**
         * Submits staged frame generation + Y-flip onto gpu.computeQueue (called in FrameGenSurface.present()
         * right after RenderPearl has submitted graphicsQueue, so graphicsReadySem is already in-flight).
         * Each output frame is its own VkSubmitInfo2 stage so presentReadySem + presentSem[i] signal as soon
         * as frame i completes. Returns the number of interpolated frames before any fallback copies.
         */
        int submitAsyncCompute(int slot, long readySeq, long[] swapchainImages, long[] swapchainViews,
                                boolean directStorage, int swapchainFormat, int swapW, int swapH,
                                int[] imgIndices, long[] acquireSems, long[] presentSems,
                                int outputCount, long[] outStageSeqs, long reflexFrameId) {
            var m = meta[slot];
            // Wait for this slot's previous async compute commands (Frame N-2) before resetting its command buffers.
            if (m.doneSeq > 0L) {
                Gpu.check(waitTimeline(gpu.d, computeDoneSem, m.doneSeq, 5_000_000_000L), "reuse FG slot");
            }
            boolean reset = m.reset || first;
            int genCount = Math.max(0, outputCount - 1);
            boolean needPrime = (genCount == 0) && !failed; // first or reset frame still primes NGX/FFX history
            boolean evalFailed = failed;
            int generatedCount = 0;

            if (!directStorage && presentStaging == null) {
                int usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
                presentStaging = new StorageImage(gpu, width, height, VK_FORMAT_R8G8B8A8_UNORM, usage);
            }
            int swizzleRB = (!directStorage && swapchainFormat == VK_FORMAT_B8G8R8A8_UNORM) ? 1 : 0;

            try (var s = MemoryStack.stackPush()) {
                var submits = VkSubmitInfo2.calloc(outputCount, s);
                for (int stage = 0; stage < outputCount; stage++) {
                    var cmd = computeCmds[slot][stage];
                    Gpu.check(vkResetCommandBuffer(cmd, 0), "reset FG compute cmd");
                    Gpu.check(vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()
                            .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "begin FG compute cmd");

                    StorageImage srcForFlip;
                    boolean isGenStage = stage < genCount;
                    if (!evalFailed && (isGenStage || (stage == 0 && needPrime))) {
                        int evalTotal = Math.max(1, genCount);
                        int evalIdx = isGenStage ? stage : 0;
                        // presentReadySem orders consecutive stages, computeDoneSem orders
                        // consecutive batches. The previous flip must finish sampling first.
                        var outGen = generated[0];
                        barrierImage(cmd, outGen.image,
                                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                                VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                                VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                        try {
                            evaluateSingle(cmd, slot, evalTotal, evalIdx, reset, outGen);
                        } catch (IllegalStateException | LinkageError e) {
                            evalFailed = true;
                            failed = true;
                            Config.LOG.error("{} async evaluation failed, disabling frame generation until reset",
                                    backend.label, e);
                        }
                        if (!evalFailed && isGenStage) {
                            barrierImage(cmd, outGen.image,
                                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                                    VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
                            srcForFlip = outGen;
                            generatedCount++;
                        } else {
                            // Priming frame or error fallback: present real frame from backbuffer[slot].
                            barrierImage(cmd, backbuffer[slot].image,
                                    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
                            srcForFlip = backbuffer[slot];
                        }
                    } else {
                        // Final real-frame stage (or fallback): transition backbuffer[slot] to GENERAL for fg_flip.
                        int prevLayout = (stage == genCount && !evalFailed)
                                ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
                        if (prevLayout != VK_IMAGE_LAYOUT_GENERAL) {
                            barrierImage(cmd, backbuffer[slot].image,
                                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
                        }
                        srcForFlip = backbuffer[slot];
                    }

                    int dstIdx = imgIndices[stage];
                    recordComputeFlip(cmd, flipSets[slot][stage], srcForFlip, swapchainImages[dstIdx],
                            directStorage ? swapchainViews[dstIdx] : 0L, presentStaging,
                            directStorage, swizzleRB, swapW, swapH);
                    Gpu.check(vkEndCommandBuffer(cmd), "end FG compute cmd");

                    long stageSeq = ++nextStageSeq;
                    outStageSeqs[stage] = stageSeq;

                    var info = submits.get(stage).sType$Default();
                    if (reflexFrameId != 0L) {
                        // Graphics submits opt the whole device into explicit frame attribution.
                        info.pNext(VkLatencySubmissionPresentIdNV.calloc(s).sType$Default().presentID(reflexFrameId));
                    }
                    // Waits:
                    // - Stage 0 waits on graphicsReadySem (current frame handoff), acquireSem[0], and
                    //   computeDoneSem (previous frame completion so shared NGX/FFX state never overlaps).
                    // - Later stages wait on presentReadySem (previous stage in this frame) + acquireSem[stage],
                    //   guaranteeing strict execution order across multi-frame FG stages and backbuffer layout flip.
                    boolean waitPrevFrame = (stage == 0 && lastSubmittedSeq > 0L);
                    var waits = VkSemaphoreSubmitInfo.calloc(waitPrevFrame ? 3 : 2, s);
                    long workStages = VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR;
                    waits.get(0).sType$Default().semaphore(stage == 0 ? graphicsReadySem : presentReadySem)
                            .value(stage == 0 ? readySeq : outStageSeqs[stage - 1]).stageMask(workStages);
                    // Acquire also covers the initial layout change on every swapchain image.
                    waits.get(1).sType$Default().semaphore(acquireSems[stage]).value(0L)
                            .stageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
                    if (waitPrevFrame) {
                        waits.get(2).sType$Default().semaphore(computeDoneSem).value(lastSubmittedSeq)
                                .stageMask(workStages);
                    }
                    info.pWaitSemaphoreInfos(waits);

                    var cmdInfo = VkCommandBufferSubmitInfo.calloc(1, s).sType$Default().commandBuffer(cmd);
                    info.pCommandBufferInfos(cmdInfo);

                    // Signals: presentSem[dstIdx] + presentReadySem (stageSeq) + (on final stage) computeDoneSem (readySeq).
                    boolean last = (stage == outputCount - 1);
                    int sigCount = last ? 3 : 2;
                    var sigs = VkSemaphoreSubmitInfo.calloc(sigCount, s);
                    // Include the final layout transition and any internal SDK transfer work.
                    long doneStage = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR;
                    sigs.get(0).sType$Default().semaphore(presentSems[dstIdx]).value(0L).stageMask(doneStage);
                    sigs.get(1).sType$Default().semaphore(presentReadySem).value(stageSeq).stageMask(doneStage);
                    if (last) {
                        sigs.get(2).sType$Default().semaphore(computeDoneSem).value(readySeq)
                                .stageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
                    }
                    info.pSignalSemaphoreInfos(sigs);
                }

                Reflex.notifyComputeQueueOutOfBand(gpu.computeQueue);
                Reflex.renderSubmitMarker(reflexFrameId, true, true);
                QUEUE_LOCK.lock();
                try {
                    Gpu.check(vkQueueSubmit2KHR(gpu.computeQueue, submits, VK_NULL_HANDLE), "submit async FG compute");
                } finally {
                    QUEUE_LOCK.unlock();
                    Reflex.renderSubmitMarker(reflexFrameId, true, false);
                }
                m.doneSeq = readySeq;
                lastSubmittedSeq = readySeq;
                if (first && !evalFailed) {
                    Config.LOG.info("VoxLumen | {} | Async Compute FrameGen active (queue family {}) | {}x{} (max {}x)",
                            backend.label, gpu.computeFamily, width, height, maxMultiFrame + 1);
                    first = false;
                }
            }
            return generatedCount;
        }

        private void recordComputeFlip(VkCommandBuffer cmd, long descSet, StorageImage src,
                                       long swapImg, long swapView, StorageImage staging,
                                       boolean directStorage, int swizzleRB, int swapW, int swapH) {
            int w = Math.min(width, swapW);
            int h = Math.min(height, swapH);
            long dstView = directStorage ? swapView : staging.view;
            try (var s = MemoryStack.stackPush()) {
                var writes = VkWriteDescriptorSet.calloc(2, s);
                writes.get(0).sType$Default().dstSet(descSet).dstBinding(0)
                        .descriptorType(VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(1)
                        .pImageInfo(VkDescriptorImageInfo.calloc(1, s).imageView(src.view)
                                .imageLayout(VK_IMAGE_LAYOUT_GENERAL));
                writes.get(1).sType$Default().dstSet(descSet).dstBinding(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
                        .pImageInfo(VkDescriptorImageInfo.calloc(1, s).imageView(dstView)
                                .imageLayout(VK_IMAGE_LAYOUT_GENERAL));
                vkUpdateDescriptorSets(gpu.d, writes, null);

                if (directStorage) {
                    barrierImage(cmd, swapImg,
                            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, 0L,
                            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                            VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                } else {
                    // The per-slot staging image is also the previous stage's transfer source.
                    // Discarding its contents does not remove that read-before-write dependency.
                    barrierImage(cmd, staging.image,
                            VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                            VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                }
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, flipPipeline);
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, flipPipeLayout, 0, s.longs(descSet), null);
                vkCmdPushConstants(cmd, flipPipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.ints(swizzleRB));
                vkCmdDispatch(cmd, (w + 7) / 8, (h + 7) / 8, 1);

                if (directStorage) {
                    barrierImage(cmd, swapImg,
                            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                            VK_PIPELINE_STAGE_2_NONE_KHR, 0L,
                            VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
                } else {
                    barrierImage(cmd, staging.image,
                            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                            VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                            VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                    barrierImage(cmd, swapImg,
                            VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, 0L,
                            VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                            VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                    var region = VkImageCopy.calloc(1, s);
                    region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                    region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                    region.extent().set(w, h, 1);
                    vkCmdCopyImage(cmd, staging.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            swapImg, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
                    barrierImage(cmd, swapImg,
                            VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                            VK_PIPELINE_STAGE_2_NONE_KHR, 0L,
                            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
                }
            }
        }

        private void evaluateSingle(VkCommandBuffer cmd, int slot, int genCount, int genIdx,
                                    boolean reset, StorageImage output) {
            var m = meta[slot];
            StorageImage depthImg = asyncCompute ? depthSnap[slot] : lastDepth;
            StorageImage motionImg = asyncCompute ? motionSnap[slot] : lastMotion;
            if (backend == Backend.DLSS_FG) {
                if (genIdx == 0) {
                    m.view.writeFgMatrices(m.prevView, matrices);
                    dlssCamera[0] = -m.view.jx() * 2f / renderW;
                    dlssCamera[1] = -m.view.jy() * 2f / renderH;
                    dlssCamera[2] = 1f / renderW;
                    dlssCamera[3] = 1f / renderH;
                    dlssCamera[4] = (float) m.view.eye().x;
                    dlssCamera[5] = (float) m.view.eye().y;
                    dlssCamera[6] = (float) m.view.eye().z;
                    dlssCamera[7] = m.view.up().x();
                    dlssCamera[8] = m.view.up().y();
                    dlssCamera[9] = m.view.up().z();
                    dlssCamera[10] = m.view.right().x();
                    dlssCamera[11] = m.view.right().y();
                    dlssCamera[12] = m.view.right().z();
                    dlssCamera[13] = m.view.forward().x();
                    dlssCamera[14] = m.view.forward().y();
                    dlssCamera[15] = m.view.forward().z();
                    dlssCamera[16] = View.NEAR;
                    dlssCamera[17] = 1000f;
                    dlssCamera[18] = m.view.fovY();
                    dlssCamera[19] = m.view.aspect();
                }
                dlssImages[0] = backbuffer[slot].image; dlssImages[1] = backbuffer[slot].view;
                dlssImages[2] = hudless[slot].image;    dlssImages[3] = hudless[slot].view;
                dlssImages[4] = depthImg.image;         dlssImages[5] = depthImg.view;
                dlssImages[6] = motionImg.image;        dlssImages[7] = motionImg.view;
                dlssImages[8] = output.image;
                dlssImages[9] = output.view;
                Ngx.evaluateFg(handle, cmd.address(), dlssImages, matrices, dlssCamera,
                        genCount, genIdx + 1, reset);
            } else {
                fsrCamera[0] = (float) m.view.eye().x;
                fsrCamera[1] = (float) m.view.eye().y;
                fsrCamera[2] = (float) m.view.eye().z;
                fsrCamera[3] = m.view.up().x();
                fsrCamera[4] = m.view.up().y();
                fsrCamera[5] = m.view.up().z();
                fsrCamera[6] = m.view.right().x();
                fsrCamera[7] = m.view.right().y();
                fsrCamera[8] = m.view.right().z();
                fsrCamera[9] = m.view.forward().x();
                fsrCamera[10] = m.view.forward().y();
                fsrCamera[11] = m.view.forward().z();
                Ffx.dispatchFg(handle, cmd.address(),
                        backbuffer[slot].image, hudless[slot].image, depthImg.image, motionImg.image,
                        output.image,
                        renderW, renderH, -m.view.jx(), -m.view.jy(), m.deltaMs, reset,
                        View.NEAR, Float.MAX_VALUE, m.view.fovY(), fsrCamera);
            }
        }

        /**
         * Single-queue synchronous evaluation path (used by GpuSmoke and GPUs without a dedicated compute queue).
         */
        int generate(VkCommandBuffer cmd, long finalColorImage, int requestedMultiplier) {
            if (asyncCompute) throw new IllegalStateException("Use submitAsyncCompute on an asynchronous session");
            if (!hasWorldFrame || failed) {
                hasWorldFrame = false;
                return 0;
            }
            int slot = capturedSlot;
            var m = meta[slot];
            if (m.view == null || lastDepth == null || lastMotion == null) {
                hasWorldFrame = false;
                return 0;
            }
            hasWorldFrame = false;
            int count = first || m.reset ? 1 : Math.clamp(requestedMultiplier - 1, 1, maxMultiFrame);
            barrierImage(cmd, finalColorImage,
                    VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT_KHR | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR | VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
            copyFreshImage(cmd, finalColorImage, VK_IMAGE_LAYOUT_GENERAL, backbuffer[slot], width, height);
            barrierImage(cmd, backbuffer[slot].image,
                    VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_READ_BIT_KHR,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            lastDepth.transition(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            lastMotion.transition(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            for (int i = 0; i < count; i++) {
                barrierImage(cmd, generated[i].image,
                        VK_PIPELINE_STAGE_2_NONE_KHR, 0L,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                        VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                        VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
            }
            boolean reset = m.reset || first;
            try {
                for (int i = 0; i < count; i++) {
                    if (i != 0) {
                        // Multiple evaluates in one command buffer reuse the provider's scratch storage.
                        int stages = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
                        int writes = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
                        Gpu.barrier(cmd, stages, writes, stages, writes | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT);
                    }
                    evaluateSingle(cmd, slot, count, i, reset, generated[i]);
                }
            } catch (IllegalStateException | LinkageError e) {
                failed = true;
                Gpu.sync(cmd);
                Config.LOG.error("{} evaluation failed, disabling frame generation until reset", backend.label, e);
                return 0;
            }
            try (var s = MemoryStack.stackPush()) {
                var barriers = VkImageMemoryBarrier2.calloc(count, s);
                for (int i = 0; i < count; i++) {
                    barriers.get(i).sType$Default()
                            .srcStageMask(VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                            .srcAccessMask(VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                            .dstStageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                            .dstAccessMask(VK_ACCESS_2_TRANSFER_READ_BIT_KHR)
                            .oldLayout(VK_IMAGE_LAYOUT_GENERAL)
                            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(generated[i].image)
                            .subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                }
                vkCmdPipelineBarrier2KHR(cmd, VkDependencyInfo.calloc(s).sType$Default().pImageMemoryBarriers(barriers));
            }
            if (first) {
                Config.LOG.info("VoxLumen | {} | FrameGen active | {}x{} (max {}x)",
                        backend.label, width, height, maxMultiFrame + 1);
                first = false;
                return 0;
            }
            return reset ? 0 : count;
        }

        /** Wait for all in-flight async compute FG work to complete (used on resize/teardown). */
        void drainAsyncCompute() {
            if (!asyncCompute || computeDoneSem == 0) return;
            long maxDone = 0L;
            for (var m : meta) if (m != null && m.doneSeq > maxDone) maxDone = m.doneSeq;
            if (maxDone > 0L) {
                Gpu.check(waitTimeline(gpu.d, computeDoneSem, maxDone, 5_000_000_000L), "drain FG slots");
            }
        }

        static int waitTimeline(VkDevice device, long semaphore, long value, long timeoutNs) {
            if (device == null || semaphore == 0 || value <= 0) return VK_SUCCESS;
            try (var s = MemoryStack.stackPush()) {
                var wi = VkSemaphoreWaitInfo.calloc(s).sType$Default()
                        .semaphoreCount(1)
                        .pSemaphores(s.longs(semaphore))
                        .pValues(s.longs(value));
                return vkWaitSemaphores(device, wi, timeoutNs);
            }
        }

        static boolean isTimelineSignaled(VkDevice device, long semaphore, long value) {
            if (device == null || semaphore == 0 || value <= 0) return false;
            try (var s = MemoryStack.stackPush()) {
                var out = s.callocLong(1);
                return vkGetSemaphoreCounterValue(device, semaphore, out) == VK_SUCCESS && out.get(0) >= value;
            }
        }

        private static void barrierImage(VkCommandBuffer cmd, long image,
                                         long srcStage, long srcAccess, long dstStage, long dstAccess,
                                         int oldLayout, int newLayout) {
            try (var s = MemoryStack.stackPush()) {
                var barrier = VkImageMemoryBarrier2.calloc(1, s).sType$Default()
                        .srcStageMask(srcStage).srcAccessMask(srcAccess)
                        .dstStageMask(dstStage).dstAccessMask(dstAccess)
                        .oldLayout(oldLayout).newLayout(newLayout)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(image);
                barrier.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                vkCmdPipelineBarrier2KHR(cmd, VkDependencyInfo.calloc(s).sType$Default().pImageMemoryBarriers(barrier));
            }
        }

        private static void copyFreshImage(VkCommandBuffer cmd, long srcImage, int srcLayout,
                                           StorageImage dst, int w, int h) {
            barrierImage(cmd, dst.image,
                    VK_PIPELINE_STAGE_2_NONE_KHR, 0L,
                    VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            try (var s = MemoryStack.stackPush()) {
                var copy = VkImageCopy.calloc(1, s);
                copy.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                copy.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                copy.extent().set(w, h, 1);
                vkCmdCopyImage(cmd, srcImage, srcLayout, dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
            }
        }

        @Override
        public void close() {
            FrameGen.flushPacer();
            drainAsyncCompute();
            if (handle != 0) {
                if (backend == Backend.DLSS_FG) Ngx.releaseFg(handle);
                else if (backend == Backend.FSR_FG) Ffx.releaseFg(handle);
                handle = 0;
            }
            if (flipPipeline != 0) vkDestroyPipeline(gpu.d, flipPipeline, null);
            if (flipPipeLayout != 0) vkDestroyPipelineLayout(gpu.d, flipPipeLayout, null);
            if (flipDescPool != 0) vkDestroyDescriptorPool(gpu.d, flipDescPool, null);
            if (flipDescLayout != 0) vkDestroyDescriptorSetLayout(gpu.d, flipDescLayout, null);
            if (computePool != 0) vkDestroyCommandPool(gpu.d, computePool, null);
            if (computeDoneSem != 0) vkDestroySemaphore(gpu.d, computeDoneSem, null);
            if (graphicsReadySem != 0) vkDestroySemaphore(gpu.d, graphicsReadySem, null);
            if (presentReadySem != 0) vkDestroySemaphore(gpu.d, presentReadySem, null);
            flipPipeline = flipPipeLayout = flipDescPool = flipDescLayout = computePool = 0;
            computeDoneSem = graphicsReadySem = presentReadySem = 0;
            closeArray(hudless);
            closeArray(backbuffer);
            closeArray(depthSnap);
            closeArray(motionSnap);
            if (presentStaging != null) presentStaging.close();
            closeArray(generated);
        }

        private static void closeArray(StorageImage[] imgs) {
            if (imgs == null) return;
            for (var im : imgs) if (im != null) im.close();
        }
    }

    // Bridge between PathRenderer (world pass), FrameGenSurface/FrameGenPacer (presentation), and Minecraft FPS counter.
    private static volatile Session activeSession;
    // Handed from world recording to the surface on the render thread.
    enum NativeFrame { NONE, NATIVE, RECONSTRUCTED }
    private static NativeFrame nativeFrame = NativeFrame.NONE;
    static void nativeWorld(boolean canOverlap, boolean reconstructed) {
        nativeFrame = !canOverlap ? NativeFrame.NONE
                : reconstructed ? NativeFrame.RECONSTRUCTED : NativeFrame.NATIVE;
    }
    static NativeFrame consumeNativeWorld() {
        var frame = nativeFrame;
        nativeFrame = NativeFrame.NONE;
        return frame;
    }
    private static volatile int activeMultiplier = 2;
    private static volatile Runnable pacerFlusher;
    private static final AtomicLong presentedCounter = new AtomicLong();
    private static final AtomicInteger displayedGeneratedCounter = new AtomicInteger();

    static void registerPacerFlusher(Runnable flusher) {
        pacerFlusher = flusher;
    }

    static void unregisterPacerFlusher(Runnable flusher) {
        if (pacerFlusher == flusher) pacerFlusher = null;
    }

    static void flushPacer() {
        var flusher = pacerFlusher;
        if (flusher != null) flusher.run();
    }

    static void attach(Session session, int multiplier) {
        activeSession = session;
        activeMultiplier = multiplier;
    }

    static void detach(Session session) {
        if (activeSession == session) activeSession = null;
    }

    static Session currentSession() {
        return activeSession;
    }

    static int currentMultiplier() {
        return activeMultiplier;
    }

    /** Effective display multiplier for Reflex input scheduling (1 when FG is off or unavailable). */
    public static int activeOutputMultiplier() {
        var s = activeSession;
        if (s == null || !s.available()) return 1;
        return Math.clamp(activeMultiplier, 1, s.maxMultiFrame + 1);
    }

    static void recordPresented(int totalCount, int generatedCount) {
        if (totalCount > 0) presentedCounter.addAndGet(totalCount);
        if (generatedCount > 0) displayedGeneratedCounter.addAndGet(generatedCount);
    }

    static long presentedCount() {
        return presentedCounter.get();
    }

    public static int consumeDisplayedGeneratedFrames() {
        return displayedGeneratedCounter.getAndSet(0);
    }
}
