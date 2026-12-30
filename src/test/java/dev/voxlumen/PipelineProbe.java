package dev.voxlumen;

import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import java.nio.ByteBuffer;
import java.nio.file.*;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.quad;

/** Check actual ray hits both before and after reloading the driver's pipeline cache. */
final class PipelineProbe {
    private PipelineProbe() {}
    private static final String[] MODES = {"world", "RR flags", "orbit", "air + shore"};
    static final int FRAMES = MODES.length;
    private static final int W = LodProbe.W, H = LodProbe.H;
    private static final int MOVING_BIT = 1 << 25, HAND_BIT = 1 << 27, SPEC_BIT = 1 << 28;
    private static final int[] X = {132, 192, 264, 330};
    private static final int[] Z = {3, 6, 1, 320};
    private static final String[] HIT = {"cutout", "opaque", "hand", "LOD"};
    private static final int BED = 36 * W + W / 2;
    // GpuSmoke copies its three output pixels to bytes 0..11.
    static final int READ_BYTES = 16 * (X.length + 4);

    interface Render { void run() throws Exception; }

    static void run(VkDevice d, Render render) throws Exception {
        var file = Path.of("build/gpu-test/pipelines.bin").toAbsolutePath();
        Files.deleteIfExists(file);
        long first = prepare(d, file);
        render.run();
        transferred(d);
        Pipelines.shutdown();
        if (Pipelines.pending() || Pipelines.prepared() != 0 || Pipelines.takeLayout(d) != 0 || Pipelines.take(d, "trace") != 0)
            throw new AssertionError("Closed shader owner");
        long bytes = Files.size(file);
        long second = prepare(d, file);
        render.run();
        transferred(d);
        System.out.println("Pipelines | first " + first + " ms | from file " + second + " ms | " + bytes + " bytes");
    }

    private static void transferred(VkDevice d) {
        if (Pipelines.takeLayout(d) != 0 || Pipelines.take(d, "trace") != 0 || Pipelines.take(d, "trace_orbit") != 0
                || Pipelines.take(d, "trace_rr") != 0 || Pipelines.take(d, "shore") != 0 || Pipelines.take(d, "fg_flip") != 0)
            throw new AssertionError("Kernels did not take ownership of its prepared pipelines");
    }

    private static long prepare(VkDevice d, Path file) throws Exception {
        long start = System.nanoTime();
        Pipelines.start(d, file);
        Pipelines.await();
        long millis = (System.nanoTime() - start) / 1_000_000;
        if (Pipelines.pending() || Pipelines.cache(d) == 0) throw new AssertionError("Preparation did not finish");
        if (Pipelines.prepared() != Pipelines.PROGRAMS.size()) throw new AssertionError("Missing programs: " + Pipelines.prepared());
        if (!Files.isRegularFile(file)) throw new AssertionError("Cache not saved");
        return millis;
    }

    static void mesh(Frame frame, int f) {
        var b = frame.sceneUpload.mapped;
        new DistantTerrain.Layer(null, null, 0, .0001f, .05f, DistantTerrain.SG_MATERIALS).write(b, 63);
        int path = f == 1 ? View.RR_MODE_BIT : f == 3 ? NativeTiles.AIR_PRIMARY | NativeTiles.SHORE : 0;
        b.putInt(Frame.FLAGS_OFFSET, 2 | 1 << 8 | Frame.VANILLA_FIRE | Frame.VANILLA_LAVA | path);
        b.putFloat(92, f == 1 || f == 3 ? 1 : 0).putFloat(108, 0);
        b.putFloat(Frame.SHADOW_OFFSET + 12, 1).putFloat(Frame.ORBIT + 12, f == 2 ? -1 : 0);
        if (f == 1) b.putFloat(Frame.SUN_OFFSET, -.9f).putFloat(Frame.SUN_OFFSET + 4, -.177f)
                .putFloat(Frame.SUN_OFFSET + 8, -.397f);

        // Solid wall and red bed, then two non-opaque quads. The hand has its own mask.
        var v = frame.dynamicUpload.mapped.clear();
        quad(v, 0xfff08040, 240 << 12, -4,-2,-6, 4,-2,-6, 4,2,-6, -4,2,-6);
        quad(v, 0xff2030f0, 240 << 12, -12,-3.25f,-12, -12,-3.25f,1, 12,-3.25f,1, 12,-3.25f,-12);
        quad(v, 0xff30e040, CUTOUT | 240 << 12, -1.5f,-.8f,-3, -.5f,-.8f,-3, -.5f,.8f,-3, -1.5f,.8f,-3);
        quad(v, 0xffe4763f, GLASS | WATER | 240 << 12, -12,-1.25f,-12, -12,-1.25f,1, 12,-1.25f,1, 12,-1.25f,-12);
        quad(v, 0xfff05030, CUTOUT | DYNAMIC | HAND, .25f,-.25f,-1, .6f,-.25f,-1, .6f,.25f,-1, .25f,.25f,-1);
    }

    static void copy(VkCommandBuffer cmd, Kernels.Images image, Gpu.Buffer dst, int f) {
        for (int i = 0; i < X.length; i++)
            Gpu.copy(cmd, image.samples, 16L * (H / 2 * W + X[i]), dst, 16L * (i + 1), 16);
        Gpu.copy(cmd, image.samples, 16L * BED, dst, READ_BYTES - 48, 16);
        Gpu.copy(cmd, image.guides, 16L * BED, dst, READ_BYTES - 32, 16);
        if (f == 3) Gpu.copy(cmd, image.samples, image.shoreOffset, dst, READ_BYTES - 16, 16);
    }

    static void verify(ByteBuffer b, int f) {
        // The fixture has focal length 160 and a flat LOD background at Z = -320.
        for (int i = 0; i < X.length; i++) {
            int at = 16 * (i + 1);
            double dx = (X[i] + .5 - W / 2.) / 160., dy = .5 / 160.;
            double expected = Z[i] * Math.sqrt(1 + dx * dx + dy * dy);
            float depth = b.getFloat(at + 8);
            int flags = b.getInt(at + 12);
            if (!(Math.abs(depth - expected) < .003) || (flags & (HAND_BIT | MOVING_BIT)) != (i == 2 ? HAND_BIT | MOVING_BIT : 0))
                throw new AssertionError(MODES[f] + " " + HIT[i] + " hit " + depth + " expected " + expected
                        + " flags " + Integer.toHexString(flags));
        }
        // Water depth and scattering alone can look plausible when the bed ray misses.
        // Only the submerged red quad can supply this transmitted diffuse response.
        int front = b.getInt(READ_BYTES - 36), guide = READ_BYTES - 32;
        float red = Float.float16ToFloat(b.getShort(guide + 6));
        float blue = Float.float16ToFloat(b.getShort(guide + 10));
        if ((front & SPEC_BIT) == 0 || (b.getInt(guide + 12) >>> 30) != 3 || !(red > .1f && red > 2 * blue))
            throw new AssertionError(MODES[f] + " water bed lost, red=" + red + " blue=" + blue);
        if (f == 3 && b.getInt(READ_BYTES - 4) <= 0) throw new AssertionError("Empty shore queue");
    }
}
