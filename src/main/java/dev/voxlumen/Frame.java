package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** A submission owns this slot until RenderPearl retires it. */
final class Frame implements AutoCloseable {
    static final int MAX_INSTANCES = 16384, SUN_OFFSET = 7*16, SKY_OFFSET = SUN_OFFSET+16, SHADOW_OFFSET=16*16;
    static final int DIMENSIONS=9*16, FLAGS_OFFSET=10*16+8, EXPOSURE_SHIFT=17;
    // Samples use bits 8..10. Zero flags retain the enhanced materials.
    static final int VANILLA_FIRE=1<<14, VANILLA_LAVA=1<<15;
    static final int WATER_OFFSET = SHADOW_OFFSET+16, WATER_BYTES=4*16;
    // Effect offsets are fixed for all world programs. Zero denotes the default gain.
    static final int EFFECTS=WATER_OFFSET+WATER_BYTES, LENS=EFFECTS+64, AO=LENS+16, EFFECT_BYTES=96;
    static final int SIMPLE_SKY=1, NO_ADAPTIVE=2, SPECTATOR=4, PROGRESSIVE=8, SELF_SHADOW=1<<13;
    // DistantTerrain reserves bits 15..18 for the active layer and mesh.
    static final int VANILLA_WATER=1<<14, RESTIR_GI=1<<19, DEBUG_RR_FALLBACK=1<<20, STAGE_DEBUG=1<<31;
    static final int FROZEN=1<<21, SAMPLE_INDEX=10*16, JITTER=11*16;
    static final int SCATTER_SHIFT=22; // Signed percentage offset, bits 22..29. Bit 31 is the debug view.
    static final int VOLUME_OFFSET=EFFECTS+EFFECT_BYTES, HIGH_CLOUD=VOLUME_OFFSET+3*16;
    static final int FOG=HIGH_CLOUD+2*16, FOG_GRID=FOG+2*16;
    static final int ORBIT=FOG_GRID+16, VIEW_BYTES=ORBIT+5*16;
    static final int LIGHTS = 64, WEATHER_OFFSET = VIEW_BYTES + LIGHTS*32;
    static final int SPLASHES=Weather.END+Lightning.LIMIT*Lightning.STRIDE;
    static final int MATERIALS=SPLASHES+444*4;
    static final int LIGHT_GRID=MATERIALS+Dynamic.TEXTURES*Long.BYTES, DISTANT=LIGHT_GRID+16, HEIGHTS=DISTANT+16;
    static final int CURVE=HEIGHTS+16, LOD_SHIFT=CURVE+16, SHADOWS=LOD_SHIFT+16, HEADER=SHADOWS+16;
    static final int SCENE_BYTES=HEADER+MAX_INSTANCES*16+Lightning.LIMIT*LightningPath.MAX_BYTES+
            PuddleMap.MAX_BYTES+SkyOcclusion.BYTES+LightGrid.MAX_BYTES+TorchCoverage.MAX_BYTES;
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
    private final Accel.Reusable casterTlas;
    private Gpu.Buffer casterInstances;
    private boolean collectCasters, reduced;
    private final java.util.BitSet waterInstances = new java.util.BitSet();
    final LightVisibility visibility;
    final DistantMesh distant;
    final long set, coverageSet, distantSet, pool, timestamps;
    int worldQuads, skyPeriod, sceneRevision;
    Object replaySource;
    boolean finishOffline;
    int torchOffset, torchCount;
    float exportFrameMillis;
    private int queryCount,generation;
    private Gpu.Buffer staging, heightStaging, actorIndices;

    float upscalerMillis(long lastTime, long now) {
        if (exportFrameMillis > 0) return exportFrameMillis;
        return lastTime == 0 ? 16.666f : Math.clamp((now - lastTime) * 1e-6f, 0.1f, 500f);
    }

