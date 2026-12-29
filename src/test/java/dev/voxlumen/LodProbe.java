package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK12.*;

/** Shadows from visible LOD geometry and off-camera terrain, including tile eviction. */
final class LodProbe implements AutoCloseable {
    static final int W = 384, H = 216, CLEAR = 7, BED = CLEAR + 1, FRAMES = BED + 2;
    private static final int HOLE = 5;
    private static final int RGB = 0x7894b0, USAGE = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    private static final float M22 = .0001f, M32 = .05f;
    private static final long LEFT = DistantHeights.key(-11, -6, 0), RIGHT = DistantHeights.key(10, -6, 0);
    private final DistantHeights heights = new DistantHeights();
    private final DistantFaces faces = new DistantFaces();
    private final StorageImage color, depth;

    LodProbe(Gpu gpu) {
        color = new StorageImage(gpu, W, H, VK_FORMAT_R8G8B8A8_UNORM, USAGE);
        depth = new StorageImage(gpu, W, H, VK_FORMAT_R32_SFLOAT, USAGE);
    }

    static boolean refit(int f) { return f >= HOLE && f < CLEAR; }

    static void checkBuild(DistantMesh.Builds build, int f) {
        boolean updatable = f == 1 || f == 2 || (f >= 4 && f < CLEAR) || f == BED + 1;
        boolean update = refit(f) || f == 2;
        if (refit(f)) {
            var blocks = build.exact().descriptors.get(0);
            if (blocks.mode() != VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR ||
                    blocks.srcAccelerationStructure() != blocks.dstAccelerationStructure())
                throw new AssertionError("Rebuilt the same block faces after translation");
        }
        var d = build.dynamic().descriptors.get(0);
        if ((build.blocks() != null && build.exact() == null) != (f == 4) ||
                ((d.flags() & VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR) != 0) != updatable ||
                (d.mode() == VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR) != update ||
                (update && d.srcAccelerationStructure() != d.dstAccelerationStructure()))
            throw new AssertionError("Unexpected LOD build or refit at frame " + f);
    }

