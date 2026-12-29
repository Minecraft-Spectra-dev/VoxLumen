package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Properties;
import static dev.voxlumen.StormProbe.*;

/** Compare the tiled presentation with the untouched full-resolution image from the same submission. */
final class StageDebugProbe {
    private enum Shot { GRID, BYPASS, ACCUMULATION, GI, NRD, RESTORED }
    static final int FRAMES = 17;

    private static Shot shot(int f) {
        if (f < 8) return Shot.GRID;
        if (f < 10) return Shot.BYPASS;
        if (f < 13) return Shot.ACCUMULATION;
        if (f == 13) return Shot.GI;
        if (f == 14 && DirectProbe.testNrd()) return Shot.NRD;
        return Shot.RESTORED;
    }

    static int mesh(Frame frame, Kernels.Images image, int f) {
        var shot = shot(f);
        var p = new Properties();
        p.setProperty("stageDebug", Boolean.toString(shot != Shot.RESTORED));
        p.setProperty("progressive", Boolean.toString(shot == Shot.ACCUMULATION));
        p.setProperty("restirGI", Boolean.toString(shot == Shot.GI));
        p.setProperty("autoExposure", "OFF");
        p.setProperty("depthOfField", Boolean.toString(shot == Shot.ACCUMULATION));
        p.setProperty("denoise", shot == Shot.BYPASS ? "0" : shot == Shot.NRD ? "3" : "2");
        p.setProperty("bounces", shot == Shot.BYPASS ? "1" : "2");
        p.setProperty("samples", "2");
        p.setProperty("adaptiveRendering", "true");
        p.setProperty("fillLightStrength", "40");
        var cfg = Config.parse(p);
        image.debugChinese = f != 0 && shot != Shot.BYPASS;
        var b = frame.sceneUpload.mapped;
        View.writeEffects(b.duplicate().order(b.order()).position(Frame.EFFECTS), cfg);
        View.writeShadows(b.duplicate().order(b.order()).position(Frame.SHADOW_OFFSET), 50, shot == Shot.BYPASS ? 0 : 100);
        b.putFloat(108, f == 0 || shot != shot(f - 1) ? 0 : 1)
                .putInt(Frame.PATH_DEPTH_OFFSET, cfg.bounces()).putInt(Frame.FLAGS_OFFSET, View.flags(cfg));
        return QualityScene.mesh(frame.dynamicUpload.mapped);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static int pixel(ByteBuffer rgb, int x, int y) {
        return rgb.getInt(4 * ((H - 1 - y) * W + x));
    }

    static void verify(Frame frame, Kernels.Images image, ByteBuffer rgb, ByteBuffer original, int f) {
        var shot = shot(f);
        if (shot == Shot.RESTORED) {
            check(rgb.mismatch(original) == -1, "Debug view persisted after disable");
            if (f == FRAMES - 1) System.out.println("Stages PASS " + image.mode() + " | full image restored");
            return;
        }
        if (f == 7 || f == 9 || f == 12) {
            var capture = new int[W * H];
            rgb.asIntBuffer().get(capture);
            save("stages/" + image.requestedBackend, shot, capture, image.request);
        }
        if (f == 7 && !image.isUpscaling())
            check((frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET) & NativeTiles.REUSE) != 0, "Missing cache reuse");
        if (shot == Shot.ACCUMULATION) check(image.means != null, "Missing offline integration");
        if (shot == Shot.GI && !image.isRayReconstruction()) check(image.gi.active, "GI path missing");
        if (shot == Shot.NRD && !image.isRayReconstruction()) check(image.denoiser() == 3, "Missing REBLUR");
        int side = shot == Shot.BYPASS ? 2 : 3;
        int tileW = Math.ceilDiv(W, side), tileH = H / side;
        for (int y = 48; y < tileH; y += 13) for (int x = 0; x < tileW; x += 11) {
            int ref = pixel(original, (int)((x + .5) * W / tileW), (int)((y + .5) * H / tileH));
            check(pixel(rgb, x, y) == ref, "Wrong final-image sample at " + x + "," + y);
        }
        int[][] channel = new int[side * side][3];
        for (int cell = 0; cell < channel.length; cell++) {
            int ox = Math.ceilDiv(cell % side * W, side), oy = cell / side * tileH;
            int ink = 0, low = 255, high = 0;
            for (int y = 1; y < tileH - 1; y++) for (int x = 1; x < W / side - 1; x++) {
                int c = pixel(rgb, ox + x, oy + y);
                check(c >>> 24 == 255, "Nonopaque stage");
                int r = c & 255, g = c >> 8 & 255, b = c >> 16 & 255;
                if (y < 32 && x < 42 && r < 90 && g > 205 && b > 180) ink++;
                if (y < 40) continue;
                low = Math.min(low, r);
                high = Math.max(high, r);
                channel[cell][0] += r;
                channel[cell][1] += g;
                channel[cell][2] += b;
            }
            check(ink > 20, "Missing stage label " + cell);
            if (shot == Shot.GRID || shot == Shot.BYPASS)
                check(high - low > 12, "Flat stage " + cell + " range " + low + ".." + high);
        }
        int material = side == 2 ? 1 : 6;
        check(channel[material][0] > channel[material][2] && channel[material+1][2] > channel[material+1][0],
                "Material or normal tile swapped");
        if (shot == Shot.GRID) {
            check(channel[4][0] > 10_000_000 && channel[4][0] <= channel[4][1], "Invalid RTAO factors");
            check(channel[1][0] != channel[2][0], "Duplicate raw and filtered stages");
        }
    }
}
