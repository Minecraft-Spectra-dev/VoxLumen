package dev.voxlumen;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.ViewArea;
import java.util.ArrayDeque;
import java.util.ArrayList;
import static org.lwjgl.vulkan.VK12.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK12.vkEndCommandBuffer;

public final class PathRenderer implements AutoCloseable {
    private final Gpu gpu;
    private Config config;
    private final Accel accel;
    private final Kernels kernels;
    private final Flashback flashback = Flashback.connect();
    private DistantTerrain distant = new DistantTerrain();
    private final LabPbr materials=new LabPbr();
    private Dynamic dynamic;
    private int dynamicBudget, terrainBudget;
    private final ArrayDeque<Frame> available = new ArrayDeque<>();
    private final ArrayList<Frame> frames = new ArrayList<>();
    private Scene scene;
    private ClientLevel world;
    private ViewArea area;
    private Kernels.Images images;
    private FrameGen.Session frameGen;
    private FrameGen.Backend lastFgRequest = FrameGen.Backend.OFF;
    private long lastFgLibGen = -1L;
    private View previous;
    private double previousSeconds;
    private int number;
    private boolean closed;
    private final FrameStats stats = new FrameStats();

    public PathRenderer(VulkanDevice device, Config cfg) {
        gpu = new Gpu(device);
        config = cfg;
        accel = new Accel(gpu);
        kernels = new Kernels(gpu);
        dynamicBudget = cfg.dynamicQuads();
        terrainBudget = cfg.memoryMiB();
        dynamic = new Dynamic(dynamicBudget);
    }

