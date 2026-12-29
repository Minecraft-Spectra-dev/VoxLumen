package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.lwjgl.vulkan.VK12.*;

/** Shadows from visible LOD geometry and off-camera terrain, including tile eviction. */
final class LodProbe implements AutoCloseable {
    static final int W = 384, H = 216, FRAMES = 3;
    private static final int RGB = 0x7894b0, USAGE = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    private static final float M22 = .0001f, M32 = .05f;
    private static final long LEFT = DistantHeights.key(-11, -6, 0), RIGHT = DistantHeights.key(10, -6, 0);
    private final DistantHeights heights = new DistantHeights();
    private final StorageImage color, depth;

    LodProbe(Gpu gpu) {
        color = new StorageImage(gpu, W, H, VK_FORMAT_R8G8B8A8_UNORM, USAGE);
        depth = new StorageImage(gpu, W, H, VK_FORMAT_R32_SFLOAT, USAGE);
    }

    void upload(Gpu gpu, VkCommandBuffer cmd, long[] views) {
        var data = gpu.upload(8 * W * H, Gpu.UPLOAD);
        gpu.later(data::close);
        for (int i = 0; i < W * H; i++) data.mapped.putInt(RGB | ((3 | 7 << 3) << 24)); // +Z, full sky
        // Focal length 160. The centre of the 16x16 patch projects to (36,48,-240).
        // Both it and the receiver are outside the ordinary 120-block ray limit.
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            boolean blocker = x >= 208 && x < 224 && y >= 132 && y < 148;
            data.mapped.putFloat(M32 / (blocker ? 240 : 320) - M22);
        }
        try (var stack = MemoryStack.stackPush()) {
            var copy = VkBufferImageCopy.calloc(1, stack);
            copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.imageExtent().set(W, H, 1);
            color.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
            depth.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
            vkCmdCopyBufferToImage(cmd, data.handle, color.image, VK_IMAGE_LAYOUT_GENERAL, copy);
            copy.bufferOffset(4L * W * H);
            vkCmdCopyBufferToImage(cmd, data.handle, depth.image, VK_IMAGE_LAYOUT_GENERAL, copy);
        }
        views[62] = color.view;
        views[63] = depth.view;
    }

    int mesh(Frame frame, VkCommandBuffer cmd, int f) {
        var scene = frame.sceneUpload.mapped;
        int mode = f == 0 ? DistantTerrain.DH_MATERIALS : DistantTerrain.SG_MATERIALS;
        new DistantTerrain.Layer(null, null, 0, M22, M32, mode).write(scene, 63);
        // Isolate direct lighting. A change of sun azimuth must move the shadow
        // without changing the energy on the two parallel, identically tinted walls.
        scene.putFloat(Frame.SUN_OFFSET, f == 0 ? .36f : -.36f);
        scene.putFloat(Frame.EFFECTS + 4, -1).putFloat(Frame.EFFECTS + 56, -1);
        scene.putFloat(108, 0).putInt(Frame.PATH_DEPTH_OFFSET, 1).putInt(Frame.FLAGS_OFFSET, 1 << 8);
        // Both hills (|x| >= 320, -192 <= z < -160) lie wholly outside the frustum.
        // Keep the right tile resident to exercise GPU index removal on the last frame.
        if (f == 0) {
            // The ray enters a flat coarse parent before crossing the fine hill.
            // A whole-parent skip would miss it even with both pages present.
            Arrays.fill(heights.edit(DistantHeights.key(-3, -2, 2)), (short) 0);
            Arrays.fill(heights.edit(DistantHeights.key(2, -2, 2)), (short) 0);
            Arrays.fill(heights.edit(LEFT), (short) 100);
            Arrays.fill(heights.edit(RIGHT), (short) 100);
        } else if (f == 2) heights.remove(LEFT);
        heights.write(frame, cmd);
        var dst = frame.dynamicUpload.mapped.clear();
        for (int i = 0; i < 4; i++)
            dst.putFloat(i == 0 || i == 3 ? -60 : -40).putFloat(i < 2 ? -10 : 10).putFloat(-80)
                    .putFloat(0).putFloat(0).putInt(0xff000000 | RGB).putInt(240 << 12);
        return 1;
    }

    static void pixels(ByteBuffer output, int f) {
        // The sun ray travels 100 blocks. Flipping its X component moves the
        // shadow centre by 72 blocks on the receiver, exactly 36 pixels.
        int row = W * (H / 2);
        int near = output.getInt(4 * (row + 92));
        int shade = output.getInt(4 * (row + (f == 0 ? 192 : 228)));
        int light = output.getInt(4 * (row + (f == 0 ? 228 : 192)));
        // At z=-176 the outward sun ray crosses (±336,87), below the hilltop.
        // The ray 18 pixels higher clears even the near edge of the same tile.
        int x = f == 0 ? W - 1 - 56 : 56;
        int hill = output.getInt(4 * (row + x));
        int above = output.getInt(4 * (row + 18 * W + x));
        int opposite = output.getInt(4 * (row + W - 1 - x));
        System.out.printf("LOD %s | ABGR near=%08x lit=%08x shadow=%08x hill=%08x above=%08x opposite=%08x%n",
                f == 0 ? "DH" : f == 1 ? "SGVK" : "SGVK unload", near, light, shade, hill, above, opposite);
        for (int shift = 0; shift < 24; shift += 8) {
            int lit = light >>> shift & 255;
            if (Math.abs(lit - (near >>> shift & 255)) > 4)
                throw new AssertionError("LOD and near material lighting differ");
            if (lit < 60 || lit < (shade >>> shift & 255) + 40)
                throw new AssertionError("Missing or misplaced LOD shadow");
            int clear = above >>> shift & 255, ground = hill >>> shift & 255;
            if (clear < 60 || Math.abs(clear - (opposite >>> shift & 255)) > 4)
                throw new AssertionError("Off-camera terrain shadow outside projected bounds");
            if (f < 2 ? ground + 40 > clear : Math.abs(ground - clear) > 4)
                throw new AssertionError(f < 2 ? "Missing off-camera terrain shadow" : "Shadow remains after tile removal");
        }
    }

    @Override public void close() {
        heights.close();
        depth.close();
        color.close();
    }
}
