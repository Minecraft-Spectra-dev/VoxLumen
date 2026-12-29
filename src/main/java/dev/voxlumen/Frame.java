package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** A submission owns this slot until RenderPearl retires it. */
final class Frame implements AutoCloseable {
    static final int MAX_INSTANCES = 16384, SUN_OFFSET = 7*16, SKY_OFFSET = SUN_OFFSET+16, SHADOW_OFFSET=16*16;
    static final int FLAGS_OFFSET=10*16+8, EXPOSURE_SHIFT=17;
    // Samples use bits 8..10. Zero flags retain the enhanced materials.
    static final int VANILLA_FIRE=1<<14, VANILLA_LAVA=1<<15;
    static final int WATER_OFFSET = SHADOW_OFFSET+16, WATER_BYTES=4*16;
    // Effect offsets are fixed for all world programs. Zero denotes the default gain.
    static final int EFFECTS=WATER_OFFSET+WATER_BYTES, LENS=EFFECTS+64, EFFECT_BYTES=80;
    static final int SIMPLE_SKY=1, NO_ADAPTIVE=2, SPECTATOR=4, PROGRESSIVE=8, SELF_SHADOW=1<<13;
    static final int VANILLA_WATER=1<<14, RESTIR_GI=1<<15;
    static final int AO_STRENGTH_SHIFT=16, AO_RADIUS_SHIFT=23;
    static final int STAGE_DEBUG=1<<31;
    static final int VOLUME_OFFSET=EFFECTS+EFFECT_BYTES, HIGH_CLOUD=VOLUME_OFFSET+3*16;
    static final int ORBIT=HIGH_CLOUD+2*16, VIEW_BYTES=ORBIT+5*16;
    static final int LIGHTS = 64, WEATHER_OFFSET = VIEW_BYTES + LIGHTS*32;
    static final int SPLASHES=Weather.END+Lightning.LIMIT*Lightning.STRIDE;
    static final int MATERIALS=SPLASHES+444*4;
    static final int LIGHT_GRID=MATERIALS+Dynamic.TEXTURES*Long.BYTES, HEADER=LIGHT_GRID+16;
    static final int SCENE_BYTES=HEADER+MAX_INSTANCES*16+Lightning.LIMIT*LightningPath.MAX_BYTES+
            PuddleMap.MAX_BYTES+SkyOcclusion.BYTES+LightGrid.MAX_BYTES;
    SkyOcclusion skyOcclusion;
    final int[] readySections=new int[SkyOcclusion.AREA];
    static final int PATH_DEPTH_OFFSET = 10*16+4; // scene.mode.y
    static final int MEDIUM_OFFSET = 10*16+12; // scene.mode.w
    WaterPass water; // Borrowed from the current scene for command recording.
    Lightning lightning;
    PuddleMap.Snapshot puddles;
    final Gpu gpu;
    final Gpu.Buffer instances, sceneUpload, scene, dynamicUpload, dynamic;
    final Accel.Reusable actors, self, hands, tlas;
    final long set, coverageSet, pool, timestamps;
    int worldQuads, skyPeriod, sceneRevision;
    float exportFrameMillis;
    private int queryCount,generation;
    private Gpu.Buffer staging, actorIndices;

    float upscalerMillis(long lastTime, long now) {
        if (exportFrameMillis > 0) return exportFrameMillis;
        return lastTime == 0 ? 16.666f : Math.clamp((now - lastTime) * 1e-6f, 0.1f, 500f);
    }