    Frame(Gpu gpu, Accel accel, long layout,int dynamicQuads) {
        this.gpu=gpu;
        instances=gpu.upload(MAX_INSTANCES*64,Gpu.INPUT);
        sceneUpload=gpu.frameUpload(SCENE_BYTES);
        scene=gpu.buffer(sceneUpload.bytes,Gpu.COPY|Gpu.STORAGE);
        dynamicUpload=gpu.frameUpload(dynamicQuads*Geometry.QUAD);
        dynamic=gpu.buffer(dynamicUpload.bytes,Gpu.INPUT|Gpu.STORAGE|Gpu.COPY);
        actors=accel.new Reusable();
        self=accel.new Reusable();
        hands=accel.new Reusable();
        tlas=accel.new Reusable();
        casterTlas=accel.new Reusable();
        visibility=new LightVisibility(accel);
        distant=new DistantMesh(accel);
        try (var s=MemoryStack.stackPush()) {
            var sizes=RayLayout.pool(s);
            // Coverage and LOD reconstruction run before the TLAS exists. Never update a set
            // already referenced by a recorded dispatch in this command buffer.
            for (var size:sizes) size.descriptorCount(size.descriptorCount()*3);
            var ci=VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(3).pPoolSizes(sizes);
            var out=s.callocLong(1);
            Gpu.check(vkCreateDescriptorPool(gpu.d,ci,null,out),"descriptor pool");
            pool=out.get(0);
            var ai=VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(pool).pSetLayouts(s.longs(layout));
            Gpu.check(vkAllocateDescriptorSets(gpu.d,ai,out),"descriptor set");
            set=out.get(0);
            Gpu.check(vkAllocateDescriptorSets(gpu.d,ai,out),"actor coverage set");
            coverageSet=out.get(0);
            Gpu.check(vkAllocateDescriptorSets(gpu.d,ai,out),"distant mesh set");
            distantSet=out.get(0);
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
        sceneUpload.mapped.putLong(HEIGHTS,0).putLong(HEIGHTS+8,0);
        sceneUpload.mapped.putLong(CURVE,0).putLong(CURVE+8,0);
        sceneUpload.mapped.putLong(LOD_SHIFT,0).putLong(LOD_SHIFT+8,0);
        sceneUpload.mapped.putLong(SHADOWS,0).putLong(SHADOWS+8,0);
        collectCasters=reduced=false;
        torchCount=0;
        finishOffline=false;
        water=null;
        visibility.root=0;
        visibility.broad=false;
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
    Gpu.Buffer heightStaging(int bytes) {
        if (heightStaging==null || heightStaging.bytes<bytes) {
            if (heightStaging!=null) heightStaging.close();
            heightStaging=gpu.upload(FreeList.padded(Math.max(1<<19,bytes+bytes/4)),Gpu.UPLOAD);
        }
        heightStaging.mapped.clear();
        return heightStaging;
    }

    Gpu.Buffer staging(int bytes) {
        if (staging==null || staging.bytes<bytes) {
            if (staging!=null) staging.close();
            staging=gpu.frameUpload(Math.max(1<<20,FreeList.padded(bytes)));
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
        replaySource=null;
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
            // The LOD provider can fill an empty pixel while our camera is still.
            skyPeriod=(data.getInt(EFFECTS)&DistantTerrain.ENABLED)!=0 ? 1 : cache.skyPeriod();
        }
        sceneRevision=cache==null?0:cache.revision();
        if(skyOcclusion!=null)skyOcclusion.append(data,readySections);
        Gpu.copy(cmd,sceneUpload,0,scene,0,data.position());
    }
    void add(Accel.Structure blas, long vertices, int opaque, int mask, float x,float y,float z) {
        add(blas,vertices,opaque,mask,x,y,z,-1); // No terrain metadata. Keep the conservative path.
    }
    void add(Accel.Structure blas, long vertices, int opaque, int mask, float x,float y,float z,int opaqueOwners) {
        add(blas,vertices,opaque,mask,x,y,z,opaqueOwners,blas);
    }
    void beginCasters() {
        if (casterInstances==null) casterInstances=gpu.upload(MAX_INSTANCES*64,Gpu.INPUT);
        casterInstances.mapped.clear();
        waterInstances.clear();
        collectCasters=true;
    }
    void markWater(int instance) {
        if (collectCasters) waterInstances.set(instance);
    }
    void buildCasters(VkCommandBuffer cmd,Accel accel) {
        if (!reduced) return;
        int count=casterInstances.mapped.position()/64;
        var root=accel.rebuild(cmd,casterTlas,true,count,casterInstances.address);
        // Like the shadow cell address this is part of the pending scene upload.
        sceneUpload.mapped.putLong(SHADOWS,root.address);
        // Only modify the camera instances after the separate shadow
        // hierarchy succeeded. A hull must still be able to reject water.
        if ((sceneUpload.mapped.getInt(WATER_OFFSET) & WaterPass.BOATS) != 0) return;
        for (int id = waterInstances.nextSetBit(0); id >= 0; id = waterInstances.nextSetBit(id+1))
            Accel.forceOpaque(instances.mapped, id);
    }
    void add(Accel.Structure blas, long vertices, int opaque, int mask, float x,float y,float z,int opaqueOwners,
             Accel.Structure shadow) {
        int id=count();
        if (id>=MAX_INSTANCES || sceneUpload.mapped.position()!=HEADER+id*16)
            throw new IllegalStateException("Instance table overflow or misaligned header");
        if ((mask&16)!=0) {
            sceneUpload.mapped.putInt(EFFECTS,sceneUpload.mapped.getInt(EFFECTS)|SELF_SHADOW);
            // A hidden avatar has no static light owners. Distinguish its
            // body from ordinary actors (all bits set) during ray queries.
            opaqueOwners=0;
        }
        Accel.writeInstance(instances.mapped,id,mask,blas.address,x,y,z);
        if (collectCasters) {
            // Use the original custom index even after skipping an entire
            // instance. Include moving actors, hands and the hidden avatar.
            if (shadow!=blas) reduced=true;
            if (shadow!=null) Accel.writeInstance(casterInstances.mapped,id,mask,shadow.address,x,y,z);
        }
        sceneUpload.mapped.putLong(vertices).putInt(opaque).putInt(opaqueOwners);
    }
    public void close() {
        if (timestamps!=0) vkDestroyQueryPool(gpu.d,timestamps,null);
        vkDestroyDescriptorPool(gpu.d,pool,null);
        tlas.close(); actors.close(); self.close(); hands.close(); distant.close();
        visibility.close();
        casterTlas.close();
        if (casterInstances!=null) casterInstances.close();
        if (heightStaging!=null) heightStaging.close();
        if (staging!=null) staging.close();
        if (actorIndices!=null) actorIndices.close();
        instances.close(); scene.close(); sceneUpload.close(); dynamicUpload.close(); dynamic.close();
    }
}
