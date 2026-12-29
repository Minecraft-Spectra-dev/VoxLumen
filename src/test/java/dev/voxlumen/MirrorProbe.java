package dev.voxlumen;

import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceProvider;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.quad;

/** A stepped periscope. Red, green and blue can only reach the lens via one, two and three mirrors. */
final class MirrorProbe implements AutoCloseable {
    // Plain / blocked, RR, wide gap, through glass, then successive glass reflections.
    private static final int[] LIMITS = {0, 1, 2, 3, 8, 8,  1, 2, 3,  7, 8,  1, 2,  2, 3};
    static final int FRAMES = 2 * LIMITS.length;
    private Gpu.Buffer specular;
    private float secondGlass;

    private static boolean lab(int f) { return f >= LIMITS.length; }
    private static boolean rr(int step) { return step >= 6; }

    private static Gpu.Buffer material(Gpu gpu, VkCommandBuffer cmd) throws IOException {
        var id = Identifier.parse("probe:textures/block/mirror");
        // A white smooth conductor in the right-hand tile. The left tile has no companion map.
        var resources = ResourceProvider.fromMap(Map.of(id.withSuffix("_s.png"), LabPbrChecks.png(4, 4, 0xffffee00)));
        var atlas = new MaterialAtlas(32, 16);
        atlas.add(resources, id, 16, 0, 16, 16, null, 1);
        try (var prepared = atlas.prepare(() -> false)) {
            return prepared.upload(gpu, cmd, null, id).buffer();
        }
    }

    private static void mirror(ByteBuffer v, int flags, int x, int z, float low, float high) {
        for (int i = 0; i < 4; i++) {
            float d = i == 0 || i == 3 ? -.6f : .6f;
            v.putFloat(x + d).putFloat(i < 2 ? low : high).putFloat(z - d);
            v.putFloat(flags == GLASS ? .25f : .75f).putFloat(.5f).putInt(-1).putInt(flags);
        }
    }

    int mesh(Gpu gpu, VkCommandBuffer cmd, Frame frame, int f) throws IOException {
        int step = f % LIMITS.length;
        var scene = frame.sceneUpload.mapped;
        scene.putLong(176, 0).putFloat(108, 0).putFloat(124, 0).putLong(128, 0).putLong(136, 0);
        scene.putFloat(Frame.LENS + 12, LIMITS[step]);
        // Keep diffuse depth at one, then check the unfiltered RR inputs at normal path depth.
        scene.putInt(Frame.PATH_DEPTH_OFFSET, rr(step) ? 2 : 1);
        scene.putInt(Frame.FLAGS_OFFSET, 1 << 8 | (rr(step) ? View.RR_MODE_BIT | 2 : 0));
        if (rr(step)) scene.putFloat(92, 1);
        if (lab(f)) {
            if (specular == null) specular = material(gpu, cmd);
            scene.putLong(Frame.MATERIALS, specular.address);
        }
        var v = frame.dynamicUpload.mapped.clear();
        int flags = lab(f) ? 0 : METAL;
        if (step == 9 || step == 10) {
            // Both planes are inside a 16-block view, but the gap is 18.
            // The ray at dx=1/16 reaches a side lamp after eight turns.
            scene.putFloat(44, 16);
            for (float z : new float[]{-9, 9}) {
                for (int i = 0; i < 4; i++)
                    v.putFloat(i < 2 ? -22 : 22).putFloat(i == 0 || i == 3 ? -4 : 4).putFloat(z)
                            .putFloat(.75f).putFloat(.5f).putInt(-1).putInt(flags);
            }
            quad(v, 0xff0000ff, 15 << EMISSION, 9,-3,-8, 9,3,-8, 9,3,8, 9,-3,8);
            return 3;
        }
        // XZ turns: (0,0) -> (0,-2) -> (2,-2) -> (2,-4) -> (4,-4).
        // The three strips have slopes -0.3, 0 and +0.3 along the unfolded ray.
        mirror(v, flags, 0, -2, -1, 1);
        if (step >= 13) flags = GLASS;
        mirror(v, flags, 2, -2, -.45f, 1.65f);
        mirror(v, flags, 2, -4, 1.2f, 2.4f);
        int lit = 15 << EMISSION;
        quad(v, 0xff0000ff, lit, 2,-1.7f,-2.6f, 2,-.7f,-2.6f, 2,-.7f,-1.4f, 2,-1.7f,-1.4f);
        quad(v, 0xff00ff00, lit, 1.4f,-.5f,-4, 2.6f,-.5f,-4, 2.6f,.5f,-4, 1.4f,.5f,-4);
        quad(v, 0xffff0000, lit, 4,1.9f,-4.6f, 4,2.9f,-4.6f, 4,2.9f,-3.4f, 4,1.9f,-3.4f);
        if (step == 11 || step == 12) {
            // Low-Fresnel glazing across the green path. Its weak reflection
            // must not displace the dominant image or consume a mirror turn.
            for (float x : new float[]{.8f, 1.1f})
                quad(v, -1, GLASS, x,-.4f,-2.5f, x,.4f,-2.5f, x,.4f,-1.5f, x,-.4f,-1.5f);
        }
        if (step == 5) quad(v, 0xff000000, 0, 3,1,-5, 3,3,-5, 3,3,-3, 3,1,-3);
        return v.position() / QUAD;
    }