    Frame(Gpu gpu, Accel accel, long layout,int dynamicQuads) {
        this.gpu=gpu;
        instances=gpu.upload(MAX_INSTANCES*64,Gpu.INPUT);
        sceneUpload=gpu.upload(SCENE_BYTES,Gpu.UPLOAD);
        scene=gpu.buffer(sceneUpload.bytes,Gpu.COPY|Gpu.STORAGE);
        dynamicUpload=gpu.upload(dynamicQuads*Geometry.QUAD,Gpu.UPLOAD);
        dynamic=gpu.buffer(dynamicUpload.bytes,Gpu.INPUT|Gpu.STORAGE|Gpu.COPY);
        actors=accel.new Reusable();
        self=accel.new Reusable();
        hands=accel.new Reusable();
        tlas=accel.new Reusable();
        try (var s=MemoryStack.stackPush()) {
            var sizes=RayLayout.pool(s);
            // Coverage runs before the TLAS exists. Never update a descriptor set
            // already referenced by a recorded dispatch in this command buffer.
            for (var size:sizes) size.descriptorCount(size.descriptorCount()*2);
            var ci=VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(2).pPoolSizes(sizes);
            var out=s.callocLong(1);
            Gpu.check(vkCreateDescriptorPool(gpu.d,ci,null,out),"descriptor pool");
            pool=out.get(0);
            var ai=VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(pool).pSetLayouts(s.longs(layout));
            Gpu.check(vkAllocateDescriptorSets(gpu.d,ai,out),"descriptor set");
            set=out.get(0);
            Gpu.check(vkAllocateDescriptorSets(gpu.d,ai,out),"actor coverage set");
            coverageSet=out.get(0);
            if (gpu.timeBits>0) {
                var qi=VkQueryPoolCreateInfo.calloc(s).sType$Default().queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(FrameStats.QUERIES);
                Gpu.check(vkCreateQueryPool(gpu.d,qi,null,out),"timestamp pool");
                timestamps=out.get(0);
            } else timestamps=0;
        }
    }
    void start(VkCommandBuffer cmd,FrameStats stats) { start(cmd,stats,false); }
    void start(VkCommandBuffer cmd,FrameStats stats,boolean detailed) {
        instances.mapped.clear();
        sceneUpload.mapped.clear();
        water=null;
        skyOcclusion=null;
        lightning=null;
        puddles=null;
        if (timestamps==0) return;
        if (queryCount>0) try (var s=MemoryStack.stackPush()) {
            var result=s.callocLong(queryCount);
            int status=vkGetQueryPoolResults(gpu.d,timestamps,0,queryCount,result,8,VK_QUERY_RESULT_64_BIT);
            if (status==VK_SUCCESS) {
                long mask=-1L >>> (64-gpu.timeBits);
                long total=(result.get(queryCount-1)-result.get(0)) & mask;
                stats.observeGpu(total*(double)gpu.nsPerTick/1_000_000.0);
                if (queryCount>2 && generation==stats.generation())
                    stats.observeStages(result,gpu.timeBits,gpu.nsPerTick);
            }
        }
        generation=stats.generation();
        queryCount=detailed ? FrameStats.QUERIES : 2;
        vkCmdResetQueryPool(cmd,timestamps,0,queryCount);
        vkCmdWriteTimestamp(cmd,VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,timestamps,0);
    }
    void mark(VkCommandBuffer cmd,FrameStats.Stage stage) {
        if (queryCount>2) vkCmdWriteTimestamp(cmd,VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,timestamps,stage.ordinal()+1);
    }
    void end(VkCommandBuffer cmd) {
        if (timestamps!=0) vkCmdWriteTimestamp(cmd,VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,timestamps,queryCount-1);
    }
    Gpu.Buffer staging(int bytes) {
        if (staging==null || staging.bytes<bytes) {
            if (staging!=null) staging.close();
            staging=gpu.upload(Math.max(1<<20,FreeList.padded(bytes)),Gpu.UPLOAD);
        }
        staging.mapped.clear();
        return staging;
    }
    Gpu.Buffer actorIndices(int quads) {
        int bytes=quads*2*6*Integer.BYTES;
        if (actorIndices==null || actorIndices.bytes<bytes) {
            if (actorIndices!=null) actorIndices.close();
            actorIndices=gpu.buffer(FreeList.padded(bytes+bytes/4L),Gpu.INPUT|Gpu.STORAGE);
        }
        return actorIndices;
    }
    int count() { return instances.mapped.position()/64; }
    void uploadScene(VkCommandBuffer cmd) { uploadScene(cmd,null); }
    void uploadScene(VkCommandBuffer cmd, NativeTiles cache) {
        var data=sceneUpload.mapped;
        // Keep the ordinary path flags identical when the camera or filter bypasses GI.
        if((data.getInt(EFFECTS)&RESTIR_GI)!=0 && !IndirectReservoirs.requested(data))
            data.putInt(EFFECTS,data.getInt(EFFECTS)&~RESTIR_GI);
        if(lightning==null)data.putLong(Lightning.COUNT,0);
        else lightning.write(data);
        Volumetrics.plan(data,gpu.maxStorage);
        if(puddles!=null && puddles.radius>0 && data.getFloat(WEATHER_OFFSET)>0)puddles.append(data);
        else data.putLong(PuddleMap.META,0);
        if(skyOcclusion!=null) {
            data.putFloat(SkyOcclusion.INDEX,1);
            // Bits 4..5 carry the low skylight level for the air pass.
            data.putInt(EFFECTS,data.getInt(EFFECTS)|(skyOcclusion.eyeSky<<4));
        }
        if(cache!=null) {
            cache.plan(data,gpu.maxStorage);
            skyPeriod=cache.skyPeriod();
        }
        sceneRevision=cache==null?0:cache.revision();
        if(skyOcclusion!=null)skyOcclusion.append(data,readySections);
        Gpu.copy(cmd,sceneUpload,0,scene,0,data.position());
    }
    void add(Accel.Structure blas, long vertices, int opaque, int mask, float x,float y,float z) {
        add(blas,vertices,opaque,mask,x,y,z,-1); // No terrain metadata. Keep the conservative path.
    }
    void add(Accel.Structure blas, long vertices, int opaque, int mask, float x,float y,float z,int opaqueOwners) {
        int id=count();
        if (id>=MAX_INSTANCES || sceneUpload.mapped.position()!=HEADER+id*16)
            throw new IllegalStateException("Instance table overflow or misaligned header");
        if ((mask&16)!=0) sceneUpload.mapped.putInt(EFFECTS,sceneUpload.mapped.getInt(EFFECTS)|SELF_SHADOW);
        Accel.writeInstance(instances.mapped,id,mask,blas.address,x,y,z);
        sceneUpload.mapped.putLong(vertices).putInt(opaque).putInt(opaqueOwners);
    }
    public void close() {
        if (timestamps!=0) vkDestroyQueryPool(gpu.d,timestamps,null);
        vkDestroyDescriptorPool(gpu.d,pool,null);
        tlas.close(); actors.close(); self.close(); hands.close();
        if (staging!=null) staging.close();
        if (actorIndices!=null) actorIndices.close();
        instances.close(); scene.close(); sceneUpload.close(); dynamicUpload.close(); dynamic.close();
    }
}