    public void draw(Minecraft minecraft, boolean showOutline, GpuBufferSlice fog) {
        var game = minecraft.gameRenderer;
        var target = game.mainRenderTarget();
        int width = target.width, height = target.height;
        if (width <= 0 || height <= 0) return;
        if (!(target.getColorTexture() instanceof VulkanGpuTexture color) || color.getFormat() != GpuFormat.RGBA8_UNORM)
            throw new IllegalStateException("VoxLumen requires a Vulkan RGBA8_UNORM main target");
        var level = minecraft.levelRenderer;
        var state = game.gameRenderState();
        boolean seek = flashback != null && flashback.beginFrame();
        boolean direct = flashback != null && flashback.directPresentation();
        if (seek) {
            previous = null;
            if (images != null) images.resetExposure();
            number = 0;
        }
        var updated = Config.current();
        if (!config.equals(updated)) {
            LibraryPrompts.onPreviewChange(minecraft, config, updated);
            if (scene != null) scene.settings(updated);
            config = updated;
            previous = null;
        }
        // A live slider preview must not rebuild the world or reallocate in-flight buffers.
        boolean resizeTerrain = false;
        if ((dynamicBudget != config.dynamicQuads() || terrainBudget != config.memoryMiB()) && Config.isApplied(config)) {
            if (dynamicBudget != config.dynamicQuads()) {
                dynamicBudget = config.dynamicQuads();
                dynamic = new Dynamic(dynamicBudget);
            }
            resizeTerrain = terrainBudget != config.memoryMiB();
            terrainBudget = config.memoryMiB();
        }
        // Sky reload is a resource event. A world change can also happen at
        // matching coordinates and must never validate the old radiance/meter.
        if (scene == null || resizeTerrain || minecraft.level != world || level.viewArea() != area || state.levelRenderState.shouldResetSkyRenderer) {
            // Retire both observers before either provider can publish the new world's first tiles.
            // A view-distance change can replace the ViewArea without rebuilding resident LOD meshes.
            if (world != null && world != minecraft.level) {
                distant.close();
                distant = new DistantTerrain();
            }
            world = minecraft.level;
            area = level.viewArea();
            if (scene != null) gpu.later(scene::close);
            scene = new Scene(gpu, accel, config);
            if (images != null) images.resetExposure();
            previous = null;
        }
        // Only retired slots are eligible for replacement. A GPU submission can still
        // refer to other entries in frames until the encoder returns them to available.
        while (!available.isEmpty() && available.getFirst().dynamicUpload.bytes != dynamicBudget * Geometry.QUAD) {
            var old = available.removeFirst();
            frames.remove(old);
            old.close();
        }
        if (available.isEmpty()) {
            if (frames.size() >= 8) throw new IllegalStateException("More than eight in-flight renders without retirement");
            var frame = new Frame(gpu, accel, kernels.descriptors, dynamicBudget);
            frames.add(frame);
            available.add(frame);
        }
        var frame = available.removeFirst();
        boolean visible = showOutline && !state.guiRenderState.isHudHidden
                && !state.levelRenderState.cameraRenderState.isPanoramicMode;

        long libGen = RuntimeLibraries.generation();
        var dlssPreset = switch (config.upscaler()) {
            case DLSS -> config.dlssPreset();
            case DLSS_RR -> config.rrPreset();
            default -> DlssPreset.AUTO;
        };
        var fsrVersion = config.upscaler() == Upscaler.Backend.FSR ? config.fsrVersion() : FsrVersion.AUTO;
        var previousImages = images;
        if (images == null || images.width != width || images.height != height
                || images.requestedBackend != config.upscaler()
                || images.request != config.reconstruction()
                || images.dlssPreset != dlssPreset || images.fsrVersion != fsrVersion
                || (images.upscaler == null && config.upscaler() != Upscaler.Backend.NATIVE
                    && config.reconstruction() != Reconstruction.NATIVE && images.libraryGeneration != libGen)) {
            images = kernels.new Images(width, height, config.upscaler(), config.reconstruction(), false,
                    dlssPreset, fsrVersion);
            previous = null;
        }
        var size = images.input;
        var view = View.of(state.levelRenderState, size, number, images.jitterMode(), images.jitterPhases());
        distant.projection(view, width, height);
        var layer = distant.collect(minecraft, fog);
        dynamic.collect(minecraft, frame.dynamicUpload.mapped, config, layer);
        if (materials.refresh(gpu, config.labPbr())) previous=null;
        if (config.stageDebug()) images.debugChinese = minecraft.getLanguageManager().getSelected().startsWith("zh_");

        // Async FG owns stable snapshots. A single-queue context references the upscaler's
        // depth and motion directly and must release its views before those images retire.
        // The editor composites a separate viewport. Exports never present
        // their captured frames through the swapchain.
        // Full-screen motion and depth guides cannot describe a tiled debug view.
        var requestedFg = direct || config.stageDebug() ? FrameGen.Backend.OFF : config.frameGen();
        boolean fgChanged = requestedFg != lastFgRequest
                || (frameGen != null && !frameGen.asyncCompute && images != previousImages)
                || (frameGen != null && (frameGen.width != width || frameGen.height != height
                    || frameGen.renderW != size.width() || frameGen.renderH != size.height()))
                || (frameGen == null && requestedFg != FrameGen.Backend.OFF && lastFgLibGen != libGen);
        if (fgChanged) {
            retireFrameGen();
            lastFgRequest = requestedFg;
            lastFgLibGen = libGen;
            if (requestedFg != FrameGen.Backend.OFF) {
                try {
                    frameGen = new FrameGen.Session(gpu, requestedFg, width, height,
                            size.width(), size.height(), VK_FORMAT_R8G8B8A8_UNORM);
                } catch (java.io.IOException | RuntimeException | LinkageError e) {
                    Config.LOG.warn("{} unavailable: {}", requestedFg.label, e.toString());
                }
            }
        }
        // If last frame's async dispatch failed, release its views before retiring guides.
        if (frameGen != null && !frameGen.available()) retireFrameGen();
        if (previous == null || fgChanged) stats.resetWindow();
        if (previousImages != null && previousImages != images) gpu.later(previousImages::close);
        try {
            images.enableNativeGuides(frameGen != null);
        } catch (RuntimeException | LinkageError ex) {
            Config.LOG.warn("Native frame-generation guides unavailable, rendering without FG", ex);
            retireFrameGen();
        }
        if (frameGen != null) {
            FrameGen.attach(frameGen, config.frameGenMultiplier());
            frameGen.waitSlotOnEncoder(gpu.encoder);
        } else {
            FrameGen.attach(null, 2);
        }

        var cmd = gpu.encoder.allocateAndBeginTransientCommandBuffer();
        Gpu.sync(cmd);
        frame.start(cmd, stats, config.diagnostics());
        frame.exportFrameMillis = flashback == null ? 0 : flashback.frameMillis();
        if(materials.bind(gpu,cmd,frame.sceneUpload.mapped,dynamic.textureSlots(),minecraft.getResourceManager()))
            previous=null;

        float limit = Scene.traceDistance(level);
        if (layer != null) limit = DistantTerrain.nearRange(limit, view.eye().y - minecraft.level.getSeaLevel());
        boolean reset = view.write(frame.sceneUpload.mapped, previous, state.levelRenderState, width, height, number,
                config, visible, images.isUpscaling(), images.isRayReconstruction(), limit);
        view.writeHandRange(frame.sceneUpload.mapped, frame.dynamicUpload.mapped, dynamic.handStart());
        var state3d = state.levelRenderState;
        var weather = ((Weather.Link) state3d.cameraRenderState).vl$weather();
        if (weather.skyOcclusion.active && frame.sceneUpload.mapped.getFloat(Frame.SKY_OFFSET + 12) > .5f) {
            frame.skyOcclusion = weather.skyOcclusion;
            java.util.Arrays.fill(frame.readySections, 0);
        }
        frame.lightning = config.effects().lightning() ? weather.lightning : null;
        frame.puddles = config.rainPuddles() ? weather.puddles : null;
        var contacts = minecraft.level instanceof WaterContacts.Source source ? source.vl$contacts().snapshot() : null;
        if (seek) scene.resetTimeline(contacts);
        double seconds = (state3d.gameTime + (double) state3d.worldPartialTicks) / 20;
        var header = frame.sceneUpload.mapped;
        if (layer != null) distant.write(minecraft, layer, frame, cmd);
        if (!reset) header.putInt(Frame.FLAGS_OFFSET, header.getInt(Frame.FLAGS_OFFSET) | View.fireDelta(seconds - previousSeconds));
        previousSeconds = seconds;
        var tlas = scene.build(cmd, frame, level, view, dynamic, seconds, contacts, kernels, limit);
        frame.mark(cmd, FrameStats.Stage.SCENE);
        long exposureTime = frame.exportFrameMillis > 0 ? flashback.outputNanos() : System.nanoTime();
        // Keep metering the first frame while terrain arrives during export warmup.
        if (frame.exportFrameMillis > 0 && exposureTime == 0) images.resetExposure();
        kernels.record(cmd, frame, tlas, dynamic.views(), images, size, (number & 1) != 0,
                color.vkImage(), view, reset, exposureTime);
        // Absorption is now integrated along the ray. Preserve all other vanilla HUD effects.
        if (view.underWater()) state3d.playerRenderState.waterOverlay = null;
        // A provider can fail during record(). Its depth and motion then describe an
        // earlier frame. Do not interpolate the spatial fallback with stale guides.
        if (frameGen != null && images.upscaler != null && !images.isUpscaling()) retireFrameGen();
        if (frameGen != null) {
            frameGen.observeWorldTime(stats.gpuMs());
            frameGen.captureWorld(cmd, color.vkImage(), images.depthImage(), images.motionImage(), view, previous, reset);
        }
        if (reset) Config.LOG.info("VoxLumen | {} | FG: {} | {}x{} -> {}x{} | {} spp | denoise {}",
                images.mode(), fgModeLabel(), size.width(), size.height(), width, height, config.samples(), images.denoiserName());
        frame.end(cmd);
        Gpu.check(vkEndCommandBuffer(cmd), "finish path trace");
        gpu.encoder.execute(cmd);
        if (flashback != null) flashback.renderEditor(target, state3d.cameraRenderState);
        // A moving or submerged camera still benefits from preparing the next
        // frame during presentation. The surface limits native overlap to one
        // outstanding image and checks queue, backend and swapchain support.
        FrameGen.nativeWorld(!direct && !reset && config.denoise() == 2 &&
                config.effects().adaptiveRendering() && !config.effects().progressive(), images.isUpscaling());
        gpu.later(() -> { if (!closed) available.addLast(frame); });
        previous = view;
        number++;
        if (config.diagnostics()) diagnostics(size, minecraft.gui.screen() == null && minecraft.gui.overlay() == null);
    }

