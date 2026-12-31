package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import java.util.List;
import java.util.Locale;
import static org.lwjgl.vulkan.NVLowLatency2.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Native Vulkan NVIDIA Reflex low-latency integration via VK_NV_low_latency2 + VK_KHR_present_id.
 *
 * Works natively on Windows and Linux with zero external vendor DLLs:
 * - Sleeps the render thread via vkLatencySleepNV + timeline semaphore before simulation/input sampling.
 * - Tags out-of-band async compute FG queue (VK_OUT_OF_BAND_QUEUE_TYPE_RENDER_NV) so the driver does not
 *   misattribute async FG compute work to the next real frame's GPU budget.
 * - Each simulation has one Reflex ID. All delayed presents in its batch use that same ID.
 *   VK_KHR_present_id has a separate monotonically increasing sequence per swapchain image presentation.
 *
 * Lock order: LOCK first, then FrameGen.QUEUE_LOCK. The blocking vkWaitSemaphores sleep runs outside both locks
 * so FrameGenPacer can continue presenting paced frames while the render thread sleeps.
 */
public final class Reflex {
    public enum Mode {
        OFF("Off"),
        ON("On"),
        ON_BOOST("Boost");

        private static final List<Mode> ALL = List.of(values());
        private static final List<Mode> DLSS = List.of(ON, ON_BOOST);
        private static final List<Mode> FSR = List.of(OFF);
        final String label;

        Mode(String label) {
            this.label = label;
        }

        static List<Mode> choices(FrameGen.Backend generator) {
            return switch (generator) {
                case OFF -> ALL;
                case DLSS_FG -> DLSS;
                case FSR_FG -> FSR;
            };
        }

        // Config retains the user's independent preference across FG changes.
        Mode forGenerator(FrameGen.Backend generator) {
            var modes = choices(generator);
            return modes.contains(this) ? this : modes.getFirst();
        }

        public static Mode parse(String s) {
            if (s != null && !s.isBlank()) {
                try { return valueOf(s.strip().toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException ignored) {}
            }
            return ON;
        }
    }

    private static final int PACING_WARMUP_FRAMES = 3;
    private static final long SLEEP_TIMEOUT_NS = 250_000_000L;

    private static final Object LOCK = new Object();

    private static VkDevice device;
    private static boolean supported;
    private static boolean broken;
    private static long swapchain;
    private static boolean swapchainLatencyEnabled;

    private static long sleepSemaphore;
    private static long sleepValue;
    private static boolean sleepTimedOut;

    private static long framePresentId;
    private static long claimedFramePresentId;
    private static volatile long submissionPresentId;
    private static volatile boolean handlesLimit;

    private static VkQueue notifiedOutOfBandQueue;
    private static int warmupRemaining;

    private static boolean appliedValid;
    private static long appliedSwapchain;
    private static boolean appliedLowLatency;
    private static boolean appliedBoost;
    private static int appliedIntervalUs;

    private Reflex() {}

    /** True when the VkDevice has both VK_NV_low_latency2 and VK_KHR_present_id enabled. */
    public static boolean isDeviceSupported(VkDevice vkDevice) {
        if (vkDevice == null) return false;
        var caps = vkDevice.getCapabilities();
        return caps.VK_NV_low_latency2 && caps.VK_KHR_present_id && caps.vkSetLatencySleepModeNV != 0L;
    }

    public static boolean isSupported() {
        synchronized (LOCK) {
            return supported && !broken && device != null && swapchain != VK_NULL_HANDLE && swapchainLatencyEnabled;
        }
    }

    /** True when Reflex is actively enforcing the user's frame-rate limit via vkLatencySleepNV. */
    public static boolean handlesFrameLimit() {
        return handlesLimit;
    }

    /** Lock-free read for QueueSubmitMixin to attach VkLatencySubmissionPresentIdNV on graphics submits. */
    public static long currentSubmissionPresentId() {
        return submissionPresentId;
    }

    static void onSwapchainCreated(VkDevice vkDevice, long handle, boolean latencyModeEnabled) {
        synchronized (LOCK) {
            if (device != null && device != vkDevice) {
                destroySleepSemaphoreLocked();
                notifiedOutOfBandQueue = null;
            }
            device = vkDevice;
            supported = isDeviceSupported(vkDevice);
            swapchain = handle;
            swapchainLatencyEnabled = supported && latencyModeEnabled;
            appliedValid = false;
            appliedSwapchain = VK_NULL_HANDLE;
            claimedFramePresentId = 0L;
            warmupRemaining = PACING_WARMUP_FRAMES;
            handlesLimit = false;
            if (swapchainLatencyEnabled) {
                Config.LOG.info("VoxLumen | NVIDIA Reflex (VK_NV_low_latency2) active on swapchain");
            }
        }
    }