    void upload(Gpu gpu, VkCommandBuffer cmd, long[] views, int frame) {
        var data = gpu.upload(8 * W * H, Gpu.UPLOAD);
        gpu.later(data::close);
        for (int i = 0; i < W * H; i++) data.mapped.putInt(RGB | ((3 | 7 << 3) << 24)); // +Z, full sky
        // Focal length 160. The centre of the 16x16 patch projects to (36,48,-240).
        // Both it and the receiver are outside the ordinary 120-block ray limit.
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            boolean blocker = x >= 208 && x < 224 && y >= 132 && y < 148;
            // One actual texel at the centre of a four-pixel proxy cell.
            // Pull it inside the 120-block exclusion for one refit. Its old
            // triangle would still pass lodVisibleAir against the closer depth.
            boolean thin = x == 278 && y == 150;
            int z = blocker ? 240 : thin ? (frame == HOLE ? 96 : 312) : 320;
            data.mapped.putFloat(M32 / z - M22);
        }
        upload(cmd, data, views);
    }

    void uploadBed(Gpu gpu, VkCommandBuffer cmd, long[] views) {
        var data = gpu.upload(8 * W * H, Gpu.UPLOAD);
        gpu.later(data::close);
        // Blue floor at y=-48. Odd x=201 is neither a corner nor the centre
        // of a 4x4 proxy. The two green wall texels only affect refinement.
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            int i = 4 * (y * W + x);
            boolean wall = x == 201 && (y == 48 || y == 53);
            float z = wall ? (y == 48 ? 128 : 139.8f) : 48 * 160 / (107.5f - y);
            data.mapped.putInt(i, wall ? 0x3c00ff00 : 0x39ff0000);
            data.mapped.putFloat(i + 4 * W * H, z > 0 ? Math.max(0, M32 / z - M22) : 0);
        }
        upload(cmd, data, views);
        views[60] = color.view;
        views[61] = depth.view;
    }

    private void upload(VkCommandBuffer cmd, Gpu.Buffer data, long[] views) {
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
        if (f >= BED) {
            // A real air-to-water interface, with RR's transmitted distance
            // but no waves or temporal reconstruction. First isolate the BLAS.
            scene.putInt(Frame.FLAGS_OFFSET, View.RR_MODE_BIT | 1 << 8);
            if (f > BED) scene.putInt(Frame.EFFECTS, scene.getInt(Frame.EFFECTS) | DistantTerrain.OPAQUE);
            StormProbe.quad(frame.dynamicUpload.mapped.clear(), -1, Geometry.GLASS | Geometry.WATER | 240 << 12,
                    -60,-40,-147, -60,-40,-100, 60,-40,-100, 60,-40,-147);
            return 1;
        }
        // Both hills (|x| >= 320, -192 <= z < -160) lie wholly outside the frustum.
        // Keep the right tile resident to exercise GPU index removal on the last frame.
        if (f == 0) {
            // The ray enters a flat coarse parent before crossing the fine hill.
            // A whole-parent skip would miss it even with both pages present.
            Arrays.fill(heights.edit(DistantHeights.key(-3, -2, 2)), (short) 0);
            Arrays.fill(heights.edit(DistantHeights.key(2, -2, 2)), (short) 0);
            Arrays.fill(heights.edit(LEFT), (short) 100);
            Arrays.fill(heights.edit(RIGHT), (short) 100);
        } else if (f == 1) heights.retainVisible();
        else if (f == 2) heights.remove(LEFT);
        heights.write(frame, cmd);
        if (f >= 3) {
            // Two 3x1 ledges at y=-4, x=[-4,-1] project to 0.13 pixels
            // each. Only the BLAS contains them. The unrelated height pages
            // above enable the projected mesh's 0.4-block exclusion here.
            scene.putFloat(12, W / 6400f).putFloat(28, H / 6400f);
            // Translate the eye and return without crossing either ledge.
            scene.putFloat(Frame.WEATHER_OFFSET + 24, f == HOLE ? .01f : 0);
            scene.putFloat(Frame.SUN_OFFSET, 0).putFloat(Frame.SUN_OFFSET + 4, .6f);
            scene.putFloat(Frame.CURVE, 6_371_000).putFloat(Frame.CURVE + 4, 128);
            int top = 1 << 24 | (4096 - 4) << 10 | 28, color = RGB | (1 | 7 << 3) << 24;
            if (f == 3) faces.put(-1, -10, 0, new int[]{top | 2 << 5, color, 2, top, color, 2});
            else if (f == CLEAR) faces.clear();
            frame.distant.faces(faces);
        }
        var dst = frame.dynamicUpload.mapped.clear();
        for (int i = 0; i < 4; i++)
            dst.putFloat(i == 0 || i == 3 ? -60 : -40).putFloat(i < 2 ? -10 : 10).putFloat(-80)
                    .putFloat(0).putFloat(0).putInt(0xff000000 | RGB).putInt(240 << 12);
        return 1;
    }

    private static void bedPixel(ByteBuffer guides, int y, boolean wall, float expected) {
        int i = 16 * (y * W + 201), tag = guides.getInt(i + 12);
        float green = Float.float16ToFloat(guides.getShort(i + 8));
        float blue = Float.float16ToFloat(guides.getShort(i + 10));
        float travel = (tag & 16383) / 512f;
        System.out.printf("LOD bed y=%d green=%.4f blue=%.4f travel=%.4f%n", y, green, blue, travel);
        if ((tag >>> 30) != 3 || Math.abs(travel - expected) > .015f ||
                !(wall ? green > .1f && blue < .001f : blue > .1f && green < .001f))
            throw new AssertionError("Unexpected refracted LOD surface at row " + y);
    }

    static void pixels(ByteBuffer output, ByteBuffer guides, int f) {
        if (f >= BED) {
            // Both rays see a -X wall almost edge-on. Only row 59 intersects
            // its plane (error .00016). Row 55 misses the plane by .096.
            bedPixel(guides, 59, f > BED, f > BED ? 10.943f : 11.490f);
            bedPixel(guides, 55, false, 11.405f);
            return;
        }
        if (f >= 3) {
            // Rays (0,.6,.8) from the wall cross y=-4 at z=-317.53,
            // -318.87 (the gap), and -319.93 (only 0.08 blocks away).
            // At this focal length the isolated texel casts from z=-312
            // to (276.34,89.44) on the wall. Its extrapolated patch would
            // also shade both neighbours. Exercise both BLAS layouts.
            int left = output.getInt(4 * (89 * W + 275));
            int center = output.getInt(4 * (89 * W + 276));
            int right = output.getInt(4 * (89 * W + 277));
            int wall = output.getInt(4 * (49 * W + 168));
            int above = output.getInt(4 * (59 * W + 168));
            int contact = output.getInt(4 * (67 * W + 168));
            int beside = output.getInt(4 * (49 * W + 196));
            System.out.printf("LOD ledge %s | ABGR wall=%08x above=%08x contact=%08x beside=%08x%n",
                    f == 3 ? "loaded" : refit(f) ? "refit " + f : f == 4 ? "cached" : "removed", wall, above, contact, beside);
            for (int shift = 0; shift < 24; shift += 8) {
                int lit = beside >>> shift & 255, target = wall >>> shift & 255;
                if (lit < 60 || Math.abs(lit - (above >>> shift & 255)) > 4)
                    throw new AssertionError("LOD ledge shadow outside its projected bounds");
                if (f < CLEAR ? target + 40 > lit : Math.abs(target - lit) > 4)
                    throw new AssertionError(f < CLEAR ? "Missing subpixel ledge shadow" : "Stale ledge shadow");
                if (Math.abs(lit - (left >>> shift & 255)) > 4 || Math.abs(lit - (right >>> shift & 255)) > 4)
                    throw new AssertionError("LOD proxy shadow outside its measured footprint");
                int middle = center >>> shift & 255;
                if (f == HOLE ? Math.abs(middle - lit) > 4 : middle + 40 > lit)
                    throw new AssertionError("Unexpected single-texel LOD shadow at frame " + f);
                int close = contact >>> shift & 255;
                if (f < CLEAR ? close + 40 > lit : Math.abs(close - lit) > 4)
                    throw new AssertionError(f < CLEAR ? "Skipped short LOD shadow" : "Stale short LOD shadow");
            }
            return;
        }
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
