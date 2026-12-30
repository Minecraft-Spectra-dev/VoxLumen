package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import static dev.voxlumen.WaterMap.*;
import static org.lwjgl.vulkan.VK12.*;

/** One persistent simulation per scene. Only the four view vectors travel with every frame. */
final class WaterPass implements AutoCloseable {
    static final int GRID=320, LIGHT=192, SCALE=4;
    static final int WIND=1, RIPPLES=2, SUN=4, LOCAL=8, BOATS=16, SCATTER=32, NO_WORLD_ACTORS=64, WAKES=128;
    // Bits 8..15 and 16..23 of scene.water.x carry percentages above the simulation flags.
    private static final int CAUSTIC_SHIFT=8, DISPERSION_SHIFT=16;
    static final int COLUMNS=WindSpectrum.BYTES, MASKS=COLUMNS+AREA*16, IMPULSES=MASKS+AREA*8;
    static final int ACTOR_MASK=4, STATIC_MASK=8, KICK_BYTES=64;
    static final int HULLS=IMPULSES+WaterContacts.LIMIT*KICK_BYTES;
    static final int INPUT_BYTES=HULLS+BoatMasks.BYTES;
    // Full and long-wave components share a single dispatch. Both use four FP16 channels.
    static final int STATE_OFFSET=INPUT_BYTES+WindSpectrum.BANDS*WindSpectrum.RES*WindSpectrum.RES*16;
    static final int STATE_BYTES=8, LEVEL_BYTES=LAYERS*GRID*GRID*STATE_BYTES;
    static final int SURFACE_OFFSET=STATE_OFFSET+2*LEVEL_BYTES;
    static final int BEAM_OFFSET=SURFACE_OFFSET+LAYERS*GRID*GRID*8;
    // Two receiver depths in the fine wind domain. Each stores three counters and one filtered RGB word.
    static final int FOCUS=WindSpectrum.RES*3/2;
    static final int PHOTON_OFFSET=BEAM_OFFSET+LAYERS*(LIGHT*LIGHT*8+AREA*8);
    static final int FOCUS_OFFSET=PHOTON_OFFSET+2*FOCUS*FOCUS*12;
    static final int WAKE_OFFSET=FOCUS_OFFSET+2*FOCUS*FOCUS*4;
    static final int PATH_OFFSET=WAKE_OFFSET+WakeAtlas.BYTES;
    private final WakeAtlas wakes=new WakeAtlas();
    final WaterMap map=new WaterMap();
    private final Gpu gpu;
    private final ByteBuffer input=ByteBuffer.allocateDirect(INPUT_BYTES).order(ByteOrder.nativeOrder());
    private final long[] masks=new long[AREA];
    private Gpu.Buffer field,prior;
    private Config.Water previous;
    private long consumed,clock,quietAt,lastBodyTick;
    private double lastTime=Double.NaN,simTime,waveTime,lastLightTime;
    private int count,read,steps,passes,flags,hullBytes;
    private double lastX,lastZ;
    private float lightX,lightY,lightZ,lastRain,lastWidth,lastGlassTint;
    private boolean rebuild,remap,reset,cache,wind,surface,originChanged,bodies,discardDraft;

    WaterPass(Gpu gpu){this.gpu=gpu;}
    void resetTimeline(WaterContacts.Snapshot contacts) {
        lastTime=Double.NaN;
        quietAt=0;
        wakes.clear();
        collect(contacts,false);
    }
    Gpu.Buffer field(){return field;}
    boolean sun(){return (flags&SUN)!=0;}
    boolean scatter(){return (flags&SCATTER)!=0;}
    // Match lodMaterials(): only these providers expose traceable water interfaces.
    static boolean hasWaterPaths(ByteBuffer scene,boolean hasWater,boolean submerged) {
        if(hasWater || submerged)return true;
        if((scene.getInt(Frame.EFFECTS)&DistantTerrain.ENABLED)==0)return false;
        int mode=scene.getInt(Frame.DISTANT+12);
        return mode==DistantTerrain.DH_MATERIALS || mode==DistantTerrain.SG_MATERIALS;
    }

    static int pathBytes(RenderSize size) {
        return 16*((size.width()+SCALE-1)/SCALE)*((size.height()+SCALE-1)/SCALE);
    }