    static void onSwapchainDestroyed(long handle) {
        // The pacer has drained before teardown. Finish any early-returned driver request
        // while the swapchain still exists and without holding the marker lock.
        VkDevice pendingDevice;
        long sem, value;
        synchronized (LOCK) {
            if (swapchain != handle) return;
            pendingDevice = device;
            sem = sleepSemaphore;
            value = sleepValue;
        }
        if (value != 0 && pendingDevice != null) {
            int result = FrameGen.Session.waitTimeline(pendingDevice, sem, value, 5_000_000_000L);
            if (result != VK_ERROR_DEVICE_LOST) Gpu.check(result, "retire Reflex sleep");
        }
        synchronized (LOCK) {
            if (swapchain == handle) {
                swapchain = VK_NULL_HANDLE;
                swapchainLatencyEnabled = false;
                appliedValid = false;
                appliedSwapchain = VK_NULL_HANDLE;
                submissionPresentId = 0L;
                handlesLimit = false;
            }
        }
    }

    static void onDeviceDestroyed(VkDevice vkDevice) {
        synchronized (LOCK) {
            if (device == vkDevice || vkDevice == null) {
                destroySleepSemaphoreLocked();
                device = null;
                supported = false;
                broken = false;
                swapchain = VK_NULL_HANDLE;
                swapchainLatencyEnabled = false;
                appliedValid = false;
                appliedSwapchain = VK_NULL_HANDLE;
                framePresentId = 0L;
                claimedFramePresentId = 0L;
                submissionPresentId = 0L;
                handlesLimit = false;
                notifiedOutOfBandQueue = null;
            }
        }
    }

    /** VK_NV_low_latency2 applies minimumIntervalUs between swapchain presents, including
     * generated images. Scaling the interval again would divide the target FPS twice. */
    static int computeMinimumIntervalUs(int framerateLimit) {
        if (framerateLimit <= 0 || framerateLimit >= 260) return 0;
        return Math.ceilDiv(1_000_000, framerateLimit);
    }

    /** Keep a fifth of the smoothed world GPU time for preparing the next submission.
     * Without GPU timestamps, only the actual graphics timeline bounds the driver's delay. */
    static long inputWaitNs(long worldNs, long elapsedNs, long maxNs) {
        if (worldNs <= 0) return maxNs;
        long lead = worldNs / 5;
        return Math.clamp(worldNs - lead - Math.max(0L, elapsedNs), 0L, maxNs);
    }

    // Preserve explicit frame caps. An uncapped driver stall should not
    // block input for a quarter of a second before we can poll its signal.
    static long driverWaitNs(int intervalUs) {
        return intervalUs == 0 ? 50_000_000L : SLEEP_TIMEOUT_NS + intervalUs * 1000L;
    }

    /** Arm at most one driver sleep. An early graphics wake can leave it outstanding. */
    private static boolean armSleepLocked() {
        if (!ensureSleepSemaphoreLocked()) return false;
        try (var s = MemoryStack.stackPush()) {
            if (sleepValue > 0) {
                var value = s.callocLong(1);
                int status = vkGetSemaphoreCounterValue(device, sleepSemaphore, value);
                if (status != VK_SUCCESS) {
                    failLocked("vkGetSemaphoreCounterValue", status);
                    return false;
                }
                if (value.get(0) < sleepValue) {
                    // Only wait again after an early FG wake. A timed-out
                    // request stays in flight until the driver signals it.
                    if (sleepTimedOut) handlesLimit = false;
                    return !sleepTimedOut;
                }
            }
            long next = sleepValue + 1;
            var info = VkLatencySleepInfoNV.calloc(s).sType$Default().signalSemaphore(sleepSemaphore).value(next);
            int result;
            FrameGen.QUEUE_LOCK.lock();
            try {
                result = vkLatencySleepNV(device, swapchain, info);
            } finally {
                FrameGen.QUEUE_LOCK.unlock();
            }
            if (result != VK_SUCCESS) {
                failLocked("vkLatencySleepNV", result);
                return false;
            }
            sleepValue = next;
            sleepTimedOut = false;
            return true;
        }
    }