    private void retireFrameGen() {
        if (frameGen == null) return;
        var old = frameGen;
        FrameGen.detach(old);
        FrameGen.flushPacer();
        gpu.later(old::close);
        frameGen = null;
        stats.resetWindow();
    }

    private String fgModeLabel() {
        if (config.frameGen() == FrameGen.Backend.OFF) return "Off";
        if (config.stageDebug()) return "Paused (stage debug)";
        if (lastFgRequest == FrameGen.Backend.OFF) return "Off (Flashback)";
        if (frameGen == null || !frameGen.available()) return config.frameGen().label + " (unavailable)";
        int mult = Math.min(config.frameGenMultiplier(), frameGen.maxMultiFrame + 1);
        return frameGen.backend.label + " " + mult + "x";
    }

    private void diagnostics(RenderSize size, boolean playing) {
        var snapshot = stats.sample(System.nanoTime(), playing, FrameGen.presentedCount());
        if (snapshot == null) return;
        String presentedInfo = (frameGen != null && frameGen.active() && snapshot.presentedFps() > 0)
                ? " (" + (Math.round(snapshot.presentedFps() * 10) / 10.0) + " presented FPS)"
                : "";
        Config.LOG.info("VoxLumen | {} world FPS{} | P99 {} ms | RT GPU avg {} ms | GPU stages [{}] | {}x{} -> {}x{} | {} | FG: {} | {} sections | {} dynamic quads",
                Math.round(snapshot.fps() * 10) / 10.0, presentedInfo, Math.round(snapshot.p99Millis() * 100) / 100.0,
                snapshot.gpuMean() > 0 ? Math.round(snapshot.gpuMean() * 100) / 100.0 : "N/A", snapshot.stages(),
                size.width(), size.height(), images.width, images.height, images.mode(), fgModeLabel(), scene.size(),
                dynamic.worldQuads() + dynamic.selfQuads() + dynamic.handQuads());
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        distant.close();
        var fg = frameGen;
        frameGen = null;
        FrameGen.detach(fg);
        FrameGen.flushPacer();
        gpu.later(() -> {
            frames.forEach(Frame::close);
            if (fg != null) fg.close();
            if (scene != null) scene.close();
            if (images != null) images.close();
            materials.close();
            kernels.close();
            accel.close();
        });
    }
}
