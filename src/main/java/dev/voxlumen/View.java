package dev.voxlumen;

import net.minecraft.client.renderer.state.level.*;
import net.minecraft.world.level.dimension.DimensionType.Skybox;
import net.minecraft.world.phys.Vec3;
import org.joml.*;
import java.lang.Math;
import java.nio.ByteBuffer;

/** World space is relative to the eye. The native blit flips Y, so row 0 is the bottom. */
record View(Vec3 eye, Vector3f right, Vector3f up, Vector3f forward, float tanX, float tanY,
            float jx, float jy, RenderSize size, CameraMedium medium, float sunAngle) {
    static final float NEAR = 0.05f;
    static final int RR_MODE_BIT = 1 << 22;

    static float halton(int n, int base) {
        float digit = 1, result = 0;
        for (; n > 0; n /= base) { digit /= base; result += digit * (n % base); }
        return result;
    }

    static View of(LevelRenderState level, RenderSize size, int frame, Reconstruction mode) {
        return of(level, size, frame, mode, mode.phases);
    }

    static View of(LevelRenderState level, RenderSize size, int frame, Reconstruction mode, int phaseCount) {
        var c = level.cameraRenderState;
        var rot = c.orientation;
        return new View(c.pos, rot.transform(new Vector3f(1, 0, 0)), rot.transform(new Vector3f(0, 1, 0)),
                rot.transform(new Vector3f(0, 0, -1)), 1 / Math.max(.01f, Math.abs(c.projectionMatrix.m00())),
                1 / Math.max(.01f, Math.abs(c.projectionMatrix.m11())),
                mode.jitter(frame, 2, phaseCount), mode.jitter(frame, 3, phaseCount), size,
                ((CameraMedium.Link) c).vl$medium(), level.skyRenderState.sunAngle);
    }

    float fovY() { return (float) (2.0 * Math.atan(tanY)); }
    float aspect() { return tanX / Math.max(1e-5f, tanY); }

    /** Orthonormal eye-relative world-to-view rotation matrix (column-major / row-vector equivalent). */
    void writeWorldToView(float[] dst, int off) {
        dst[off + 0] = right.x();  dst[off + 1] = up.x();  dst[off + 2] = -forward.x(); dst[off + 3] = 0f;
        dst[off + 4] = right.y();  dst[off + 5] = up.y();  dst[off + 6] = -forward.y(); dst[off + 7] = 0f;
        dst[off + 8] = right.z();  dst[off + 9] = up.z();  dst[off + 10] = -forward.z(); dst[off + 11] = 0f;
        dst[off + 12] = 0f;        dst[off + 13] = 0f;     dst[off + 14] = 0f;          dst[off + 15] = 1f;
    }

    /** Reversed-Z infinite perspective matching sr_prepare/rr_prepare depth = NEAR / z. */
    void writeViewToClip(float[] dst, int off) {
        java.util.Arrays.fill(dst, off, off + 16, 0f);
        dst[off + 0] = 1f / tanX;
        dst[off + 5] = 1f / tanY;
        dst[off + 11] = -1f;
        dst[off + 14] = NEAR;
    }

    /** Builds the 4 matrices (cameraViewToClip, clipToCameraView, clipToPrevClip, prevClipToClip) for DLSS-FG. */
    void writeFgMatrices(View previous, float[] out64) {
        View prev = previous != null ? previous : this;
        Matrix4f proj = new Matrix4f().zero();
        proj.m00(1f / tanX).m11(1f / tanY).m23(-1f).m32(NEAR);
        Matrix4f invProj = new Matrix4f().zero();
        invProj.m00(tanX).m11(tanY).m23(1f / NEAR).m32(-1f);

        Matrix4f prevProj = new Matrix4f().zero();
        prevProj.m00(1f / prev.tanX).m11(1f / prev.tanY).m23(-1f).m32(NEAR);

        Matrix4f currViewToWorld = new Matrix4f(
                right.x(), right.y(), right.z(), 0f,
                up.x(), up.y(), up.z(), 0f,
                -forward.x(), -forward.y(), -forward.z(), 0f,
                0f, 0f, 0f, 1f);
        Matrix4f worldToPrevView = new Matrix4f(
                prev.right.x(), prev.up.x(), -prev.forward.x(), 0f,
                prev.right.y(), prev.up.y(), -prev.forward.y(), 0f,
                prev.right.z(), prev.up.z(), -prev.forward.z(), 0f,
                0f, 0f, 0f, 1f);
        float dx = (float) (eye.x - prev.eye.x);
        float dy = (float) (eye.y - prev.eye.y);
        float dz = (float) (eye.z - prev.eye.z);
        Matrix4f delta = new Matrix4f().translation(dx, dy, dz);

        Matrix4f currViewToPrevView = new Matrix4f(worldToPrevView).mul(delta).mul(currViewToWorld);
        Matrix4f clipToPrevClip = new Matrix4f(prevProj).mul(currViewToPrevView).mul(invProj);
        Matrix4f prevClipToClip = new Matrix4f(clipToPrevClip).invert();

        proj.get(out64, 0);
        invProj.get(out64, 16);
        clipToPrevClip.get(out64, 32);
        prevClipToClip.get(out64, 48);
    }

    private static void vec(ByteBuffer out, Vector3fc v, float w) {
        out.putFloat(v.x()).putFloat(v.y()).putFloat(v.z()).putFloat(w);
    }

    static Vector3f sunDirection(float angle, int tilt) {
        float y = (float) Math.cos(angle);
        double t = Math.toRadians(tilt);
        return new Vector3f(-(float) Math.sin(angle), y * (float) Math.cos(t), y * (float) Math.sin(t));
    }

    static void writeEndLight(ByteBuffer out) {
        vec(out, new Vector3f(-.7f, .34f, -1).normalize(), 1);
        vec(out, new Vector3f(.18f, .12f, .25f), 0);
    }

    private static float wrap(double value, double cycle) {
        return (float) (value - cycle * Math.floor(value / cycle));
    }
    // Bits 23..31 hold game time delta in 1/4096 s units. Bit 22 belongs to RR.
    static int fireDelta(double seconds) {
        return (int) Math.round(Math.clamp(seconds, 0., .1) * 4096) << 23;
    }
    static int flags(Config cfg) {
        return cfg.denoise() | (cfg.samples()<<8) | (cfg.stainedGlassTexture()?1<<16:0)
                | (cfg.volumetricFire()?0:Frame.VANILLA_FIRE) | (cfg.enhancedLava()?0:Frame.VANILLA_LAVA)
                | (cfg.grading().autoExposure().ordinal()<<Frame.EXPOSURE_SHIFT);
    }
    static void writeGrading(ByteBuffer out, Config.Grading g) {
        out.putFloat(g.toneMap().ordinal()).putFloat((float) Math.pow(2, g.exposureTenths() / 10.0) - 1)
           .putFloat((g.contrast() - 100) * .01f).putFloat((g.saturation() - 100) * .01f);
        // Normalize white balance to keep neutral luminance stable. Channel gains are independent.
        double warm = g.temperature() * .0065, tint = g.tint() * .0035;
        double r = Math.pow(2, warm + tint), green = Math.pow(2, -tint), b = Math.pow(2, -warm + tint);
        double white = .2126 * r + .7152 * green + .0722 * b;
        out.putFloat((float) (r / white * (g.redGain() * .01) - 1))
           .putFloat((float) (green / white * (g.greenGain() * .01) - 1))
           .putFloat((float) (b / white * (g.blueGain() * .01) - 1)).putFloat(g.vibrance() * .01f);
        double hue = Math.toRadians(g.hue());
        out.putFloat((float) (Math.cos(hue) - 1)).putFloat((float) Math.sin(hue))
           .putFloat(g.shadows() * .01f).putFloat(g.highlights() * .01f);
    }

    // Keep the 33/67 ray budgets in sync with shadowBudget() and openDiffuseRr().
    static final float LOW_SUN_RADIUS = .018f;
    private static float footprint(int width, float standard, float low, float medium, float high) {
        if (width <= 4) return standard * (width * .25f);
        if (width < 33) return standard + (low - standard) * ((width - 4) / 29f);
        if (width < 67) return low + (medium - low) * ((width - 33) / 34f);
        if (width < 100) return medium + (high - medium) * ((width - 67) / 33f);
        return high;
    }

    static void writeShadows(ByteBuffer out, int width, int smoothing) {
        // Match the solar angular radius at 4%. Keep area samples on the
        // emitter and point disks inside the shadow index padding.
        out.putFloat(footprint(width, .00465f, LOW_SUN_RADIUS, .039f, .064f))
           .putFloat(footprint(width, .20f, .52f, .82f, .998f))
           .putFloat(footprint(width, .021f, .042f, .105f, .15f))
           .putFloat(smoothing * .01f);
    }

    // Reduce in double precision so sub-block detail survives at the world border.
    static void writeAtmosphere(ByteBuffer out, Vec3 eye, double seconds, Config cfg, boolean sky) {
        writeAtmosphere(out, eye, seconds, cfg, sky, false);
    }

    static void writeAtmosphere(ByteBuffer out, Vec3 eye, double seconds, Config cfg, boolean sky, boolean end) {
        writeGrading(out, cfg.grading());
        writeShadows(out, cfg.shadowWidth(), cfg.sunShadowSmoothing());
        // Scene fills this span after it knows which liquid surfaces are resident.
        for (int i = 0; i < Frame.WATER_BYTES; i += 8) out.putLong(0);
        writeEffects(out, cfg);
        Volumetrics.write(out, cfg.volumes());
        var cloud = cfg.clouds();
        double wind = seconds * cloud.speed() * .01;
        boolean blocks = sky && !end && cloud.cartoon();
        double frequency = blocks ? 1. / cloud.tileSize() : cloud.noiseDensity() / 42000.0;
        double top = cloud.ceiling();
        // The upper wind crosses the lower wind. Both phases stop when the master speed is zero.
        double upperWind = wind * cloud.highSpeed() * .01;
        if (sky && cloud.upperVisible()) {
            out.putFloat(wrap((eye.x - 10 * upperWind) / 1800, 64)).putFloat(wrap((eye.z + 4 * upperWind) / 1800, 64))
               .putFloat(cloud.highCoverage() * .01f).putFloat(cloud.highDensity() * .01f);
        } else out.putLong(0).putLong(0);
        // Profile 3 is reserved for the single block deck. Toggling it invalidates all four cloud phases.
        out.putFloat(cloud.upperBase()).putFloat(cloud.upperDepth()).putFloat(blocks ? 3 : cloud.type()).putFloat(cloud.highType());
        double rise = sky ? Math.clamp((eye.y - top - 640) / 7200., 0., 1.) : 0;
        var fog=cfg.effects();
        boolean banks=sky && !end && rise<1 && fog.fogMode()!=0 && fog.fogDensity()>0 && fog.fogCoverage()>0;
        if (banks) {
            double speed=seconds*fog.fogSpeed()*.01, size=fog.fogSize();
            out.putFloat(wrap((eye.x-1.2*speed)/size,256)).putFloat(wrap((eye.z-.46*speed)/size,256))
               .putFloat((float)(1./size)).putFloat(fog.fogMode());
            out.putFloat(fog.fogHeight()).putFloat(fog.fogThickness()).putFloat(fog.fogCoverage()*.01f)
               .putFloat(fog.fogDensity()*.01f);
        } else out.putLong(0).putLong(0).putLong(0).putLong(0);
        out.putLong(0).putLong(0); // Volumetrics.plan appends the fog grid after the light shafts.
        // Keep the End marker separate from sky.w, which scales daylight and weather effects.
        float orbit = end ? -1 : (float) (rise * rise * (3 - 2 * rise));
        double seaScale = frequency / 35.; // Same noise lattice as the curved deck in orbit.glsl.
        out.putFloat(wrap((eye.x - 11 * wind) * seaScale, 64)).putFloat(wrap((eye.z - 5 * wind) * seaScale, 64))
           .putFloat(wrap(seconds / 3600., 1.)).putFloat(orbit);
        out.putFloat(wrap((eye.x - 11 * wind) * frequency, 256)).putFloat(wrap((eye.z - 5 * wind) * frequency, 256))
           .putFloat((float) eye.y).putFloat(cloud.shadows() * .01f);
        out.putFloat(cloud.height()).putFloat(blocks ? cloud.layerDepth() : cloud.thickness()).putFloat(cloud.coverage() * .01f)
           .putFloat(cloud.enabled() ? cloud.density() * .01f : 0);
        boolean active = sky && orbit < 1 && cloud.enabled() && cloud.density() > 0 && cloud.coverage() > 0;
        int side = active ? CloudHistory.side(out.getInt(9*16+12), cloud.quality(), cfg.effects().cloudResolution()) : 0;
        out.putFloat((float) frequency).putFloat(cloud.detail())
           .putFloat(side).putFloat(10 + 6 * cloud.quality());
    }

    static void writeEffects(ByteBuffer out, Config cfg) {
        var e=cfg.effects();
        int flags=e.adaptiveRendering() ? 0 : Frame.NO_ADAPTIVE;
        if (!e.atmosphere()) flags |= Frame.SIMPLE_SKY;
        if (e.progressive()) flags |= Frame.PROGRESSIVE;
        if (e.restirGI()) flags |= Frame.RESTIR_GI;
        if (cfg.stageDebug()) flags |= Frame.STAGE_DEBUG;
        flags |= ((e.subsurfaceScattering()-100)&255)<<Frame.SCATTER_SHIFT;
        if (cfg.water().vanilla()) flags |= Frame.VANILLA_WATER;
        // Bits 4..5 carry the sky occlusion level. Keep these in the cached view.
        if (cfg.labPbr()) flags |= (cfg.parallaxMode()<<6) | (cfg.parallaxDepth()<<7);
        out.putInt(flags).putFloat(e.fogMode()==0 ? -1 : (e.fogDensity()-100)*.01f).putFloat((e.skySaturation()-100)*.01f)
           .putFloat((cfg.volumes().density()-100)*.01f);
        out.putFloat((e.sunHalo()-100)*.01f).putFloat((e.nightBrightness()-100)*.01f)
           .putFloat((e.lensFlare()-100)*.01f).putFloat((e.bloomStrength()-100)*.01f);
        // Material packs supply their own emission. Keep the integrated gain in the saved settings.
        out.putFloat(cfg.labPbr() ? -1 : (e.oreGlow()-100)*.01f).putFloat((e.particleGlow()-100)*.01f)
           .putFloat((e.portalGlow()-100)*.01f).putFloat((e.glassTintStrength()-100)*.01f);
        out.putFloat((e.endSkyDetail()-100)*.01f).putFloat(0).putFloat((e.fillLightStrength()-100)*.01f).putFloat(0);
        var lens=cfg.lens();
        out.putFloat(lens.depthOfField()?lens.dofStrength()*.01f:0)
           .putFloat(lens.autoFocus()?0:1f/lens.focusDistance())
           .putFloat(lens.catEye()?lens.catEyeStrength()*.01f:0).putFloat(cfg.specularBounces());
        // Keep AO independent of both distant terrain flags and the reflection limit.
        if (e.rtao() && e.aoStrength()>0 && e.fillLightStrength()>0 && cfg.bounces()>=2)
            out.putFloat(e.aoStrength()*.01f).putFloat(e.aoRadius()*.01f);
        else out.putLong(0);
        out.putLong(0);
    }

    boolean underWater() { return medium == CameraMedium.WATER; }

    // Compare with the start of this exposure, never just the last frame. Ignore sample jitter.
    boolean sameCamera(View other) {
        return other != null && size.equals(other.size) && medium == other.medium
                && eye.distanceToSqr(other.eye) < 1e-12
                && right.distanceSquared(other.right) < 1e-12f && up.distanceSquared(other.up) < 1e-12f
                && Math.abs(tanX - other.tanX) < 1e-6f && Math.abs(tanY - other.tanY) < 1e-6f;
    }

    boolean accepts(View previous) {
        // A time jump changes indirect skylight even when an icy wall stays in
        // exactly the same place. Normal day/night drift and angle wrap are safe.
        return previous != null && size.equals(previous.size) && medium == previous.medium &&
                eye.distanceToSqr(previous.eye) < 64 && forward.dot(previous.forward) > .7f &&
                Math.cos(sunAngle - previous.sunAngle) > .99;
    }

    boolean write(ByteBuffer out, View previous, LevelRenderState state, int w, int h, int frame,
                  Config cfg, boolean showOutline, boolean upscaling, boolean rayReconstruction, float far) {
        boolean accept = accepts(previous);
        View old = accept ? previous : this;
        vec(out, right, tanX); vec(out, up, tanY); vec(out, forward, far);
        vec(out, old.right, old.tanX); vec(out, old.up, old.tanY);
        vec(out, old.forward, upscaling ? 1 : 0);
        out.putFloat((float) (eye.x - old.eye.x)).putFloat((float) (eye.y - old.eye.y))
           .putFloat((float) (eye.z - old.eye.z)).putFloat(accept ? 1 : 0);
        var sky = state.skyRenderState;
        boolean end = sky.skybox == Skybox.END;
        boolean sun = sky.skybox != Skybox.NONE && !end && sky.skyColor != null;
        if (end) writeEndLight(out);
        else {
            vec(out, sunDirection(sky.sunAngle, cfg.celestialTilt()), sun ? Math.clamp(sky.rainBrightness, 0, 1) : 0);
            if (sun) vec(out, sky.skyColor, 1);
            else vec(out, new Vector3f(state.cameraRenderState.fogData.color.x, state.cameraRenderState.fogData.color.y,
                    state.cameraRenderState.fogData.color.z), 0);
        }
        out.putInt(size.width()).putInt(size.height()).putInt(w).putInt(h);
        int flags = flags(cfg) | (rayReconstruction ? RR_MODE_BIT : 0);
        // RR owns denoising. Resolve that choice before LightSet and NativeTiles route the frame.
        if (rayReconstruction && (flags & 255) >= Nrd.REBLUR) flags = (flags & ~255) | 2;
        out.putInt(frame).putInt(cfg.bounces()).putInt(flags).putInt(medium.ordinal());
        out.putFloat(jx).putFloat(jy).putFloat(old.jx).putFloat(old.jy);
        if (showOutline && state.blockOutlineRenderState != null) {
            var pos = state.blockOutlineRenderState.pos();
            out.putFloat((float) (pos.getX() - eye.x)).putFloat((float) (pos.getY() - eye.y))
               .putFloat((float) (pos.getZ() - eye.z)).putFloat(1);
        } else out.putLong(0).putLong(0);
        writeAtmosphere(out, eye, (state.gameTime + (double) state.worldPartialTicks) / 20, cfg, sun, end);
        if (end) out.putFloat(Frame.EFFECTS + 52, EndSky.fight(state) * cfg.effects().endDragonDarkening() * .01f);
        out.putLong(0).putLong(0); // hand ranges, dense lighting flag and emitter count
        if (out.position()!=Frame.VIEW_BYTES) throw new IllegalStateException("Wrong GPU view layout");
        var weather=((Weather.Link)state.cameraRenderState).vl$weather();
        if (weather.spectator) out.putInt(Frame.EFFECTS, out.getInt(Frame.EFFECTS) | Frame.SPECTATOR);
        weather.write(out,state.weatherRenderState,eye,
                state.gameTime,state.worldPartialTicks,sun);
        if (!cfg.effects().precipitation()) out.putFloat(Frame.WEATHER_OFFSET + 12, 0);
        return !accept;
    }

    // Bounds apply only to the first ray. Glass can bend subsequent rays outside the box.
    void writeHandRange(ByteBuffer out, ByteBuffer vertices, int worldQuads) {
        int start = worldQuads * Geometry.QUAD;
        if (start == vertices.position()) {
            out.putLong(Frame.VIEW_BYTES - 16, 0);
            return;
        }
        float x0 = 1, y0 = 1, x1 = -1, y1 = -1;
        for (int i = start; i < vertices.position(); i += Geometry.STRIDE) {
            float x = vertices.getFloat(i), y = vertices.getFloat(i + 4), z = vertices.getFloat(i + 8);
            float depth = forward.dot(x, y, z);
            float u = right.dot(x, y, z) / (tanX * depth), v = up.dot(x, y, z) / (tanY * depth);
            if (!(depth > .0001f) || !Float.isFinite(u) || !Float.isFinite(v)) {
                // Primitives crossing the eye plane can reach any part of the viewport.
                x0 = y0 = -1;
                x1 = y1 = 1;
                break;
            }
            x0 = Math.min(x0, u); x1 = Math.max(x1, u);
            y0 = Math.min(y0, v); y1 = Math.max(y1, v);
        }
        out.putInt(Frame.VIEW_BYTES - 16, range(x0, x1, size.width()));
        out.putInt(Frame.VIEW_BYTES - 12, range(y0, y1, size.height()));
    }

    private static int range(float low, float high, int size) {
        // Half-open pixel interval with a two-pixel guard for jitter and rounding.
        int min = (int) Math.max(0, (low + 1) * (.5f * size) - 2);
        int max = (int) Math.min(size, (high + 1) * (.5f * size) + 3);
        return min | (max << 16);
    }
}
