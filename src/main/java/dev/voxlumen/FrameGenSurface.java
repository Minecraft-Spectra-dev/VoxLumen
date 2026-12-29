package dev.voxlumen;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.backend.vulkan.*;
import org.lwjgl.sdl.SDLError;
import org.lwjgl.sdl.SDLVulkan;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static org.lwjgl.vulkan.KHRPresentId.*;
import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.KHRSynchronization2.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Native Vulkan GpuSurfaceBackend supporting DLSS-FG (2x-4x MFG) & FSR-FG (2x) with:
 * 1. Dedicated async compute overlap (computeQueue executes FG + Y-flip concurrently with next real frame)
 * 2. Dedicated high-precision async pacing thread (FrameGenPacer) so generated frames are evenly spaced
 *    for display scanout rather than discarded in a 0.1ms burst under IMMEDIATE/MAILBOX/DWM.
 * 3. External queue synchronization via FrameGen.QUEUE_LOCK for spec-safe concurrent submit & present.
 */
public final class FrameGenSurface implements GpuSurfaceBackend {
    private static final int NO_IMAGE = -1;
    static final int MAX_BATCH = 4; // up to 3 generated (4x MFG) + 1 real frame
    private static final long ACQUIRE_TIMEOUT_NS = 1_000_000_000L;

    private final VulkanDevice device;
    private final VkQueue presentQueue;
    private final int graphicsFamily;
    private final int computeFamily;
    private final boolean asyncComputeCapable;
    private final long surface;
    private final int swapchainFormat;
    private final boolean formatSupportsStorage;
    private final Set<GpuSurface.PresentMode> supportedModes;
    private final FrameGenPacer pacer;
    private final Runnable pacerFlusher;

    private final long[] acquireSemaphores = new long[24];
    private int acquireSlot;
    private long swapchain;
    private int swapchainWidth, swapchainHeight, maxSimultaneousAcquire = 1;
    private boolean swapchainStorageSupported;
    private boolean fifoMode;
    private long[] swapchainImages = new long[0];
    private long[] swapchainViews = new long[0];
    private long[] presentSemaphores = new long[0];

    // Current in-flight frame state between acquireNextTexture() -> blitFromTexture() -> present()
    private final int[] pendingImages = new int[MAX_BATCH];
    private final long[] pendingAcquireSems = new long[MAX_BATCH];
    private final long[] pendingPresentSems = new long[MAX_BATCH];
    private final long[] pendingStageSeqs = new long[MAX_BATCH];
    private int pendingCount;
    private FrameGen.Session pendingAsyncSession;
    private long pendingAsyncSeq;
    private int pendingAsyncSlot, pendingOutputCount;
    private long pendingReadyTimeline;
    private long nativeReady, nativeValue;
    private boolean nativeAsync, nativeUnavailable, reconstructed, canOrder;

    private volatile SurfaceException eatenException;
    private volatile boolean swapchainSuboptimal, swapchainOutOfDate;
    private boolean closed;

