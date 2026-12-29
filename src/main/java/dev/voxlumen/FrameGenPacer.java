package dev.voxlumen;

import org.lwjgl.vulkan.VkDevice;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Dedicated high-priority presentation & frame-pacing thread for Frame Generation.
 *
 * Combines:
 * 1. GPU-timeline anchoring (waits on frame 0's GPU completion timeline on the background thread,
 *    never sleeping on the render thread!).
 * 2. 20% trimmed-mean period estimator over a 20-frame sliding window (immune to GC/chunk spikes).
 * 3. Per-position vkQueuePresentKHR block-time lead compensation (so trailing real-frame presents
 *    hitting mid-frame GPU contention start early and hit the display compositor on an even cadence).
 * 4. Smooth backlog catch-up (3/4 or 1/2 interval) instead of bursting when GPU finishes early.
 * 5. One Reflex frame per batch with a distinct VkPresentIdKHR for each image.
 */
final class FrameGenPacer implements AutoCloseable {
    private static final int PERIOD_WINDOW = 20;
    private static final double TRIM_FRACTION = 0.20;
    private static final int MAX_TRACKED_BATCH = 6;
    private static final long BLOCK_AVG_DIVISOR = 16L;
    private static final long MIN_BLOCK_CAP_NS = 1_000_000L;
    private static final long FINAL_SPIN_WINDOW_NS = 480_000L;

    @FunctionalInterface
    interface Presenter {
        boolean present(long swapchain, int imageIndex, long waitSemaphore, long presentId, long frameId);
    }

    interface TimelineSync {
        void waitValue(long semaphore, long value, long timeoutNs);
        boolean isSignaled(long semaphore, long value);

        static TimelineSync forDevice(VkDevice device) {
            return new TimelineSync() {
                @Override public void waitValue(long semaphore, long value, long timeoutNs) {
                    FrameGen.Session.waitTimeline(device, semaphore, value, timeoutNs);
                }
                @Override public boolean isSignaled(long semaphore, long value) {
                    return FrameGen.Session.isTimelineSignaled(device, semaphore, value);
                }
            };
        }
    }

    static final class Batch {
        final long swapchain;
        final int[] images;
        final long[] presentSems;
        final long readyTimeline;
        final long[] stageSeqs;
        final long frameId;
        final int count, generated;
        int released;
        final boolean fifoMode;
        final long fallbackRealNs;

        Batch(long swapchain, int[] images, long[] presentSems, long readyTimeline,
              long[] stageSeqs, long frameId, int count, int generated, boolean fifoMode, long fallbackRealNs) {
            this.swapchain = swapchain;
            this.images = images;
            this.presentSems = presentSems;
            this.readyTimeline = readyTimeline;
            this.stageSeqs = stageSeqs;
            this.frameId = frameId;
            this.count = count;
            this.generated = generated;
            this.fifoMode = fifoMode;
            this.fallbackRealNs = fallbackRealNs;
        }
    }

    private final TimelineSync timelineSync;
    private final Presenter presenter;
    private final Object lock = new Object();
    private final ArrayDeque<Batch> queue = new ArrayDeque<>(4);
    private final AtomicInteger ownedImages = new AtomicInteger();
    private Thread worker;
    private volatile boolean flushing, closed;
    private volatile long acquiredAfterNative;
    private long waitForGraphics;
    private boolean busy, failed;

    boolean takeFailure() {
        synchronized (lock) {
            boolean result = failed;
            failed = false;
            return result;
        }
    }

    // Pacing state (owned exclusively by worker thread)
    private final ArrayDeque<Long> recentGpuPeriods = new ArrayDeque<>(PERIOD_WINDOW + 1);
    private final long[] sortScratch = new long[PERIOD_WINDOW];
    private final long[][] presentBlockAvgNs = newBlockAverages();
    private long prevBatchReadyNs;
    private long nextDeadlineNs;
    private int prevBatchCount = -1;
    private long prevSwapchain;

    // Render-thread fallback interval estimate
    private long lastEnqueueNs;
    private long emaSubmitIntervalNs = 11_000_000L;
    private volatile long singlePresentNs;
    private volatile boolean observeReconstructed;
    private boolean orderPresentFirst;
    private int longPresents;

    // The render thread samples the previous present only after its image
    // has been returned. A slow present can otherwise run behind the next
    // graphics submit, alternating late images with already-complete ones.
    void observePresent(boolean reconstructed) {
        if (!observeReconstructed || !reconstructed) {
            longPresents = 0;
            orderPresentFirst = false;
        } else {
            updatePresentOrder(singlePresentNs, emaSubmitIntervalNs);
        }
        observeReconstructed = reconstructed;
    }