    // Each cell visits only the impulses whose pressure kernels overlap it.
    private void collect(WaterContacts.Snapshot snapshot,boolean moving) {
        count=0;bodies=false;
        if(snapshot==null || snapshot.tick()<=consumed)return;
        if(moving) {
            var batches=snapshot.recent();
            input.position(IMPULSES);
            for(int j=batches.size()-1;j>=0 && count<WaterContacts.LIMIT;j--){
                var batch=batches.get(j);
                if(batch.tick()<=consumed)break;
                for(var k:batch.kicks()) {
                    int x=(int)Math.floor(k.x())-map.x,z=(int)Math.floor(k.z())-map.z;
                    if(x<0||x>=SIDE||z<0||z>=SIDE || map.slot(z*SIDE+x,k.y())<0)continue;
                    if(count==0)Arrays.fill(masks,0);
                    var body=k.body();
                    int radius=(int)Math.ceil(body==null?k.radius()*2.8:k.radius());
                    for(int v=Math.max(0,z-radius);v<=Math.min(SIDE-1,z+radius);v++)
                        for(int u=Math.max(0,x-radius);u<=Math.min(SIDE-1,x+radius);u++)
                            masks[v*SIDE+u]|=1L<<count;
                    WakeAtlas.writeContact(input,k,map);
                    bodies|=body!=null;
                    if(++count==WaterContacts.LIMIT)break;
                }
            }
            if(count>0) {
                input.position(MASKS);
                for(long mask:masks)input.putLong(mask);
            }
        }
        if(bodies){
            discardDraft=snapshot.tick()-lastBodyTick>2;
            lastBodyTick=snapshot.tick();
        }
        consumed=snapshot.tick();
    }

    private boolean reserve(int bytes){
        if(field!=null && field.bytes>=bytes)return false;
        if(bytes>gpu.maxStorage)throw new IllegalArgumentException("Water cache exceeds maxStorageBufferRange");
        var replacement=gpu.buffer(bytes,Gpu.STORAGE|Gpu.COPY|Gpu.UPLOAD);
        prior=field;
        field=replacement;
        return true;
    }