    void pixels(ByteBuffer guides, ByteBuffer samples, int f) {
        int step = f % LIMITS.length, limit = Math.max(1, LIMITS[step]);
        if (step == 9 || step == 10) {
            for (int y = 106; y < 110; y++) for (int x = 201; x <= 202; x++) {
                int p = (y * 384 + x) * 16;
                float red = Float.float16ToFloat(guides.getShort(p));
                float length = Float.float16ToFloat(guides.getShort(p + 12));
                if (!(limit == 8 ? red > .2f && length > 127 : red >= 0 && red < .03f && length < 127))
                    throw new AssertionError("Facing mirrors " + limit + " red=" + red + " distance=" + length);
            }
            return;
        }
        if (step >= 13) {
            // Two successive glass turns have a small but measurable Fresnel lobe.
            float blue = Float.float16ToFloat(guides.getShort((156 * 384 + 192) * 16 + 4));
            if (step == 13) secondGlass = blue;
            else if (!(blue > secondGlass + .003f)) throw new AssertionError("Lost glass reflection " + secondGlass + " -> " + blue);
            if (f == FRAMES - 1) System.out.println("Mirror PASS: integrated, LabPBR, glass, 8 turns, occlusion and RR path lengths");
            return;
        }
        for (int lane = 0; lane < 3; lane++) {
            int y0 = 60 + 48 * lane;
            boolean blocked = step == 5 && lane == 2;
            boolean visible = lane < limit && !blocked;
            for (int y = y0 - 2; y < y0 + 2; y++) for (int x = 190; x < 194; x++) {
                int p = (y * 384 + x) * 16;
                for (int channel = 0; channel < 3; channel++) {
                    float value = Float.float16ToFloat(guides.getShort(p + channel * 2));
                    if (!(visible && channel == lane ? value > .5f : value >= 0 && value < .03f))
                        throw new AssertionError("Mirror frame " + f + " at " + x + "," + y + " channel " + channel + ": " + value);
                }
                // The first visible plane x+z=-2 remains the point used for depth and normals.
                double dx = (x + .5 - 192) / 160, dy = (y + .5 - 108) / 160;
                double unit = Math.sqrt(1 + dx * dx + dy * dy), first = 2 * unit / (1 - dx);
                if (!(Math.abs(samples.getFloat(p + 8) - first) < .003)
                        || (samples.getInt(p + 12) & 0x10ffffff) != 0x105a005a)
                    throw new AssertionError("First mirror changed at frame " + f);
                if (rr(step)) {
                    // Parallel turns are one first-plane distance apart. The final target
                    // is perpendicular to the unfolded ray axis at 4, 6 or 8 blocks.
                    double wanted = visible ? (4 + 2 * lane) * unit - first : limit * first;
                    float actual = Float.float16ToFloat(guides.getShort(p + 12));
                    if (!(Math.abs(actual - wanted) < .03))
                        throw new AssertionError("Mirror RR distance " + actual + " expected " + wanted + " at frame " + f);
                }
            }
        }
    }

    @Override public void close() {
        if (specular != null) specular.close();
    }
}
