package dev.voxlumen;

import java.nio.ByteBuffer;
import static org.lwjgl.vulkan.VK12.*;

/** Spatial diffuse reuse has no history buffers, only a lazily compiled pipeline. */
final class IndirectReservoirs implements AutoCloseable {
    private final Gpu gpu;
    private long pipeline;
    private boolean failed;
    boolean active;

    IndirectReservoirs(Gpu gpu) {
        this.gpu=gpu;
    }

    static boolean requested(ByteBuffer view) {
        int flags=view.getInt(Frame.FLAGS_OFFSET);
        return (view.getInt(Frame.EFFECTS)&(Frame.RESTIR_GI|Frame.PROGRESSIVE))==Frame.RESTIR_GI &&
                view.getInt(Frame.PATH_DEPTH_OFFSET)==2 && (flags&255)>=2 && (flags&View.RR_MODE_BIT)==0 &&
                view.getInt(Frame.MEDIUM_OFFSET)==CameraMedium.AIR.ordinal();
    }

    long program(long layout,ByteBuffer view,long ordinary) {
        active=false;
        if(failed || !requested(view) || (view.getInt(Frame.FLAGS_OFFSET)&NativeTiles.TRACK)!=0) return ordinary;
        if(pipeline==0) {
            try {
                pipeline=gpu.pipeline(layout,"indirect_gi");
            } catch(RuntimeException ex) {
                failed=true;
                Config.LOG.warn("ReSTIR GI unavailable, keeping ordinary indirect lighting",ex);
                return ordinary;
            }
        }
        active=true;
        return pipeline;
    }

    @Override public void close() {
        if(pipeline!=0) vkDestroyPipeline(gpu.d,pipeline,null);
    }
}