    void prepare(Frame frame,Vec3 eye,RenderSize size,double seconds,Config.Water cfg,boolean changed,
                 boolean hasWater,boolean submerged,WaterContacts.Snapshot contacts) {
        var scene=frame.sceneUpload.mapped;
        hullBytes=0;
        var meta=scene.duplicate().order(ByteOrder.nativeOrder()).position(Frame.WATER_OFFSET);
        // LOD water has no local sheet. Keep the world-anchored spectrum up to
        // the same five-block pixel footprint used by the far reflection shader.
        boolean distant=(scene.getInt(Frame.EFFECTS)&DistantTerrain.ENABLED)!=0 &&
                scene.getInt(Frame.DISTANT+12)!=0 && scene.getFloat(Frame.SKY_OFFSET+12)>.5f &&
                Math.abs(eye.y-scene.getFloat(Frame.DISTANT+8))*scene.getFloat(28)<2.5*size.height();
        boolean waves=(hasWater || distant) && cfg.enabled() && cfg.strength()>0;
        boolean interactions=cfg.enabled() && cfg.interactionStrength()>0;
        boolean local=map.layers>0;
        float sx=scene.getFloat(Frame.SUN_OFFSET),sy=scene.getFloat(Frame.SUN_OFFSET+4),sz=scene.getFloat(Frame.SUN_OFFSET+8);
        float sky=scene.getFloat(Frame.SUN_OFFSET+12);
        float width=scene.getFloat(Frame.SHADOW_OFFSET);
        float glassTint=scene.getFloat(Frame.EFFECTS+44);
        boolean hasSky=scene.getFloat(Frame.SKY_OFFSET+12)>.5f;
        boolean day=local && hasSky && sy>.012f && sky>.015f;
        // The local sunlight cache accelerates shafts but does not bound them.
        boolean skyBeam=hasSky && Math.abs(sy)>.012f && sky>.015f && scene.getFloat(Volumetrics.LIGHT)>0;
        boolean lamps=scene.getFloat(Frame.VIEW_BYTES-4)>0 && scene.getFloat(Volumetrics.LIGHT+4)>0;
        boolean scatter=scene.getFloat(Volumetrics.LIGHT+12)>0 && (skyBeam || lamps)
                && hasWaterPaths(scene,hasWater,submerged);
        int before=flags;
        flags=(waves?WIND:0)|(local?LOCAL:0)|(day?SUN:0)|(scatter?SCATTER:0);
        // Server time sync packets can step ClientLevel.gameTime back by a few ticks.
        // Hold phase monotonic across small backward corrections instead of wiping wakes.
        double step=Double.isFinite(lastTime)?seconds-lastTime:Double.NaN;
        boolean restart=!Double.isFinite(step) || step<-.75 || step>.75;
        double dt=restart || step<0?0:step;
        lastTime=seconds;
        if(restart)simTime=seconds;
        else simTime+=dt;
        // A time jump discards short-lived wakes, but must not stall the ocean.
        // Preserve the current phase when the user explicitly freezes the water.
        if(previous==null || restart && cfg.speed()>0)waveTime=seconds*cfg.speed()*.01;
        else if(cfg.speed()>0)waveTime+=dt*cfg.speed()*.01;
        scene.putFloat(Weather.WATER_CLOCK,(float)(waveTime-256*Math.floor(waveTime/256)));
        long now=(long)Math.floor(waveTime*60+.00001);
        boolean moving=cfg.speed()>0;
        int ticks=moving && !restart ? (int)Math.clamp(now-clock,0L,8L):0;
        boolean remote=wakes.prepare(map,contacts,consumed,now,ticks,interactions,moving,restart);
        if(remote)flags|=WAKES;
        collect(contacts,hasWater && interactions && moving && local);
        if(flags==0) {
            meta.putLong(0).putLong(0).putFloat(Frame.WATER_OFFSET+28,WaterContacts.DRY);
            previous=cfg;
            clock=now;
            return;
        }
        frame.water=this;
        boolean fresh=reserve(PATH_OFFSET+(scatter?pathBytes(size):0));
        rebuild=changed || fresh || (before&LOCAL)==0 && local;
        reset=restart || (before&RIPPLES)==0;
        if(count>0)quietAt=now+360;
        boolean active=interactions && local && (count>0 || !reset && now<quietAt);
        if(active)flags|=RIPPLES;
        if(day && (waves || active) && cfg.causticStrength()>0)
            flags|=(cfg.causticStrength()<<CAUSTIC_SHIFT)|(cfg.causticDispersion()<<DISPERSION_SHIFT);
        // Bound catch-up on a hitch. Zero speed freezes both the spectrum and the solver.
        steps=active?ticks:0;
        clock=now;
        // A larger scattering target requires fresh cache data, but does not by
        // itself move the simulation grid or change the sheet labels.
        passes=active?Math.max(steps,count>0||changed?1:0):0;
        remap=changed;

        cache=local && (rebuild || restart || ((flags^before)&SUN)!=0 || lastGlassTint!=glassTint ||
              day && (simTime-lastLightTime>=.2 || lastWidth!=width ||
                     Math.abs(sx-lightX)+Math.abs(sy-lightY)+Math.abs(sz-lightZ)>.004f));
        if(cache){lastLightTime=simTime;lastWidth=width;lastGlassTint=glassTint;lightX=sx;lightY=sy;lightZ=sz;}
        float rain=hasSky?1-sky:0;
        wind=waves && (fresh || restart || (before&WIND)==0 || !cfg.equals(previous) || rain!=lastRain || moving && dt>0);
        surface=local && (wind || cache || passes>0 || ((flags^before)&(WIND|RIPPLES))!=0 || !cfg.equals(previous));
        previous=cfg;lastRain=rain;

        originChanged=waves && (wind || eye.x!=lastX || eye.z!=lastZ);
        if(originChanged)WindSpectrum.write(input.clear(),eye.x,eye.z,waveTime,rain,cfg,wind);
        lastX=eye.x;lastZ=eye.z;
        if(rebuild && local)map.write(input.position(COLUMNS));
        meta.putInt(flags).putInt(map.layers).putInt((read+passes)&1).putInt(WindSpectrum.count(cfg.detail()));
        meta.putFloat((float)(eye.x-map.x)).putFloat((float)(eye.z-map.z)).putFloat((float)eye.y)
            .putFloat(submerged?map.surfaceAbove(eye.x,eye.y,eye.z):WaterContacts.DRY);
        meta.putFloat(lightX).putFloat(lightY).putFloat(lightZ).putFloat(active || remote?cfg.interactionStrength()*.01f:0);
        meta.putInt(map.moveX).putInt(map.moveZ).putFloat((float)Math.min(.1,dt*cfg.speed()*.01))
            .putFloat(waves?cfg.strength()*.01f:0);
    }

    void clipBoats(Frame frame,BoatMasks boats){
        if((flags&LOCAL)==0)return;
        var header=frame.sceneUpload.mapped;
        hullBytes=boats.write(input.position(HULLS),header.getFloat(Frame.WATER_OFFSET+16),header.getFloat(Frame.WATER_OFFSET+20));
        if(hullBytes>0)header.putInt(Frame.WATER_OFFSET,flags|BOATS);
    }