    /** Called before input sampling and simulation. Explicit FPS caps retain the full driver wait. */
    public static void onFrameStart(Mode preference, int framerateLimit, int fgOutputMultiplier) {
        // Use the live session. Menus, missing libraries, offline rendering and
        // failed sessions can all leave a configured generator inactive.
        var session = fgOutputMultiplier > 1 ? FrameGen.currentSession() : null;
        Mode mode = session != null && session.available() ? preference.forGenerator(session.backend) : preference;
        long semToWait = 0L;
        long valToWait = 0L;
        VkDevice devToWait = null;
        int intervalUs;

        synchronized (LOCK) {
            if (!enabledLocked()) {
                submissionPresentId = 0L;
                handlesLimit = false;
                return;
            }
            boolean wantLowLatency = (mode != Mode.OFF);
            boolean wantBoost = (mode == Mode.ON_BOOST);
            intervalUs = wantLowLatency ? computeMinimumIntervalUs(framerateLimit) : 0;
            if (!applySleepModeLocked(wantLowLatency, wantBoost, intervalUs)) {
                submissionPresentId = 0L;
                handlesLimit = false;
                return;
            }
            handlesLimit = wantLowLatency && intervalUs > 0;
            if (!wantLowLatency) {
                submissionPresentId = 0L;
                return;
            }
            framePresentId++;
            submissionPresentId = framePresentId;

            if (warmupRemaining > 0) {
                warmupRemaining--;
            } else if (armSleepLocked()) {
                semToWait = sleepSemaphore;
                valToWait = sleepValue;
                devToWait = device;
            }
        }

        // Do not hold either lock across a host wait. FG may have additional presentations
        // pending for the previous simulation frame on the independent presentation queue.
        if (semToWait != 0L && devToWait != null) {
            var fg = intervalUs == 0 ? session : null;
            if (fg == null || !fg.waitForInput(devToWait, semToWait, valToWait, SLEEP_TIMEOUT_NS)) {
                int result = FrameGen.Session.waitTimeline(devToWait, semToWait, valToWait, driverWaitNs(intervalUs));
                if (result != VK_SUCCESS) {
                    synchronized (LOCK) {
                        if (device == devToWait && sleepSemaphore == semToWait && sleepValue == valToWait) {
                            if (result == VK_TIMEOUT) {
                                sleepTimedOut = true;
                                handlesLimit = false;
                            } else failLocked("vkWaitSemaphores", result);
                        }
                    }
                }
            }
        }

        frameMarker(VK_LATENCY_MARKER_SIMULATION_START_NV);
    }

    public static void onSimulationEndAndRenderStart() {
        frameMarker(VK_LATENCY_MARKER_SIMULATION_END_NV);
        frameMarker(VK_LATENCY_MARKER_RENDERSUBMIT_START_NV);
    }

    public static void onRenderSubmitEnd() {
        frameMarker(VK_LATENCY_MARKER_RENDERSUBMIT_END_NV);
    }

    /** Declares VoxLumen's async compute FG queue as out-of-band once per VkDevice. */
    static void notifyComputeQueueOutOfBand(VkQueue computeQueue) {
        if (computeQueue == null) return;
        synchronized (LOCK) {
            if (!supported || broken || device == null || notifiedOutOfBandQueue == computeQueue) return;
            try (var s = MemoryStack.stackPush()) {
                var info = VkOutOfBandQueueTypeInfoNV.calloc(s).sType$Default()
                        .queueType(VK_OUT_OF_BAND_QUEUE_TYPE_RENDER_NV);
                vkQueueNotifyOutOfBandNV(computeQueue, info);
                notifiedOutOfBandQueue = computeQueue;
            } catch (Throwable t) {
                Config.LOG.warn("vkQueueNotifyOutOfBandNV failed: {}", t.toString());
                notifiedOutOfBandQueue = computeQueue;
            }
        }
    }

    /** Claim one application frame, skipping extra loading-screen presents inside the same tick. */
    static long claimFrameId() {
        synchronized (LOCK) {
            if (!enabledLocked() || !appliedLowLatency || submissionPresentId == 0L
                    || claimedFramePresentId == framePresentId) return 0L;
            claimedFramePresentId = framePresentId;
            return framePresentId;
        }
    }

    /** VK_KHR_present_id must increase even when multiple images share a Reflex frame ID. */
    static long presentationId(long frameId, int index) {
        return frameId > 0 ? (frameId - 1) * FrameGenSurface.MAX_BATCH + index + 1 : 0;
    }