    public FrameGenSurface(VulkanDevice device, long windowHandle, BooleanSupplier isIconified) {
        this.device = device;
        this.graphicsFamily = device.graphicsQueue().queueFamilyIndex();
        var compQ = device.computeQueue();
        this.computeFamily = compQ != null ? compQ.queueFamilyIndex() : -1;
        this.asyncComputeCapable = compQ != null && computeFamily >= 0 && computeFamily != graphicsFamily;
        var vkDevice = device.vkDevice();
        var pd = vkDevice.getPhysicalDevice();
        try (var s = MemoryStack.stackPush()) {
            var pSurface = s.longs(0L);
            if (!SDLVulkan.SDL_Vulkan_CreateSurface(windowHandle, pd.getInstance(), null, pSurface)) {
                throw new IllegalStateException("SDL_Vulkan_CreateSurface failed: " + SDLError.SDL_GetError());
            }
            surface = pSurface.get(0);
            presentQueue = PresentQueue.select(device.graphicsQueue().vkQueue(), graphicsFamily, computeFamily, surface);

            var count = s.ints(0);
            Gpu.check(vkGetPhysicalDeviceSurfacePresentModesKHR(pd, surface, count, null), "surface present modes");
            var modes = s.mallocInt(count.get(0));
            Gpu.check(vkGetPhysicalDeviceSurfacePresentModesKHR(pd, surface, count, modes), "surface present modes");
            var set = EnumSet.noneOf(GpuSurface.PresentMode.class);
            for (int i = 0; i < count.get(0); i++) {
                switch (modes.get(i)) {
                    case VK_PRESENT_MODE_IMMEDIATE_KHR -> set.add(GpuSurface.PresentMode.IMMEDIATE);
                    case VK_PRESENT_MODE_MAILBOX_KHR -> set.add(GpuSurface.PresentMode.MAILBOX);
                    case VK_PRESENT_MODE_FIFO_KHR -> set.add(GpuSurface.PresentMode.FIFO);
                    case VK_PRESENT_MODE_FIFO_RELAXED_KHR -> set.add(GpuSurface.PresentMode.FIFO_RELAXED);
                }
            }
            supportedModes = Collections.unmodifiableSet(set);

            count.put(0, 0);
            Gpu.check(vkGetPhysicalDeviceSurfaceFormatsKHR(pd, surface, count, null), "surface formats");
            var formats = VkSurfaceFormatKHR.calloc(count.get(0), s);
            Gpu.check(vkGetPhysicalDeviceSurfaceFormatsKHR(pd, surface, count, formats), "surface formats");
            int picked = VK_FORMAT_B8G8R8A8_UNORM;
            for (int i = 0; i < count.get(0); i++) {
                var f = formats.get(i);
                if (f.colorSpace() == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
                        && (f.format() == VK_FORMAT_B8G8R8A8_UNORM || f.format() == VK_FORMAT_R8G8B8A8_UNORM)) {
                    picked = f.format();
                    break;
                }
            }
            swapchainFormat = picked;

            var fp = VkFormatProperties.calloc(s);
            vkGetPhysicalDeviceFormatProperties(pd, swapchainFormat, fp);
            formatSupportsStorage = (fp.optimalTilingFeatures() & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;

            var sci = VkSemaphoreCreateInfo.calloc(s).sType$Default();
            var out = s.callocLong(1);
            for (int i = 0; i < acquireSemaphores.length; i++) {
                Gpu.check(vkCreateSemaphore(vkDevice, sci, null, out), "create acquire semaphore");
                acquireSemaphores[i] = out.get(0);
            }
        }
        this.pacer = new FrameGenPacer(vkDevice, this::presentFromPacer);
        FrameGen.trackQueues(device.graphicsQueue().vkQueue(), presentQueue);
        this.pacerFlusher = pacer::flushAndWait;
        FrameGen.registerPacerFlusher(pacerFlusher);
    }

    @Override public boolean isDXGI() { return false; }
    @Override public Collection<GpuSurface.PresentMode> supportedPresentModes() { return supportedModes; }
    @Override public boolean isSuboptimal() { return swapchainSuboptimal; }

    private void drainQueueWithFence() {
        var vkDevice = device.vkDevice();
        if (vkDevice == null || presentQueue == null) return;
        try (var s = MemoryStack.stackPush()) {
            var pFence = s.callocLong(1);
            if (vkCreateFence(vkDevice, VkFenceCreateInfo.calloc(s).sType$Default(), null, pFence) == VK_SUCCESS) {
                long fence = pFence.get(0);
                try {
                    // Use a valid 1-element empty VkSubmitInfo buffer (never null VkSubmitInfo in LWJGL).
                    var emptySubmit = VkSubmitInfo.calloc(1, s).sType$Default();
                    int r;
                    FrameGen.QUEUE_LOCK.lock();
                    try {
                        r = vkQueueSubmit(presentQueue, emptySubmit, fence);
                    } finally {
                        FrameGen.QUEUE_LOCK.unlock();
                    }
                    if (r == VK_SUCCESS) {
                        vkWaitForFences(vkDevice, pFence, true, 5_000_000_000L);
                    }
                } finally {
                    vkDestroyFence(vkDevice, fence, null);
                }
            }
        } catch (Throwable err) {
            Config.LOG.warn("Queue drain during swapchain teardown failed: {}", err.toString());
        }
    }

    private void destroySwapchain() {
        if (swapchain == VK_NULL_HANDLE) return;
        pacer.flushAndWait();
        pacer.observePresent(false);
        var session = FrameGen.currentSession();
        if (session != null) session.drainAsyncCompute();
        drainQueueWithFence();
        Reflex.onSwapchainDestroyed(swapchain);
        var vkDevice = device.vkDevice();
        for (long v : swapchainViews) {
            if (v != VK_NULL_HANDLE) vkDestroyImageView(vkDevice, v, null);
        }
        swapchainViews = new long[0];
        vkDestroySwapchainKHR(vkDevice, swapchain, null);
        for (long sem : presentSemaphores) {
            if (sem != VK_NULL_HANDLE) vkDestroySemaphore(vkDevice, sem, null);
        }
        presentSemaphores = new long[0];
        swapchainImages = new long[0];
        swapchain = VK_NULL_HANDLE;
        pendingCount = 0;
        pendingAsyncSession = null;
    }

    @Override
    public void configure(GpuSurface.Configuration config) throws SurfaceException {
        destroySwapchain();
        var vkDevice = device.vkDevice();
        var pd = vkDevice.getPhysicalDevice();
        try (var s = MemoryStack.stackPush()) {
            var caps = VkSurfaceCapabilitiesKHR.calloc(s);
            int r = vkGetPhysicalDeviceSurfaceCapabilitiesKHR(pd, surface, caps);
            if (r < 0) throw new SurfaceException("Failed to query surface capabilities: " + r);
            int w = config.width(), h = config.height();
            if (w < caps.minImageExtent().width() || w > caps.maxImageExtent().width()
                    || h < caps.minImageExtent().height() || h > caps.maxImageExtent().height()) {
                throw new SurfaceException("Surface extent out of bounds: " + w + "x" + h);
            }
            // Request up to 12 swapchain images so 2 in-flight 4x MFG batches + async pacer never stall acquire.
            int minCount = Math.max(12, caps.minImageCount());
            if (caps.maxImageCount() > 0 && minCount > caps.maxImageCount()) {
                minCount = caps.maxImageCount();
            }
            boolean directStorage = asyncComputeCapable && formatSupportsStorage
                    && (caps.supportedUsageFlags() & VK_IMAGE_USAGE_STORAGE_BIT) != 0;
            int usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | (directStorage ? VK_IMAGE_USAGE_STORAGE_BIT : 0);

            boolean reflexLatency = Reflex.isDeviceSupported(vkDevice);
            var ci = VkSwapchainCreateInfoKHR.calloc(s).sType$Default()
                    .surface(surface)
                    .minImageCount(minCount)
                    .imageFormat(swapchainFormat)
                    .imageColorSpace(VK_COLOR_SPACE_SRGB_NONLINEAR_KHR)
                    .imageArrayLayers(1)
                    .imageUsage(usage)
                    .imageSharingMode(asyncComputeCapable ? VK_SHARING_MODE_CONCURRENT : VK_SHARING_MODE_EXCLUSIVE)
                    .preTransform(caps.currentTransform())
                    .compositeAlpha(VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
                    .presentMode(VulkanConst.toVk(config.presentMode()))
                    .clipped(true);
            if (reflexLatency) {
                var latInfo = VkSwapchainLatencyCreateInfoNV.calloc(s).sType$Default().latencyModeEnable(true);
                ci.pNext(latInfo);
            }
            if (asyncComputeCapable) {
                ci.pQueueFamilyIndices(s.ints(graphicsFamily, computeFamily));
            }
            ci.imageExtent().set(w, h);
            var out = s.callocLong(1);
            r = vkCreateSwapchainKHR(vkDevice, ci, null, out);
            if (r < 0) throw new SurfaceException("Failed to create swapchain: " + r);
            swapchain = out.get(0);
            Reflex.onSwapchainCreated(vkDevice, swapchain, reflexLatency);
            swapchainWidth = w;
            swapchainHeight = h;
            swapchainStorageSupported = directStorage;
            fifoMode = (config.presentMode() == GpuSurface.PresentMode.FIFO
                    || config.presentMode() == GpuSurface.PresentMode.FIFO_RELAXED);

            var count = s.ints(0);
            Gpu.check(vkGetSwapchainImagesKHR(vkDevice, swapchain, count, null), "swapchain image count");
            int imgCount = count.get(0);
            var imgs = s.mallocLong(imgCount);
            Gpu.check(vkGetSwapchainImagesKHR(vkDevice, swapchain, count, imgs), "swapchain images");
            swapchainImages = new long[imgCount];
            swapchainViews = new long[directStorage ? imgCount : 0];
            presentSemaphores = new long[imgCount];
            var sci = VkSemaphoreCreateInfo.calloc(s).sType$Default();
            for (int i = 0; i < imgCount; i++) {
                swapchainImages[i] = imgs.get(i);
                Gpu.check(vkCreateSemaphore(vkDevice, sci, null, out), "create present semaphore");
                presentSemaphores[i] = out.get(0);
                if (directStorage) {
                    var vi = VkImageViewCreateInfo.calloc(s).sType$Default()
                            .image(swapchainImages[i]).viewType(VK_IMAGE_VIEW_TYPE_2D).format(swapchainFormat);
                    vi.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                    Gpu.check(vkCreateImageView(vkDevice, vi, null, out), "swapchain image view");
                    swapchainViews[i] = out.get(0);
                }
            }
            swapchainSuboptimal = false;
            swapchainOutOfDate = false;
            eatenException = null;
            pendingCount = 0;
            pendingAsyncSession = null;
            maxSimultaneousAcquire = Math.max(1, imgCount - caps.minImageCount() + 1);
            Config.LOG.info("VoxLumen swapchain | {}x{} | mode={} | {} images (maxAcquire={}) | asyncCompute={} directStorage={}",
                    w, h, config.presentMode(), imgCount, maxSimultaneousAcquire, asyncComputeCapable, directStorage);
        }
    }

    private boolean acquireImage(int slot, long timeoutNs) throws SurfaceException {
        var vkDevice = device.vkDevice();
        long sem = acquireSemaphores[acquireSlot];
        try (var s = MemoryStack.stackPush()) {
            var idx = s.ints(NO_IMAGE);
            // A long blocking WSI call can hold the driver's swapchain lock while the
            // pacing thread needs that same lock to release an image. Yield between short attempts.
            long deadline = System.nanoTime() + timeoutNs;
            int r;
            while (true) {
                // The swapchain is also accessed by the present thread and Reflex. Never
                // block it inside acquire while the pacer still has images to release.
                long slice = pacer.ownedImages() > 0 ? 0L : Math.min(timeoutNs, 1_000_000L);
                FrameGen.QUEUE_LOCK.lock();
                try {
                    r = vkAcquireNextImageKHR(vkDevice, swapchain, slice, sem, VK_NULL_HANDLE, idx);
                } finally {
                    FrameGen.QUEUE_LOCK.unlock();
                }
                if (r != VK_TIMEOUT && r != VK_NOT_READY) break;
                if (swapchainOutOfDate || System.nanoTime() >= deadline) return false;
                java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
            }
            if (r == VK_ERROR_OUT_OF_DATE_KHR) {
                swapchainSuboptimal = true;
                swapchainOutOfDate = true;
                throw new SurfaceException("Swapchain out of date");
            }
            if (r == VK_SUBOPTIMAL_KHR) {
                swapchainSuboptimal = true;
            } else if (r < 0) {
                throw new SurfaceException("vkAcquireNextImageKHR failed: " + r);
            }
            acquireSlot = (acquireSlot + 1) % acquireSemaphores.length;
            int image = idx.get(0);
            pendingImages[slot] = image;
            pendingAcquireSems[slot] = sem;
            pendingPresentSems[slot] = presentSemaphores[image];
            return true;
        }
    }

    @Override
    public void acquireNextTexture() throws SurfaceException {
        if (pacer.takeFailure()) {
            swapchainSuboptimal = swapchainOutOfDate = true;
            throw new SurfaceException("Asynchronous presentation failed");
        }
        if (eatenException != null) {
            var ex = eatenException;
            eatenException = null;
            throw ex;
        }
        if (swapchainOutOfDate || swapchain == VK_NULL_HANDLE) {
            throw new SurfaceException("Swapchain out of date");
        }
        // Allow one outstanding native present. Never queue a chain of stale
        // camera views, even on swapchains with a large frame-generation pool.
        int budget = maxSimultaneousAcquire - 1;
        if (nativeAsync) budget = Math.min(1, budget);
        if (!pacer.awaitCapacity(budget) || !acquireImage(0, 5_000_000_000L)) {
            swapchainSuboptimal = true;
            swapchainOutOfDate = true;
            throw new SurfaceException("Timed out acquiring swapchain image");
        }
        pendingCount = 1;
        pendingAsyncSession = null;
        pendingReadyTimeline = 0L;
        pendingStageSeqs[0] = 0L;
        if (nativeAsync) pacer.nativeAcquired(nativeValue, reconstructed);
        nativeAsync = false;
    }

    /** Slot 0 already belongs to this frame. Never exceed the WSI acquisition limit. */
    private int acquireBatch(int planned) {
        if (planned <= 1 || !pacer.awaitCapacity(maxSimultaneousAcquire - planned)) return 1;
        int count = 1;
        try {
            while (count < planned && acquireImage(count, ACQUIRE_TIMEOUT_NS)) count++;
        } catch (SurfaceException ex) {
            eatenException = ex;
        }
        return count;
    }

    private void recordBlit(VulkanCommandEncoder encoder, long srcImage, int srcW, int srcH,
                            int dstImageIndex, long acquireSem, long readyTimeline, long stageSeq) {
        long dstImage = swapchainImages[dstImageIndex];
        int w = Math.min(swapchainWidth, srcW);
        int h = Math.min(swapchainHeight, srcH);
        var cmd = encoder.allocateAndBeginTransientCommandBuffer();
        try (var s = MemoryStack.stackPush()) {
            // The layout transition itself must follow the matching acquire wait stage.
            var toTransfer = VkImageMemoryBarrier2.calloc(1, s).sType$Default()
                    .srcStageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR).srcAccessMask(0L)
                    .dstStageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR).dstAccessMask(VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                    .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(dstImage);
            toTransfer.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            vkCmdPipelineBarrier2KHR(cmd, VkDependencyInfo.calloc(s).sType$Default().pImageMemoryBarriers(toTransfer));

            var blit = VkImageBlit.calloc(1, s);
            blit.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            blit.srcOffsets(0).set(0, 0, 0);
            blit.srcOffsets(1).set(w, h, 1);
            blit.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            // Match RenderPearl's VulkanGpuSurface Y-flip orientation.
            blit.dstOffsets(0).set(0, h, 0);
            blit.dstOffsets(1).set(w, 0, 1);
            vkCmdBlitImage(cmd, srcImage, VK_IMAGE_LAYOUT_GENERAL,
                    dstImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blit, VK_FILTER_NEAREST);

            var toPresent = VkImageMemoryBarrier2.calloc(1, s).sType$Default()
                    .srcStageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR).srcAccessMask(VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                    .dstStageMask(VK_PIPELINE_STAGE_2_NONE_KHR).dstAccessMask(0L)
                    .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(dstImage);
            toPresent.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            vkCmdPipelineBarrier2KHR(cmd, VkDependencyInfo.calloc(s).sType$Default().pImageMemoryBarriers(toPresent));
        }
        Gpu.check(vkEndCommandBuffer(cmd), "end surface blit");
        encoder.waitSemaphore(acquireSem, 0L, VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR);
        encoder.execute(cmd);
        encoder.signalSemaphore(presentSemaphores[dstImageIndex], 0L, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
        if (readyTimeline != 0L && stageSeq > 0L) {
            encoder.signalSemaphore(readyTimeline, stageSeq, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
        }
    }

    private boolean presentFromPacer(long sc, int imageIndex, long waitSemaphore, long presentId, long frameId) {
        if (sc == VK_NULL_HANDLE || sc != swapchain || swapchainOutOfDate) return false;
        return presentImage(sc, imageIndex, waitSemaphore, presentId, frameId);
    }

    private boolean presentImage(long sc, int imageIndex, long waitSemaphore, long presentId, long frameId) {
        try (var s = MemoryStack.stackPush()) {
            var info = VkPresentInfoKHR.calloc(s).sType$Default()
                    .pWaitSemaphores(s.longs(waitSemaphore))
                    .swapchainCount(1)
                    .pSwapchains(s.longs(sc))
                    .pImageIndices(s.ints(imageIndex));
            if (presentId > 0L) {
                var pid = VkPresentIdKHR.calloc(s).sType$Default().pPresentIds(s.longs(presentId));
                info.pNext(pid);
            }
            Reflex.presentMarker(frameId, true, true);
            int r;
            FrameGen.QUEUE_LOCK.lock();
            try {
                r = vkQueuePresentKHR(presentQueue, info);
            } finally {
                FrameGen.QUEUE_LOCK.unlock();
                Reflex.presentMarker(frameId, true, false);
            }
            if (r == VK_ERROR_OUT_OF_DATE_KHR) {
                swapchainSuboptimal = true;
                swapchainOutOfDate = true;
                eatenException = new SurfaceException("Failed to present image, swapchain out of date");
                return false;
            }
            if (r == VK_SUBOPTIMAL_KHR) {
                swapchainSuboptimal = true;
            } else if (r < 0) {
                swapchainSuboptimal = swapchainOutOfDate = true;
                eatenException = new SurfaceException("vkQueuePresentKHR failed: " + r);
                Config.LOG.warn("vkQueuePresentKHR returned {}", r);
                return false;
            }
            return true;
        }
    }

    @Override
    public void blitFromTexture(CommandEncoderBackend commandEncoder, GpuTextureView textureView) {
        if (pendingCount == 0 || swapchainOutOfDate) return;
        var encoder = (VulkanCommandEncoder) commandEncoder;
        var srcTex = (VulkanGpuTexture) textureView.texture();
        long srcImage = srcTex.vkImage();
        int srcW = textureView.getWidth(0);
        int srcH = textureView.getHeight(0);

        var session = FrameGen.currentSession();
        int maxAdditional = Math.max(0, Math.min(MAX_BATCH - 1, maxSimultaneousAcquire - 1));
        if (session != null && session.hasPendingFrame() && session.width == srcW && session.height == srcH && maxAdditional > 0) {
            int requestedMult = Math.min(FrameGen.currentMultiplier(), maxAdditional + 1);

            if (session.asyncCompute) {
                // The graphics submit only needs the HUD snapshot. Holding it up for all four
                // swapchain images prevents frame N+1 from overlapping frame N's interpolation.
                pendingOutputCount = session.plannedOutputCount(requestedMult);
                pendingAsyncSlot = session.lastCapturedSlot();
                pendingAsyncSeq = session.prepareAsyncHandoff(encoder, srcImage);
                pendingAsyncSession = session;
                pendingReadyTimeline = session.presentReadySem;
                return;
            }

            // Single-queue fallback path (GPUs without a separate compute queue family)
            var fgCmd = encoder.allocateAndBeginTransientCommandBuffer();
            int generatedCount = session.generate(fgCmd, srcImage, requestedMult);
            Gpu.check(vkEndCommandBuffer(fgCmd), "end frame generation");
            encoder.execute(fgCmd);

            if (generatedCount > 0) {
                int planned = Math.min(generatedCount + 1, maxAdditional + 1);
                int extraAcquired = acquireBatch(planned) - 1;
                pendingReadyTimeline = session.presentReadySem;
                for (int i = 0; i < extraAcquired; i++) {
                    long seq = session.nextStageSequence();
                    pendingStageSeqs[i] = seq;
                    recordBlit(encoder, session.generated[i].image, srcW, srcH,
                            pendingImages[i], pendingAcquireSems[i], pendingReadyTimeline, seq);
                }
                long realSeq = session.nextStageSequence();
                pendingStageSeqs[extraAcquired] = realSeq;
                recordBlit(encoder, srcImage, srcW, srcH,
                        pendingImages[extraAcquired], pendingAcquireSems[extraAcquired], pendingReadyTimeline, realSeq);
                pendingCount = extraAcquired + 1;
                return;
            }
        }
        var config = Config.current();
        // Reconstruction precedes the same final blit and semaphore signal
        // as native resolution. Both can overlap presentation with recording.
        var worldFrame = FrameGen.consumeNativeWorld();
        if (worldFrame != FrameGen.NativeFrame.NONE && session == null && config.frameGen() == FrameGen.Backend.OFF && !fifoMode
                && maxSimultaneousAcquire > 1 && presentQueue.address() != device.graphicsQueue().vkQueue().address()) {
            if (nativeReady == 0L && !nativeUnavailable) {
                try {
                    nativeReady = FrameGen.Session.createTimelineSemaphore(device.vkDevice());
                } catch (RuntimeException ex) {
                    nativeUnavailable = true;
                    Config.LOG.warn("Native presentation timeline unavailable, presenting synchronously", ex);
                }
            }
            if (nativeReady != 0L) {
                nativeAsync = true;
                reconstructed = config.upscaler() != Upscaler.Backend.NATIVE && config.reconstruction() != Reconstruction.NATIVE;
                pendingReadyTimeline = nativeReady;
                pendingStageSeqs[0] = ++nativeValue;
            }
        }
        recordBlit(encoder, srcImage, srcW, srcH, pendingImages[0], pendingAcquireSems[0],
                pendingReadyTimeline, pendingStageSeqs[0]);
        // Keep scene recording parallel. Only order the next submit behind
        // the previous image on drivers where the two repeatedly interfere.
        canOrder = nativeAsync && reconstructed && worldFrame == FrameGen.NativeFrame.RECONSTRUCTED
                && config.reflex() == Reflex.Mode.OFF;
        if (canOrder && pacer.orderPresentFirst()) {
            pacer.awaitCapacity(0);
        }
        pendingCount = 1;
    }

    @Override
    public void present() {
        int count = pendingCount;
        var asyncSession = pendingAsyncSession;
        long asyncSeq = pendingAsyncSeq;
        int asyncSlot = pendingAsyncSlot;
        long readyTimeline = pendingReadyTimeline;
        pendingCount = 0;
        pendingAsyncSession = null;
        if (count <= 0 || swapchain == VK_NULL_HANDLE) return;

        // RenderPearl has submitted graphicsReadySem by now. Wait for free WSI images
        // while the GPU renders the world, keeping the previous batch evenly spaced.
        if (asyncSession != null) {
            asyncSession.graphicsSubmitted();
            count = acquireBatch(pendingOutputCount);
        }
        // Keep at most one reconstructed image in the worker, including
        // transitions between overlapping and ordered queue submissions.
        boolean returned = nativeAsync && reconstructed && pacer.awaitCapacity(0);
        pacer.observePresent(returned && canOrder);
        if (count == 1 && !nativeAsync && pacer.hasPending()) pacer.flushAndWait();
        long frameId = Reflex.claimFrameId();
        // The game's present ends when work is handed off. VK_NV_low_latency2 attributes every
        // subsequent vkQueuePresentKHR (including the delayed real image) to this same frame.
        Reflex.presentMarker(frameId, false, true);
        try {
            int generated = count - 1;
            if (asyncSession != null) {
                generated = asyncSession.submitAsyncCompute(asyncSlot, asyncSeq, swapchainImages, swapchainViews,
                        swapchainStorageSupported, swapchainFormat, swapchainWidth, swapchainHeight,
                        pendingImages, pendingAcquireSems, presentSemaphores, count, pendingStageSeqs, frameId);
            }
            if (count > 1 || nativeAsync) {
                pacer.enqueue(swapchain, pendingImages, pendingPresentSems, readyTimeline,
                        pendingStageSeqs, frameId, count, generated, fifoMode);
            } else if (presentImage(swapchain, pendingImages[0], pendingPresentSems[0],
                    Reflex.presentationId(frameId, 0), 0L)) {
                FrameGen.recordPresented(1, 0);
            }
        } finally {
            Reflex.presentMarker(frameId, false, false);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        FrameGen.unregisterPacerFlusher(pacerFlusher);
        pacer.close();
        destroySwapchain();
        var vkDevice = device.vkDevice();
        FrameGen.releaseQueues(device.graphicsQueue().vkQueue());
        if (nativeReady != 0) vkDestroySemaphore(vkDevice, nativeReady, null);
        Reflex.onDeviceDestroyed(vkDevice);
        for (int i = 0; i < acquireSemaphores.length; i++) {
            if (acquireSemaphores[i] != VK_NULL_HANDLE) {
                vkDestroySemaphore(vkDevice, acquireSemaphores[i], null);
                acquireSemaphores[i] = VK_NULL_HANDLE;
            }
        }
        if (surface != VK_NULL_HANDLE) {
            vkDestroySurfaceKHR(device.instance().vkInstance(), surface, null);
        }
    }
}
