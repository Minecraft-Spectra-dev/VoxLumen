package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Properties;
import static dev.voxlumen.StormProbe.*;

/** Compare the tiled presentation with the untouched full-resolution image from the same submission. */
final class StageDebugProbe {
    private enum Shot { GRID, BYPASS, ACCUMULATION, GI, NRD, LAKE, SIMPLE, STILL, AIR, RESTORED }
    private static int hardStep;

    static int frames(Upscaler.Backend backend) {
        return backend == Upscaler.Backend.DLSS_RR ? 25 : 21;
    }

    private static boolean sunEdge(Kernels.Images image, int f) {
        return image.requestedBackend == Upscaler.Backend.DLSS_RR && f >= 19 && f <= 22;
    }

    private static Shot shot(int f) {
        if (f < 8) return Shot.GRID;
        if (f < 10) return Shot.BYPASS;
        if (f < 13) return Shot.ACCUMULATION;
        if (f == 13) return Shot.GI;
        if (f == 14 && DirectProbe.testNrd()) return Shot.NRD;
        if (f == 15) return Shot.LAKE;
        if (f == 16) return Shot.SIMPLE;
        if (f == 17) return Shot.STILL;
        if (f == 18) return Shot.AIR;
        return Shot.RESTORED;
    }

    static int mesh(Frame frame, Kernels.Images image, WaterPass water, int f) {
        boolean sun = sunEdge(image, f);
        var shot = sun ? Shot.GRID : shot(f);
        boolean lake = shot == Shot.LAKE || shot == Shot.SIMPLE;
        var p = new Properties();
        p.setProperty("stageDebug", Boolean.toString(shot != Shot.RESTORED));
        p.setProperty("progressive", Boolean.toString(shot == Shot.ACCUMULATION));
        p.setProperty("restirGI", Boolean.toString(shot == Shot.GI));
        p.setProperty("autoExposure", "OFF");
        p.setProperty("depthOfField", Boolean.toString(shot == Shot.ACCUMULATION));
        p.setProperty("denoise", shot == Shot.BYPASS || shot == Shot.STILL ? "0" : shot == Shot.NRD ? "3" : "2");
        p.setProperty("bounces", shot == Shot.BYPASS || shot == Shot.SIMPLE ? "1" : "2");
        p.setProperty("samples", "2");
        p.setProperty("adaptiveRendering", "true");
        p.setProperty("fillLightStrength", "40");
        if (lake || shot == Shot.STILL || shot == Shot.AIR) {
            p.setProperty("volumetricLighting", Boolean.toString(shot != Shot.STILL));
            p.setProperty("volumeDensity", "180");
            p.setProperty("volumeWater", "100");
            p.setProperty("volumeSun", "150");
            p.setProperty("volumetricClouds", Boolean.toString(lake));
            p.setProperty("cloudCoverage", "65");
            p.setProperty("waterWaves", Boolean.toString(lake));
            p.setProperty("causticStrength", "90");
            if (shot == Shot.STILL) {
                p.setProperty("rtao", "false");
                p.setProperty("sunShadowSmoothing", "0");
            }
        }
        var cfg = Config.parse(p);
        image.debugChinese = f != 0 && shot != Shot.BYPASS;
        var b = frame.sceneUpload.mapped;
        View.writeEffects(b.duplicate().order(b.order()).position(Frame.EFFECTS), cfg);
        View.writeShadows(b.duplicate().order(b.order()).position(Frame.SHADOW_OFFSET), 50, shot == Shot.BYPASS ? 0 : 100);
        b.putFloat(108, f == 0 || sunEdge(image, f - 1) || shot != shot(f - 1) ? 0 : 1)
                .putInt(Frame.PATH_DEPTH_OFFSET, cfg.bounces()).putInt(Frame.FLAGS_OFFSET, View.flags(cfg));
        if (sun) {
            // The first pair isolates smoothing at zero radius. The second
            // exercises the whole interleaved disk and its matched filter.
            b.putFloat(108, 0).putFloat(112, .6f).putFloat(116, .35f).putFloat(120, .8f)
                    .putInt(160, 0).putLong(176, 0).putLong(184, 0);
            View.writeShadows(b.duplicate().order(b.order()).position(Frame.SHADOW_OFFSET),
                    f < 21 ? 0 : 100, (f & 1) == 0 ? 100 : 0);
            var out = frame.dynamicUpload.mapped.clear();
            wall(out, -3, 0xff808080, 0);
            quad(out, -1, 0, 1.5f,-4,-1, 6,-4,-1, 6,4,-1, 1.5f,4,-1);
            return out.position()/Geometry.QUAD;
        }
        if (lake || shot == Shot.STILL || shot == Shot.AIR) {
            var eye = new net.minecraft.world.phys.Vec3(0, 1.25, 0);
            double time = 8. + f/30.;
            View.writeAtmosphere(b.position(13*16), eye, time, cfg, true);
            b.position(Frame.HEADER);
            var out = frame.dynamicUpload.mapped.clear();
            quad(out, 0xff9bc8df, 0, -80,-2.45f,-80, -80,-2.45f,4, 80,-2.45f,4, 80,-2.45f,-80);
            if (shot != Shot.AIR) {
                boolean changed = water.map.begin(eye.x,eye.y,eye.z);
                if (changed) WaterChecks.patch(water.map,false,false);
                water.prepare(frame,eye,image.input,time,cfg.water(),changed,true,false,null);
                quad(out, 0xffe4763f, Geometry.GLASS|Geometry.WATER|(240<<12),
                        -80,-1.25f,-80, -80,-1.25f,4, 80,-1.25f,4, 80,-1.25f,-80);
            }
            for (int i = -3; i <= 3; i++) {
                float x = 2.5f*i, z = -9-Math.abs(i)*2, y = 1.8f-Math.abs(i)*.35f;
                quad(out, 0xff50826e, 240<<12, x,-2.5f,z, x+1.05f,-2.5f,z, x+1.05f,y,z, x,y,z);
            }
            return out.position()/Geometry.QUAD;
        }
        return QualityScene.mesh(frame.dynamicUpload.mapped);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static int pixel(ByteBuffer rgb, int x, int y) {
        return rgb.getInt(4 * ((H - 1 - y) * W + x));
    }

    static void verify(Frame frame, Kernels.Images image, ByteBuffer rgb, ByteBuffer original, int f) {
        if (sunEdge(image, f)) {
            check(image.isRayReconstruction(), "RR needed for solar edge probe");
            // Direct lighting, first tile in row two. Read before DLSS and
            // indirect bounces so temporal reconstruction cannot fake the blur.
            int x0 = Math.ceilDiv(W, 3)/2, step = 0;
            int bright = pixel(rgb, x0 - 12, H/2)&255, last = bright;
            for (int x = x0 - 11; x <= x0 + 12; x++) {
                int v = pixel(rgb, x, H/2)&255;
                step = Math.max(step, Math.abs(last-v));
                last = v;
            }
            check(bright > last + 24, "Missing direct solar edge");
            if ((f & 1) != 0) hardStep = step;
            else {
                System.out.println("RR solar edge " + (f < 21 ? "hard" : "wide") + " | maximum step " + hardStep + " to " + step);
                check(step < hardStep, "RR bypassed sun shadow smoothing");
            }
            return;
        }
        var shot = shot(f);
        if (shot == Shot.RESTORED) {
            check(rgb.mismatch(original) == -1, "Debug view persisted after disable");
            if (f == frames(image.requestedBackend) - 1) System.out.println("Stages PASS " + image.mode() + " | full image restored");
            return;
        }
        boolean lake = shot == Shot.LAKE || shot == Shot.SIMPLE;
        boolean partial = shot == Shot.AIR || shot == Shot.STILL;
        boolean large = shot == Shot.STILL || shot == Shot.AIR && image.isRayReconstruction();
        boolean pair = shot == Shot.STILL && !image.isRayReconstruction();
        if (f == 7 || f == 9 || f == 12 || lake || partial) {
            var capture = new int[W * H];
            rgb.asIntBuffer().get(capture);
            save("stages/" + image.requestedBackend, shot, capture, image.request);
        }
        if (f == 7 && !image.isUpscaling())
            check((frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET) & NativeTiles.REUSE) != 0, "Missing cache reuse");
        if (shot == Shot.ACCUMULATION) check(image.means != null, "Missing offline integration");
        if (shot == Shot.GI && !image.isRayReconstruction()) check(image.gi.active, "GI path missing");
        if (shot == Shot.NRD && !image.isRayReconstruction()) check(image.denoiser() == 3, "Missing REBLUR");
        boolean compact = shot == Shot.BYPASS || shot == Shot.SIMPLE;
        int side = (compact ? 2 : 3) + (lake || partial ? 1 : 0);
        int tileH = H / side, finalW = large ? W / 2 : Math.ceilDiv(W, side), finalH = large ? H / 2 : tileH;
        for (int y = 48; y < finalH; y += 13) for (int x = 0; x < finalW; x += 11) {
            int ref = pixel(original, (int)((x + .5) * W / finalW), (int)((y + .5) * H / finalH));
            check(pixel(rgb, x, y) == ref, "Wrong final-image sample " + shot + " at " + x + "," + y);
        }
        int[][] channel = new int[side * side][3];
        var labels = new java.util.HashSet<Integer>();
        for (int cell = 0; cell < channel.length; cell++) {
            if (large && cell < 8 && (cell % side < 2 || pair) && cell != 0 && cell != 2) continue;
            int ox = Math.ceilDiv(cell % side * W, side), oy = cell / side * tileH;
            int ink = 0, low = 255, high = 0, label = 1;
            for (int y = 1; y < tileH - 1; y++) for (int x = 1; x < W / side - 1; x++) {
                int c = pixel(rgb, ox + x, oy + y);
                check(c >>> 24 == 255, "Nonopaque stage");
                int r = c & 255, g = c >> 8 & 255, b = c >> 16 & 255;
                if (y < 32 && x < 42 && r < 90 && g > 205 && b > 180) ink++;
                if (y < 26 && x < 64) label = 31 * label + (r > 180 ? 1 : 0);
                if (y < 40) continue;
                low = Math.min(low, r);
                high = Math.max(high, r);
                channel[cell][0] += r;
                channel[cell][1] += g;
                channel[cell][2] += b;
            }
            check(ink > 20, "Missing stage label " + cell);
            if (lake || partial) check(labels.add(label), "Repeated stage label " + shot + " cell " + cell);
            if (shot == Shot.GRID || shot == Shot.BYPASS || lake && (cell%side==side-1 || cell/side==side-1))
                check(high - low > 12, "Flat stage " + cell + " range " + low + ".." + high);
        }
        if (partial) {
            check(labels.size() == (pair ? 10 : large ? 13 : 16), "Unexpected stage layout " + shot);
            check(frame.sceneUpload.mapped.getFloat(CloudHistory.SIDE) == 0, "Clouds still active");
            check((frame.sceneUpload.mapped.getInt(Volumetrics.GRID) > 0) == (shot == Shot.AIR), "Wrong air state");
            check(shot == Shot.AIR ? frame.water == null : !frame.water.scatter(), "Stale scattering");
            return;
        }
        if (lake) {
            check(frame.water.scatter() && frame.sceneUpload.mapped.getInt(Volumetrics.GRID) > 0, "Missing lake volumes");
            int surface = shot == Shot.LAKE ? 11 : 6;
            int scatter = surface + 1;
            check(channel[surface][0] > channel[scatter][0], "Water and scattering tiles swapped");
            check(channel[scatter][2] > channel[scatter][0], "Missing blue water scattering");
            return;
        }
        int material = compact ? 1 : 6;
        check(channel[material][0] > channel[material][2] && channel[material+1][2] > channel[material+1][0],
                "Material or normal tile swapped");
        if (shot == Shot.GRID) {
            check(channel[4][0] > 10_000_000 && channel[4][0] <= channel[4][1], "Invalid RTAO factors");
            check(channel[1][0] != channel[2][0], "Duplicate raw and filtered stages");
        }
    }
}