    static void renderSubmitMarker(long presentId, boolean outOfBand, boolean start) {
        if (presentId <= 0L) return;
        int marker = outOfBand
                ? (start ? VK_LATENCY_MARKER_OUT_OF_BAND_RENDERSUBMIT_START_NV : VK_LATENCY_MARKER_OUT_OF_BAND_RENDERSUBMIT_END_NV)
                : (start ? VK_LATENCY_MARKER_RENDERSUBMIT_START_NV : VK_LATENCY_MARKER_RENDERSUBMIT_END_NV);
        emitMarker(presentId, marker);
    }

    static void presentMarker(long presentId, boolean outOfBand, boolean start) {
        if (presentId <= 0L) return;
        int marker = outOfBand
                ? (start ? VK_LATENCY_MARKER_OUT_OF_BAND_PRESENT_START_NV : VK_LATENCY_MARKER_OUT_OF_BAND_PRESENT_END_NV)
                : (start ? VK_LATENCY_MARKER_PRESENT_START_NV : VK_LATENCY_MARKER_PRESENT_END_NV);
        emitMarker(presentId, marker);
    }

    private static void frameMarker(int marker) {
        long id;
        synchronized (LOCK) {
            if (!enabledLocked() || !appliedLowLatency || framePresentId == 0L) return;
            id = framePresentId;
        }
        emitMarker(id, marker);
    }

    private static void emitMarker(long presentId, int marker) {
        synchronized (LOCK) {
            if (!enabledLocked() || !appliedLowLatency || presentId <= 0L) return;
            try (var s = MemoryStack.stackPush()) {
                var info = VkSetLatencyMarkerInfoNV.calloc(s).sType$Default()
                        .presentID(presentId).marker(marker);
                FrameGen.QUEUE_LOCK.lock();
                try {
                    vkSetLatencyMarkerNV(device, swapchain, info);
                } finally {
                    FrameGen.QUEUE_LOCK.unlock();
                }
            }
        }
    }

    private static boolean enabledLocked() {
        return supported && !broken && device != null && swapchain != VK_NULL_HANDLE && swapchainLatencyEnabled;
    }

    private static boolean applySleepModeLocked(boolean lowLatency, boolean boost, int intervalUs) {
        if (appliedValid && appliedSwapchain == swapchain && appliedLowLatency == lowLatency
                && appliedBoost == boost && appliedIntervalUs == intervalUs) {
            return true;
        }
        try (var s = MemoryStack.stackPush()) {
            var info = VkLatencySleepModeInfoNV.calloc(s).sType$Default()
                    .lowLatencyMode(lowLatency)
                    .lowLatencyBoost(boost)
                    .minimumIntervalUs(intervalUs);
            int r;
            FrameGen.QUEUE_LOCK.lock();
            try {
                r = vkSetLatencySleepModeNV(device, swapchain, info);
            } finally {
                FrameGen.QUEUE_LOCK.unlock();
            }
            if (r != VK_SUCCESS) {
                failLocked("vkSetLatencySleepModeNV", r);
                return false;
            }
            appliedValid = true;
            appliedSwapchain = swapchain;
            appliedLowLatency = lowLatency;
            appliedBoost = boost;
            appliedIntervalUs = intervalUs;
            return true;
        }
    }

    private static boolean ensureSleepSemaphoreLocked() {
        if (sleepSemaphore != VK_NULL_HANDLE) return true;
        try (var s = MemoryStack.stackPush()) {
            var type = VkSemaphoreTypeCreateInfo.calloc(s).sType$Default()
                    .semaphoreType(VK_SEMAPHORE_TYPE_TIMELINE).initialValue(0L);
            var ci = VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(type);
            var out = s.callocLong(1);
            int r = vkCreateSemaphore(device, ci, null, out);
            if (r != VK_SUCCESS) {
                failLocked("vkCreateSemaphore (Reflex)", r);
                return false;
            }
            sleepSemaphore = out.get(0);
            sleepValue = 0L;
            return true;
        }
    }

    private static void destroySleepSemaphoreLocked() {
        if (device != null && sleepSemaphore != VK_NULL_HANDLE) {
            vkDestroySemaphore(device, sleepSemaphore, null);
        }
        sleepSemaphore = VK_NULL_HANDLE;
        sleepValue = 0L;
        sleepTimedOut = false;
    }

    private static void failLocked(String op, int vkResult) {
        broken = true;
        handlesLimit = false;
        submissionPresentId = 0L;
        Config.LOG.warn("VoxLumen | {} failed (VkResult={}); disabling NVIDIA Reflex for this session", op, vkResult);
    }
}
