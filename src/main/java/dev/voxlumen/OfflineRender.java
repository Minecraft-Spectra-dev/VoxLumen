package dev.voxlumen;

import org.lwjgl.vulkan.VkCommandBuffer;
import java.nio.ByteBuffer;

/** The capture slot stays out of the free list until all rays using its BLAS/TLAS retire. */
final class OfflineRender {
    final Frame capture;
    final View view;
    final Accel.Structure tlas;
    final long[] textures;
    private final Object identity = new Object();
    final int target;
    private int passes = 1;
    private volatile int completed;

    OfflineRender(Frame capture, View view, Accel.Structure tlas, long[] textures, int target) {
        this.capture = capture;
        this.view = view;
        this.tlas = tlas;
        this.textures = textures.clone();
        this.target = target;
    }

    static void prepare(ByteBuffer header) {
        header.putInt(Frame.EFFECTS, (header.getInt(Frame.EFFECTS) | Frame.FROZEN | Frame.PROGRESSIVE
                | Frame.NO_ADAPTIVE) & ~Frame.RESTIR_GI);
        header.putInt(Frame.SAMPLE_INDEX, 0);
        header.putInt(Frame.PATH_DEPTH_OFFSET, 5);
        header.putFloat(Frame.LENS + 12, 8);
        // Full-rate primary and diffuse samples. The film owns filtering and AA.
        int flags = header.getInt(Frame.FLAGS_OFFSET);
        header.putInt(Frame.FLAGS_OFFSET, (flags & ~0x7ff) | (Math.max(2, (flags >>> 8) & 7) << 8));
        header.putLong(Frame.JITTER, 0).putLong(Frame.JITTER + 8, 0);
    }

    boolean finished() { return passes == target; }

    void submitted(Gpu gpu) {
        int n = passes;
        gpu.later(() -> completed = Math.max(n, completed));
    }

    void progress(boolean localOnly) {
        int done = completed;
        OfflineProgress.show(done == target ? "done" : finished() ? "finish" : "trace", done, target, localOnly);
    }

    // Each submission still needs its own descriptor set, timestamps and coherent upload.
    // Seed a slot once, then update just the sampling sequence and subpixel position.
    void replay(VkCommandBuffer cmd, Frame slot) {
        if (slot == capture) throw new IllegalStateException("Offline capture slot recycled");
        if (finished()) throw new IllegalStateException("Completed film cannot accept new samples");
        var source = capture.sceneUpload.mapped;
        var header = slot.sceneUpload.mapped;
        header.put(0, source, 0, Frame.HEADER);
        int index = passes++;
        header.putInt(Frame.SAMPLE_INDEX, index);
        slot.finishOffline = finished();
        // The final centred ray supplies stable depth, normals and material boundaries.
        if (!slot.finishOffline) {
            header.putFloat(Frame.JITTER, View.halton(index, 2) - .5f);
            header.putFloat(Frame.JITTER + 4, View.halton(index, 3) - .5f);
        }
        if (slot.replaySource != identity) {
            int bytes = source.position() - Frame.HEADER;
            if (bytes > 0) Gpu.copy(cmd, capture.sceneUpload, Frame.HEADER, slot.scene, Frame.HEADER, bytes);
            Gpu.copy(cmd, slot.sceneUpload, 0, slot.scene, 0, Frame.HEADER);
            slot.replaySource = identity;
        } else {
            Gpu.copy(cmd, slot.sceneUpload, Frame.SAMPLE_INDEX, slot.scene, Frame.SAMPLE_INDEX, 24);
        }
        slot.water = capture.water;
        slot.torchOffset = capture.torchOffset;
        slot.torchCount = capture.torchCount;
        slot.worldQuads = capture.worldQuads;
        slot.skyPeriod = capture.skyPeriod;
        Gpu.sync(cmd);
    }
}