    void updatePresentOrder(long elapsed, long interval) {
        // Count repeated stalls, then require sustained low cost to resume overlap.
        if (elapsed >= interval / 3) {
            longPresents = Math.min(4, longPresents + 2);
            if (longPresents == 4) orderPresentFirst = true;
        } else if (elapsed <= interval / 10 && longPresents > 0) {
            if (--longPresents == 0) orderPresentFirst = false;
        }
    }

    boolean orderPresentFirst() {
        return orderPresentFirst;
    }

    FrameGenPacer(VkDevice device, Presenter presenter) {
        this(TimelineSync.forDevice(device), presenter);
    }

    FrameGenPacer(TimelineSync timelineSync, Presenter presenter) {
        this.timelineSync = timelineSync;
        this.presenter = presenter;
    }

    private static long[][] newBlockAverages() {
        long[][] a = new long[MAX_TRACKED_BATCH + 1][];
        for (int sz = 0; sz <= MAX_TRACKED_BATCH; sz++) {
            a[sz] = new long[sz];
            Arrays.fill(a[sz], -1L);
        }
        return a;
    }

    int ownedImages() {
        return ownedImages.get();
    }

    boolean hasPending() {
        synchronized (lock) {
            return busy || !queue.isEmpty() || ownedImages.get() > 0;
        }
    }

    private void ensureStartedLocked() {
        if (worker != null || closed) return;
        worker = new Thread(this::runLoop, "VoxLumen-FG-Present");
        worker.setDaemon(true);
        worker.setPriority(Thread.MAX_PRIORITY);
        worker.start();
    }

    /** Enqueues a batch without waiting on GPU work. */
    void enqueue(long swapchain, int[] images, long[] presentSems, long readyTimeline,
                 long[] stageSeqs, long frameId, int count, int generated, boolean fifoMode) {
        if (count < 1 || generated < 0 || generated >= count) throw new IllegalArgumentException("Invalid FG batch");
        long now = System.nanoTime();
        if (lastEnqueueNs != 0L) {
            long dt = Math.clamp(now - lastEnqueueNs, 1_500_000L, 100_000_000L);
            emaSubmitIntervalNs = (long) (emaSubmitIntervalNs * 0.8 + dt * 0.2);
        }
        lastEnqueueNs = now;

        int[] imgCopy = new int[count];
        long[] semCopy = new long[count];
        long[] seqCopy = new long[count];
        System.arraycopy(images, 0, imgCopy, 0, count);
        System.arraycopy(presentSems, 0, semCopy, 0, count);
        System.arraycopy(stageSeqs, 0, seqCopy, 0, count);

        var batch = new Batch(swapchain, imgCopy, semCopy, readyTimeline, seqCopy, frameId,
                count, generated, fifoMode, emaSubmitIntervalNs);
        ownedImages.addAndGet(count);
        synchronized (lock) {
            ensureStartedLocked();
            queue.addLast(batch);
            lock.notifyAll();
        }
        if (worker != null) LockSupport.unpark(worker);
    }

