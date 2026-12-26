package dev.voxlumen;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ViewArea;
import java.util.ArrayDeque;
import java.util.ArrayList;
import static org.lwjgl.vulkan.VK12.vkEndCommandBuffer;

public final class PathRenderer implements AutoCloseable {
    private final Gpu gpu;
    private Config config;
    private final Accel accel;
    private final Kernels kernels;
    private final Dynamic dynamic;
    private final ArrayDeque<Frame> available = new ArrayDeque<>();
    private final ArrayList<Frame> frames = new ArrayList<>();
    private Scene scene;
    private ViewArea area;
    private Kernels.Images images;
    private View previous;
    private int number;
    private boolean closed;
    private final FrameStats stats = new FrameStats();

    public PathRenderer(VulkanDevice device,Config cfg) {
        gpu=new Gpu(device);
        config=cfg;
        accel=new Accel(gpu);
        kernels=new Kernels(gpu);
        dynamic=new Dynamic(cfg.dynamicQuads());
    }
    public void draw(Minecraft minecraft,boolean showOutline) {
        var game=minecraft.gameRenderer;
        var target=game.mainRenderTarget();
        int width=target.width,height=target.height;
        if (width<=0 || height<=0) return;
        if (!(target.getColorTexture() instanceof VulkanGpuTexture color) || color.getFormat()!=GpuFormat.RGBA8_UNORM)
            throw new IllegalStateException("VoxLumen requires a Vulkan RGBA8_UNORM main target");
        var level=minecraft.levelRenderer;
        var state=game.gameRenderState();
        var updated=Config.current();
        if (!config.equals(updated)) {
            if (scene!=null) scene.settings(updated);
            config=updated;
            previous=null;
        }
        if (scene==null || level.viewArea()!=area || state.levelRenderState.shouldResetSkyRenderer) {
            area=level.viewArea();
            if (scene!=null) gpu.later(scene::close);
            scene=new Scene(gpu,accel,config);
            if (images!=null) images.resetExposure();
            previous=null;
        }
        if (available.isEmpty()) {
            if (frames.size()>=8) throw new IllegalStateException("More than eight in-flight renders without retirement");
            var frame=new Frame(gpu,accel,kernels.descriptors,config.dynamicQuads());
            frames.add(frame); available.add(frame);
        }
        var frame=available.removeFirst();
        boolean visible=showOutline && !state.guiRenderState.isHudHidden && !state.levelRenderState.cameraRenderState.isPanoramicMode;
        dynamic.collect(minecraft,frame.dynamicUpload.mapped,config.firstPersonPlayer());
        var cmd=gpu.encoder.allocateAndBeginTransientCommandBuffer();
        Gpu.sync(cmd);
        frame.start(cmd,stats);
        if (images==null || images.width!=width || images.height!=height || images.request!=config.reconstruction()) {
            var replacement=kernels.new Images(width,height,config.reconstruction());
            if (images!=null) gpu.later(images::close);
            images=replacement;
            previous=null;
        }
        var size=images.input;
        var view=View.of(state.levelRenderState,size,number,images.jitterMode());
        boolean reset=view.write(frame.sceneUpload.mapped,previous,state.levelRenderState,width,height,number,config,visible,
                images.dlss!=null && images.dlss.available());
        view.writeHandRange(frame.sceneUpload.mapped,frame.dynamicUpload.mapped,dynamic.handStart());
        var state3d=state.levelRenderState;
        var weather=((Weather.Link)state3d.cameraRenderState).vl$weather();
        frame.lightning=weather.lightning;
        frame.puddles=config.rainPuddles()?weather.puddles:null;
        var contacts=minecraft.level instanceof WaterContacts.Source source ? source.vl$contacts().snapshot():null;
        var tlas=scene.build(cmd,frame,level,view,dynamic,(state3d.gameTime+(double)state3d.worldPartialTicks)/20,contacts);
        kernels.record(cmd,frame,tlas,dynamic.views(),images,size,(number&1)!=0,color.vkImage(),view.jx(),view.jy(),reset,System.nanoTime());
        // Absorption is now integrated along the ray. Preserve all other vanilla HUD effects.
        if(view.underWater())state3d.playerRenderState.waterOverlay=null;
        if (reset) Config.LOG.info("VoxLumen | {} | {}x{} -> {}x{} | {} spp | denoise {}",
                images.mode(),size.width(),size.height(),width,height,config.samples(),config.denoise());
        frame.end(cmd);
        Gpu.check(vkEndCommandBuffer(cmd),"finish path trace");
        gpu.encoder.execute(cmd);
        gpu.later(() -> { if (!closed) available.addLast(frame); });
        previous=view;
        number++;
        if (config.diagnostics()) diagnostics(size,minecraft.gui.screen()==null && minecraft.gui.overlay()==null);
    }
    private void diagnostics(RenderSize size,boolean playing) {
        var snapshot=stats.sample(System.nanoTime(),playing);
        if (snapshot==null) return;
        Config.LOG.info("VoxLumen | {} world FPS | P99 {} ms | RT GPU avg {} ms | {}x{} -> {}x{} | {} | {} sections | {} dynamic quads",
                Math.round(snapshot.fps()*10)/10.0,Math.round(snapshot.p99Millis()*100)/100.0,
                gpu.timeBits>0 ? Math.round(stats.gpuMs()*100)/100.0 : "N/A",
                size.width(),size.height(),images.width,images.height,images.mode(),scene.size(),
                dynamic.worldQuads()+dynamic.selfQuads()+dynamic.handQuads());
    }
    @Override public void close() {
        if (closed) return;
        closed=true;
        gpu.later(() -> {
            frames.forEach(Frame::close);
            if (scene!=null) scene.close();
            if (images!=null) images.close();
            kernels.close();
            accel.close();
        });
    }
}
