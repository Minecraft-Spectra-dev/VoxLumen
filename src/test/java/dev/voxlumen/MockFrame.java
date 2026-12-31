package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import java.util.Arrays;

/** Real descriptor, memory, pipeline and build-info packing against a non-rendering driver double. */
public final class MockFrame {
    public static void exercise() {
        if (!(MockFrame.class.getClassLoader() instanceof MockRecorder)) throw new AssertionError("Mock loader required");
        var gpu=new Gpu(null);
        var stats=new FrameStats();
        long[] textures=new long[64];
        Arrays.fill(textures,701);
        try (var accel=new Accel(gpu); var kernels=new Kernels(gpu);
             var frame=new Frame(gpu,accel,kernels.descriptors,1024);
             var arena=new Arena(gpu,128)) {
            // Programs missing from the list would still compile on the render thread.
            if (MockVk.programCount()!=Pipelines.PROGRAMS.size()) throw new AssertionError("Unprepared scene programs");
            for (int i=0;i<3;i++) {
                boolean odd=(i&1)!=0;
                int width=i==2 ? 641:320, height=i==2 ? 399:180;
                try (var images=kernels.new Images(width,height,Reconstruction.NATIVE);
                     var stack=MemoryStack.stackPush()) {
                    frame.start(null,stats,i==1);
                    accel.begin();
                    accel.ensureIndices(null,i==2 ? 8193 : 72);
                    frame.sceneUpload.mapped.putInt(144,width).putInt(148,height).putFloat(44,120);
                    frame.sceneUpload.mapped.putFloat(Frame.SKY_OFFSET+12,i>0?1:0);
                    frame.sceneUpload.mapped.position(13*16);
                    var settings=ProbeSettings.baseline();
                    settings.setProperty("fogMode","1");
                    if(i==1)settings.setProperty("volumetricLighting","false");
                    View.writeAtmosphere(frame.sceneUpload.mapped,new net.minecraft.world.phys.Vec3(0,i==2?850:64,0),
                            1234.5,Config.parse(settings),i>0);
                    frame.sceneUpload.mapped.putFloat(Frame.EFFECTS+24,i==1?-1:0).putFloat(Frame.EFFECTS+28,i==1?-1:0);
                    frame.sceneUpload.mapped.putInt(Frame.PATH_DEPTH_OFFSET,i==0?1:3);
                    frame.sceneUpload.mapped.putInt(Frame.FLAGS_OFFSET,2 | (i==2?Config.AutoExposure.HISTOGRAM.ordinal()<<Frame.EXPOSURE_SHIFT:0));
                    LightSet.writeCount(frame.sceneUpload.mapped,i==2?8:i==1?7:0);
                    if(i==2)frame.sceneUpload.mapped.putFloat(Frame.WEATHER_OFFSET+12,10);
                    frame.sceneUpload.mapped.position(Frame.HEADER);
                    var build=accel.new Build(stack,false,72,31,false);
                    var slice=arena.allocate(8192+build.bytes);
                    var stage=frame.staging(8192);
                    Gpu.copy(null,stage,0,slice.buffer(),slice.offset(),72*Geometry.QUAD);
                    Accel.uploadsReady(null);
                    try (var blas=accel.new Structure(slice.buffer(),slice.offset()+8192,build.bytes,false)) {
                        build.record(null,blas,slice.address());
                        if (i!=0) frame.add(blas,slice.address(),31,1,0,0,0);
                        if (i==2) {
                            var entity=accel.rebuild(null,frame.actors,false,2,frame.dynamic.address);
                            frame.add(entity,frame.dynamic.address,0,1,-12,23,56);
                            long selfAddress=frame.dynamic.address+2L*Geometry.QUAD;
                            var self=accel.rebuild(null,frame.self,false,1,selfAddress);
                            frame.add(self,selfAddress,0,16|WaterPass.ACTOR_MASK,0,0,0);
                        }
                        frame.uploadScene(null);
                        Accel.uploadsReady(null);
                        Accel.bottomReady(null);
                        var tlas=accel.rebuild(null,frame.tlas,true,frame.count(),frame.instances.address);
                        Accel.topReady(null);
                        frame.mark(null,FrameStats.Stage.SCENE);
                        kernels.record(null,frame,tlas,textures,images,images.input,odd,702,0,0,i==0,i*16_000_000L);
                        frame.end(null);
                    }
                    slice.release();
                    MockVk.retire();
                }
            }
        }
        MockVk.finish();
    }
}