    /** Await the next natural present instead of bursting earlier images to make room. */
    boolean awaitCapacity(int maxOwned) {
        if (ownedImages.get() <= maxOwned) return true;
        synchronized (lock) {
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (ownedImages.get() > maxOwned && !closed) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                try {
                    java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(lock, remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return !closed;
        }
    }

    /** Presents all queued swapchain images immediately and waits until the pacer is completely idle. */
    void flushAndWait() {
        synchronized (lock) {
            if (worker == null) return;
            flushing = true;
            lock.notifyAll();
            LockSupport.unpark(worker);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while ((busy || !queue.isEmpty() || ownedImages.get() > 0) && !closed) {
                long remMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) break;
                try {
                    lock.wait(Math.min(remMs, 10L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            flushing = false;
        }
    }

    private boolean shouldExpedite() {
        return flushing || closed;
    }

    /** Counts how many future batches are already GPU-ready (true presentation backlog). */
    private int readyBacklogCount() {
        int qSize;
        Batch next;
        synchronized (lock) {
            qSize = queue.size();
            next = queue.peekFirst();
        }
        if (qSize >= 2) return qSize;
        if (next != null && next.readyTimeline != 0L && next.stageSeqs[0] > 0L
                && timelineSync.isSignaled(next.readyTimeline, next.stageSeqs[0])) {
            return 1;
        }
        return 0;
    }

    private void waitUntil(long deadlineNs) {
        while (!shouldExpedite()) {
            long rem = deadlineNs - System.nanoTime();
            if (rem <= 0L) break;
            if (rem > FINAL_SPIN_WINDOW_NS + 60_000L) {
                LockSupport.parkNanos(Math.min(rem - FINAL_SPIN_WINDOW_NS, 1_000_000L));
            } else {
                Thread.onSpinWait();
            }
        }
    }

    private void resetEstimator() {
        recentGpuPeriods.clear();
        prevBatchReadyNs = 0L;
        nextDeadlineNs = 0L;
    }

    private long recordAndEstimatePeriod(long readyNs, long fallbackNs) {
        if (prevBatchReadyNs != 0L) {
            long dt = readyNs - prevBatchReadyNs;
            if (dt >= 1_000_000L && dt <= 200_000_000L) {
                recentGpuPeriods.addLast(dt);
                while (recentGpuPeriods.size() > PERIOD_WINDOW) recentGpuPeriods.removeFirst();
            } else {
                recentGpuPeriods.clear();
            }
        }
        prevBatchReadyNs = readyNs;
        int n = recentGpuPeriods.size();
        if (n == 0) return fallbackNs;
        int idx = 0;
        for (long v : recentGpuPeriods) sortScratch[idx++] = v;
        Arrays.sort(sortScratch, 0, n);
        int trim = (int) Math.floor(n * TRIM_FRACTION);
        int lo = (trim * 2 < n) ? trim : 0;
        int hi = (trim * 2 < n) ? (n - trim) : n;
        long sum = 0L;
        for (int i = lo; i < hi; i++) sum += sortScratch[i];
        return sum / Math.max(1, hi - lo);
    }

    private void recordPresentBlock(int batchSize, int pos, long blockedNs, long stepNs) {
        if (batchSize < 1 || batchSize > MAX_TRACKED_BATCH || pos < 0 || pos >= batchSize) return;
        long sample = Math.clamp(blockedNs, 0L, Math.max(stepNs, MIN_BLOCK_CAP_NS));
        long[] avg = presentBlockAvgNs[batchSize];
        long prev = avg[pos];
        avg[pos] = (prev < 0L) ? sample : prev + (sample - prev) / BLOCK_AVG_DIVISOR;
    }

    long presentLeadNs(int batchSize, int pos, long stepNs) {
        if (pos <= 0 || batchSize > MAX_TRACKED_BATCH || pos >= batchSize) return 0L;
        long[] avg = presentBlockAvgNs[batchSize];
        if (avg[0] < 0L || avg[pos] < 0L) return 0L;
        return Math.clamp(avg[pos] - avg[0], 0L, stepNs / 2L);
    }

    private void runLoop() {
        while (true) {
            Batch batch;
            boolean waited;
            synchronized (lock) {
                waited = queue.isEmpty();
                while (queue.isEmpty() && !closed) {
                    busy = false;
                    lock.notifyAll();
                    try {
                        lock.wait();
                    } catch (InterruptedException ignored) {}
                }
                if (closed && queue.isEmpty()) {
                    busy = false;
                    lock.notifyAll();
                    return;
                }
                batch = queue.removeFirst();
                busy = true;
            }
            try {
                processBatch(batch, waited);
            } catch (Throwable t) {
                // Ask the surface to replace this swapchain. Do not strand its acquisition budget.
                synchronized (lock) {
                    failed = true;
                    ownedImages.addAndGet(batch.released - batch.count);
                }
                resetEstimator();
                Config.LOG.warn("FrameGen pacer error: {}", t.toString());
            } finally {
                synchronized (lock) {
                    if (queue.isEmpty()) {
                        busy = false;
                    }
                    lock.notifyAll();
                }
            }
        }
    }

    private boolean present(Batch b, int i) {
        boolean measured = b.count == 1 && observeReconstructed;
        long start = measured ? System.nanoTime() : 0L;
        boolean ok = presenter.present(b.swapchain, b.images[i], b.presentSems[i],
                Reflex.presentationId(b.frameId, i), b.frameId);
        if (measured) singlePresentNs = ok ? System.nanoTime() - start : 0L;
        // After an evaluation error the remaining acquired images still have to be returned.
        // They contain copies of the real frame and must not inflate the FPS counters.
        if (ok && (i < b.generated || i == b.count - 1)) {
            FrameGen.recordPresented(1, i < b.generated ? 1 : 0);
        }
        b.released++;
        ownedImages.decrementAndGet();
        notifyOwnedChanged();
        return ok;
    }

    // Native frames can enter WSI after acquire. For reconstructed frames
    // the render thread can also record the next frame while we wait for
    // its predecessor's blit, outside the driver presentation lock.
    void nativeAcquired(long sequence, boolean reconstructed) {
        if (reconstructed) waitForGraphics = sequence;
        acquiredAfterNative = sequence;
        if (worker != null) LockSupport.unpark(worker);
    }

    private void nativeHandoff(Batch b) {
        long sequence = b.stageSeqs[0];
        long deadline = System.nanoTime() + 4_000_000L;
        while (acquiredAfterNative < sequence && !shouldExpedite()) {
            long left = deadline - System.nanoTime();
            if (left <= 0L) break;
            LockSupport.parkNanos(left);
        }
        // Paused or minimized clients may have no next acquisition. The
        // binary semaphore protects the image even on timeout.
        if (acquiredAfterNative < sequence || waitForGraphics == sequence)
            timelineSync.waitValue(b.readyTimeline, sequence, 500_000_000L);
    }

    private void processBatch(Batch b, boolean waited) {
        if (b.count == 1 && b.readyTimeline != 0L && b.stageSeqs[0] > 0L) nativeHandoff(b);
        if (b.fifoMode || b.count <= 1) {
            // In FIFO (VSync ON) mode, the WSI FIFO queue naturally paces 1 frame per VBlank without dropping frames.
            for (int i = 0; i < b.count; i++) present(b, i);
            resetEstimator();
            prevBatchCount = b.count;
            prevSwapchain = b.swapchain;
            return;
        }

        if (prevBatchCount != b.count || prevSwapchain != b.swapchain) {
            resetEstimator();
            prevBatchCount = b.count;
            prevSwapchain = b.swapchain;
        }

        // Wait on the Present Thread (never render thread!) until GPU completes frame 0 of this batch.
        if (b.readyTimeline != 0L && b.stageSeqs[0] > 0L) {
            timelineSync.waitValue(b.readyTimeline, b.stageSeqs[0], 500_000_000L);
        }
        long readyNs = System.nanoTime();
        long estPeriodNs = recordAndEstimatePeriod(readyNs, b.fallbackRealNs);

        // Smooth backlog catch-up: shorten step to 3/4 (1 ready batch behind) or 1/2 (>=2 behind)
        // instead of collapsing the batch into a burst.
        long baseStepNs = Math.clamp((long) ((estPeriodNs * 0.96) / b.count), 400_000L, 40_000_000L);
        int backlog = readyBacklogCount();
        long stepNs = backlog <= 0 ? baseStepNs
                : (backlog == 1 ? (baseStepNs * 3L) / 4L : Math.max(400_000L, baseStepNs / 2L));

        // Anchor deadline cleanly; if GPU arrived slightly ahead of prior cadence, preserve smooth spacing.
        if (waited || nextDeadlineNs == 0L || (readyNs - nextDeadlineNs) > stepNs) {
            nextDeadlineNs = readyNs;
        } else if (backlog > 0) {
            nextDeadlineNs = Math.max(readyNs, nextDeadlineNs - stepNs / 8L);
        }

        for (int i = 0; i < b.count; i++) {
            if (i > 0 && b.readyTimeline != 0L && b.stageSeqs[i] > 0L) {
                timelineSync.waitValue(b.readyTimeline, b.stageSeqs[i], 500_000_000L);
            }
            long nowReady = System.nanoTime();
            // imageReady(): if GPU completion passed nextDeadlineNs, re-anchor so later frames don't bunch up.
            if (nowReady > nextDeadlineNs) {
                nextDeadlineNs = nowReady;
            }
            if (!shouldExpedite()) {
                long leadNs = presentLeadNs(b.count, i, stepNs);
                waitUntil(nextDeadlineNs - leadNs);
            }
            long t0 = System.nanoTime();
            if (present(b, i)) recordPresentBlock(b.count, i, System.nanoTime() - t0, stepNs);
            nextDeadlineNs += stepNs;
            // Re-check ready backlog mid-batch so a suddenly faster frame drains smoothly without bursting.
            if (backlog == 0 && i < b.count - 1 && readyBacklogCount() > 0) {
                backlog = 1;
                stepNs = (baseStepNs * 3L) / 4L;
            }
        }
    }

    private void notifyOwnedChanged() {
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    @Override
    public void close() {
        flushAndWait();
        Thread w;
        synchronized (lock) {
            closed = true;
            flushing = true;
            w = worker;
            lock.notifyAll();
        }
        if (w != null) {
            LockSupport.unpark(w);
            try {
                w.join(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
