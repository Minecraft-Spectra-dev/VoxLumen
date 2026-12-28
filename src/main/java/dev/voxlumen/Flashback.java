package dev.voxlumen;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Flashback owns the replay clock, editor viewport and offscreen export loop. */
final class Flashback {
    private static final String ROOT = "com.moulberry.flashback.";
    private final Method server, replayTick, exporting, exportTick, settings, framerate;
    private final Field replayPaused, job;
    private Object session;
    private double tick, fps;
    private long outputFrame;
    private boolean paused, disabled, editing;
    private Editor editor;

    static Flashback connect() {
        if (!FabricLoader.getInstance().isModLoaded("flashback")) return null;
        try {
            var bridge = new Flashback(type("Flashback"));
            try {
                bridge.editor = new Editor();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Config.LOG.warn("Flashback editor overlays unavailable", e);
            }
            return bridge;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Config.LOG.warn("Flashback replay clock unavailable", e);
            return null;
        }
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(ROOT + name, false, Flashback.class.getClassLoader());
    }

    Flashback(Class<?> host) throws ReflectiveOperationException {
        server = host.getMethod("getReplayServer");
        replayTick = server.getReturnType().getMethod("getPartialReplayTick");
        replayPaused = server.getReturnType().getField("replayPaused");
        exporting = host.getMethod("isExporting");
        job = host.getField("EXPORT_JOB");
        exportTick = job.getType().getMethod("getCurrentTickDouble");
        settings = job.getType().getMethod("getSettings");
        framerate = settings.getReturnType().getMethod("framerate");
    }

    /** Discard temporal history on replay changes and seeks, even with a stationary camera. */
    boolean beginFrame() {
        if (disabled) return false;
        editing = false;
        try {
            Object replay = server.invoke(null);
            if (replay == null) return advance(null, 0, false, 0);
            if ((boolean)exporting.invoke(null)) {
                Object export = job.get(null);
                double rate = (double)framerate.invoke(settings.invoke(export));
                if (!(rate > 0 && Double.isFinite(rate))) throw new IllegalArgumentException("Invalid export rate");
                return advance(export, (double)exportTick.invoke(export), false, rate);
            }
            if (editor != null) {
                try {
                    editing = (boolean)editor.active.invoke(null);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    disableEditor(e);
                }
            }
            return advance(replay, (double)replayTick.invoke(replay), replayPaused.getBoolean(replay), 0);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            disabled = true;
            editing = false;
            Config.LOG.warn("Disabling Flashback replay clock", e);
            return advance(null, 0, false, 0);
        }
    }

    private boolean advance(Object next, double nextTick, boolean nextPaused, double rate) {
        double delta = nextTick - tick;
        // Manual steps while paused and jumps beyond the water solver's 0.75 s window.
        boolean reset = next != session || delta < 0 || (rate == 0 && delta > 15) || (paused && nextPaused && delta != 0);
        // The exporter can render the same output frame many times during warmup.
        if (session != next) outputFrame = 0;
        else if (rate > 0 && delta > 0) outputFrame++;
        session = next;
        tick = nextTick;
        paused = nextPaused;
        fps = rate;
        return reset;
    }

    long outputNanos() { return Math.round(outputFrame * 1e9 / fps); }
    float frameMillis() { return fps > 0 ? (float)(1000 / fps) : 0; }
    boolean directPresentation() { return editing || fps > 0; }

    // GameMixin redirects LevelRenderer.render, so Flashback's usual HEAD and
    // RETURN hooks for mouse picking, markers and camera paths do not run.
    private static final class Editor {
        final Method active, render;
        final Field projection, orientation;

        Editor() throws ReflectiveOperationException {
            var ui = type("editor.ui.ReplayUI");
            active = ui.getMethod("isActive");
            projection = ui.getField("lastProjectionMatrix");
            orientation = ui.getField("lastViewQuaternion");
            render = type("visuals.WorldRenderHook").getMethod("renderHook", PoseStack.class, CameraRenderState.class);
        }
    }

    void renderEditor(RenderTarget target, CameraRenderState camera) {
        if (!editing) return;
        try {
            editor.projection.set(null, new Matrix4f(camera.projectionMatrix));
            editor.orientation.set(null, new Quaternionf(camera.orientation));
            var pose = new PoseStack();
            pose.mulPose(camera.viewRotationMatrix);
            // The ray pass only writes main color. Discard stale HUD depth.
            RenderSystem.getDevice().createCommandEncoder().clearDepthTexture(target.getDepthTexture(), 0);
            var modelView = RenderSystem.getModelViewStack();
            modelView.pushMatrix();
            try {
                modelView.identity();
                editor.render.invoke(null, pose, camera);
            } finally {
                modelView.popMatrix();
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            disableEditor(e);
        }
    }

    private void disableEditor(Throwable e) {
        editing = false;
        editor = null;
        Config.LOG.warn("Disabling Flashback editor overlays", e);
    }
}