    private void upload(VkCommandBuffer cmd,int offset,int bytes){
        vkCmdUpdateBuffer(cmd,field.handle,offset,input.slice(offset,bytes));
    }
    void record(VkCommandBuffer cmd,Programs programs,long layout) {
        boolean remote=(flags&WAKES)!=0;
        if(remote)wakes.transfer(cmd,field,prior);
        if(prior!=null) {
            // Keep the live half of the simulation on the GPU across sunrise and
            // changes in DLSS input size. Rebuild derivatives and light maps below.
            if(!reset && (flags&RIPPLES)!=0) {
                int start=STATE_OFFSET+read*LEVEL_BYTES;
                Gpu.copy(cmd,prior,start,field,start,LEVEL_BYTES);
            }
            gpu.later(prior::close);
            prior=null;
        }
        if(originChanged)upload(cmd,0,wind?WindSpectrum.BYTES:WindSpectrum.ORIGIN_BYTES);
        if(rebuild && map.layers>0)upload(cmd,COLUMNS,MASKS-COLUMNS);
        if(count>0)upload(cmd,MASKS,IMPULSES-MASKS+count*KICK_BYTES);
        if(hullBytes>0)upload(cmd,HULLS,hullBytes);
        if(originChanged || rebuild || count>0 || hullBytes>0 || remote)
            Gpu.barrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT);
        if(wind)programs.run(cmd,programs.wind,WindSpectrum.RES,WindSpectrum.BANDS);
        if(remote)wakes.record(cmd,programs,layout);
        if(map.layers==0)return;
        if(cache)programs.run(cmd,programs.light,LIGHT,map.layers);
        if(bodies)programs.run(cmd,programs.contact,GRID,map.layers);
        if(passes>0)try(var stack=MemoryStack.stackPush()){
            var push=stack.callocInt(4);
            for(int i=0;i<passes;i++){
                int mode=i<steps?8:0;
                if(i==0){
                    if(reset)mode|=1;
                    if(remap)mode|=2;
                    if(count>0)mode|=4;
                    if(bodies)mode|=discardDraft?48:16;
                }
                push.put(0,read).put(1,mode);
                vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
                programs.run(cmd,programs.step,GRID,map.layers);
                read^=1;
            }
        }
        if(surface && (flags&(WIND|RIPPLES))!=0) {
            programs.run(cmd,programs.normals,GRID,map.layers);
            if((flags&(255<<CAUSTIC_SHIFT))!=0) {
                programs.run(cmd,programs.focus,LIGHT,map.layers);
                if((flags&WIND)!=0)programs.run(cmd,programs.filter,FOCUS,2);
            }
        }
    }
    @Override public void close(){
        if(prior!=null)prior.close();
        if(field!=null)field.close();
    }

    // This preset fits one batch of 16 samples per path, with interleaved indexed lights.
    static boolean gridVolume(ByteBuffer view) {
        return view.getInt(Volumetrics.GRID+8)==12 && view.getInt(Frame.LIGHT_GRID)!=0
                && view.getFloat(Volumetrics.LIGHT+4)>0;
    }

    /** The device owns the programs, the world owns its data. */
    static final class Programs implements AutoCloseable {
        private final Gpu gpu;
        final long wind,light,contact,step,wake,normals,focus,filter,volume,volumeGrid;
        Programs(Gpu gpu,long layout) {
            this.gpu=gpu;
            wind=gpu.pipeline(layout,"wind");
            light=gpu.pipeline(layout,"water_light");
            contact=gpu.pipeline(layout,"water_contact");
            step=gpu.pipeline(layout,"water_step");
            wake=gpu.pipeline(layout,"water_wake");
            normals=gpu.pipeline(layout,"water_normals");
            focus=gpu.pipeline(layout,"water_focus");
            filter=gpu.pipeline(layout,"water_filter");
            volume=gpu.pipeline(layout,"water_volume");
            volumeGrid=gpu.pipeline(layout,"water_volume_grid");
        }
        void run(VkCommandBuffer cmd,long pipeline,int extent,int layers) {
            vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline);
            vkCmdDispatch(cmd,(extent+7)/8,(extent+7)/8,layers);
            Kernels.next(cmd);
        }
        @Override public void close(){
            for(long shader:new long[]{wind,light,contact,step,wake,normals,focus,filter,volume,volumeGrid})vkDestroyPipeline(gpu.d,shader,null);
        }
    }
}
