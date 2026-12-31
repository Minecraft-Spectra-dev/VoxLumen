package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.util.*;

/** Swap rebuilt meshes only after their replacement is resident. Never reuse a relocated section. */
final class Scene implements AutoCloseable {
    private Config config;
    private final Gpu gpu;
    private final Arena arena;
    private final ShadowCasters casters;
    private final Accel accel;
    private final IdentityHashMap<TerrainSection,Entry> resident = new IdentityHashMap<>();
    private final PriorityQueue<Candidate> pending = new PriorityQueue<>(Comparator.comparingDouble(Candidate::score).reversed());
    private final ArrayList<Candidate> buildList = new ArrayList<>();
    private final ArrayList<Upload> uploads = new ArrayList<>();
    private boolean warned;
    private final NativeTiles tiles=new NativeTiles();
    private final LightSet lights = new LightSet();
    private final TorchCoverage torches = new TorchCoverage();
    private final WaterPass water;
    private static final int UPLOAD_BUDGET = 6<<20;
    private record Candidate(TerrainSection section, Geometry.SectionLink mesh, Geometry.Terrain terrain, double score) {}
    private record Upload(Entry entry, Accel.Build build, Accel.Build shadow) {}
    private record Entry(long node, Geometry.SectionLink source, Arena.Slice slice, Accel.Structure blas,
                         Geometry.Terrain terrain,WaterMap.Tile water,int opaqueOwners,float radius,ShadowCasters.Mesh shadow) {
        void free() {
            if(shadow!=null)shadow.free();
            blas.close();
            slice.release();
        }
    }
    Scene(Gpu gpu, Accel accel, Config config) {
        this.gpu=gpu;
        this.accel=accel;
        this.config=config;
        water=new WaterPass(gpu);
        arena=new Arena(gpu,config.memoryMiB());
        casters=new ShadowCasters(gpu,accel);
    }
    private static double distance(TerrainSection section,Vec3 eye) {
        long node=section.vl$node();
        double x=(SectionPos.x(node)<<4)+8-eye.x;
        double y=(SectionPos.y(node)<<4)+8-eye.y;
        double z=(SectionPos.z(node)<<4)+8-eye.z;
        return x*x+y*y+z*z;
    }

    private void queue(TerrainSection section,Geometry.SectionLink mesh,Geometry.Terrain terrain,double score) {
        if(pending.size()>=config.sectionsPerFrame() && score>=pending.peek().score)return;
        pending.add(new Candidate(section,mesh,terrain,score));
        if(pending.size()>config.sectionsPerFrame()) pending.poll();
    }
    // Empty and unloaded meshes are authoritative removals. A different, nonempty
    // mesh at the same node is a replacement, even if its upload has to wait.
    static Geometry.Terrain replacement(Geometry.SectionLink mesh,long oldNode,long node,Config config) {
        if(oldNode!=node || mesh==null)return null;
        var terrain=mesh.vl$terrain(config.leafCulling());
        if(terrain==null)return null;
        var desired=terrain.forFire(config.volumetricFire());
        return desired.quads()==0 ? null : desired;
    }
    static float traceDistance(LevelRenderer renderer) {
        if(RendererPlugin.SODIUM_ACTIVE)return Minecraft.getInstance().options.getEffectiveRenderDistance()*16f;
        var area=renderer.viewArea();
        return area==null ? 32f : area.getViewDistance()*16f;
    }
    private int select(LevelRenderer renderer,Vec3 eye,int dynamicCount,float limit) {
        pending.clear(); buildList.clear();
        // Include sections whose center is outside the far plane but a corner is inside.
        double radius=limit+14;
        // Apply accepted Sodium builds and removals together, before validating the resident set.
        Iterable<?> visible=RendererPlugin.SODIUM_ACTIVE ? SodiumTerrain.sections() : renderer.visibleSections();
        var it=resident.keySet().iterator();
        while (it.hasNext()) {
            var section=it.next();
            Entry entry=resident.get(section);
            double d=distance(section,eye);
            var mesh=section.vl$mesh();
            var desired=d>radius*radius ? null : replacement(mesh,entry.node,section.vl$node(),config);
            if (desired==null) {
                it.remove();
                retire(entry);
            } else if (mesh!=entry.source || desired!=entry.terrain) {
                // replacement already checked the section node. Keep the BLAS,
                // water map and accumulated light when only the snapshot changed.
                if(entry.terrain.sameRendering(desired))
                    resident.put(section,new Entry(entry.node,mesh,entry.slice,entry.blas,desired,entry.water,entry.opaqueOwners,
                            entry.radius,entry.shadow));
                else queue(section,mesh,desired,d);
            }
        }
        for (var handle:visible) {
            var section=(TerrainSection)handle;
            if (resident.containsKey(section)) continue;
            double d=distance(section,eye);
            if(d>radius*radius)continue;
            var mesh=section.vl$mesh();
            if (mesh==null) continue;
            Geometry.Terrain terrain=mesh.vl$terrain(config.leafCulling());
            if (terrain==null) continue;
            if (terrain.quads()==0) {
                long node=section.vl$node();
                lights.section(terrain.lights(),(float)((SectionPos.x(node)<<4)-eye.x),
                        (float)((SectionPos.y(node)<<4)-eye.y),(float)((SectionPos.z(node)<<4)-eye.z),-1);
                continue;
            }
            queue(section,mesh,terrain.forFire(config.volumetricFire()),d);
        }
        while (!pending.isEmpty()) buildList.add(pending.poll());
        Collections.reverse(buildList);
        int max=dynamicCount, bytes=0, keep=0;
        for (var c:buildList) {
            int quads=c.terrain.quads(), size=c.terrain.storageBytes();
            if (bytes>0 && size>UPLOAD_BUDGET-bytes) break;
            bytes=Math.addExact(bytes,size);
            max=Math.max(max,quads);
            keep++;
        }
        buildList.subList(keep,buildList.size()).clear();
        return max;
    }
    private void makeSpace(Vec3 eye,double priority,TerrainSection replacement) {
        if (!warned) {
            Config.LOG.warn("VoxLumen terrain cache is full. Prioritizing nearby geometry.");
            warned=true;
        }
        TerrainSection victim=null;
        double far=priority+256;
        for (var section:resident.keySet()) {
            double d=distance(section,eye);
            if (d>far) { victim=section; far=d; }
        }
        // Under hard memory pressure a replacement might never fit alongside
        // its predecessor. Prefer a farther victim, then release the stale copy.
        if (victim==null) victim=replacement;
        if (victim!=null) retire(resident.remove(victim));
    }
    private void retire(Entry entry) {
        tiles.reset();
        if(entry.water!=null)water.map.remove(entry.node);
        gpu.later(entry::free);
    }
    private void stageTerrain(VkCommandBuffer cmd,Frame frame,Vec3 eye,MemoryStack s,boolean shadowIndex) {
        uploads.clear();
        if (buildList.isEmpty()) return;
        int size=0;
        for (var c:buildList) size+=c.terrain.storageBytes();
        var staging=frame.staging(size);
        for (var c:buildList) {
            if (c.mesh!=c.section.vl$mesh()) continue;
            var old=resident.get(c.section);
            if(old!=null && old.source==c.mesh && old.terrain==c.terrain)continue;
            var t=c.terrain;
            int dataBytes=t.storageBytes();
            int asOffset=FreeList.padded(dataBytes);
            var build=accel.new Build(s,false,t.quads(),t.opaque(),false);
            var slice=arena.allocate((long)asOffset+build.bytes);
            // Reserve actor, self, hand and distant-terrain instances.
            if (slice==null || old==null && resident.size()>=Frame.MAX_INSTANCES-4) {
                if (slice!=null) slice.release();
                makeSpace(eye,c.score,old==null?null:c.section);
                break;
            }
            int offset=staging.mapped.position();
            t.write(staging.mapped);
            if (staging.mapped.position()-offset!=dataBytes) throw new IllegalStateException("Terrain byte count");
            Gpu.copy(cmd,staging,offset,slice.buffer(),slice.offset(),dataBytes);
            var blas=accel.new Structure(slice.buffer(),slice.offset()+asOffset,build.bytes,false);
            long node=c.section.vl$node();
            // Only a material/layout switch can carry over the old water map.
            boolean reuseWater=old!=null && old.source==c.mesh;
            if(!reuseWater && old!=null && old.water!=null)water.map.remove(old.node);
            var tile=reuseWater?old.water:water.map.insert(node,t.translucent());
            float radius=LightVisibility.radius(staging.mapped,offset,t.quads());
            var shadow=shadowIndex && tile!=null ? casters.prepare(s,staging.mapped,offset,t.quads(),t.opaque()) : null;
            var entry=new Entry(node,c.mesh,slice,blas,t,tile,t.opaqueOwners(),radius,shadow==null?null:shadow.mesh());
            resident.put(c.section,entry);
            if(old!=null)gpu.later(old::free);
            tiles.reset();
            uploads.add(new Upload(entry,build,shadow==null?null:shadow.build()));
        }
    }

    Accel.Structure build(VkCommandBuffer cmd,Frame frame,LevelRenderer renderer,View view,Dynamic geometry,
                          double seconds,WaterContacts.Snapshot events,Kernels kernels,float limit) {
        Vec3 eye=view.eye();
        accel.begin();
        lights.reset(config.effects().portalGlow()*.01f,eye.x,eye.y,eye.z);
        if(config.handLighting()) geometry.addLights(lights);
        int actors=geometry.worldQuads(), self=geometry.selfQuads(), hands=geometry.handQuads();
        int max=select(renderer,eye,Math.max(actors,Math.max(self,hands)),limit);
        int lodQuads=frame.distant.plan(frame.sceneUpload.mapped);
        var header=frame.sceneUpload.mapped;
        boolean shadowIndex=lodQuads==0 && (header.getInt(Frame.EFFECTS)&DistantTerrain.ENABLED)==0 &&
                Kernels.diffuseRr(header,header.getInt(Frame.FLAGS_OFFSET));
        accel.ensureIndices(cmd,Math.max(max,lodQuads));
        // At most 32 section builds share this short-lived stack frame. Reuse the layouts
        // used by the size query instead of asking the driver to size each BLAS twice.
        try (var s=MemoryStack.stackPush()) {
            stageTerrain(cmd,frame,eye,s,shadowIndex);
            int bytes=(actors+self+hands)*Geometry.QUAD;
            if (bytes>0) Gpu.copy(cmd,frame.dynamicUpload,0,frame.dynamic,0,bytes);
            int tail=frame.dynamicUpload.mapped.limit();
            if(tail<frame.dynamicUpload.bytes)
                Gpu.copy(cmd,frame.dynamicUpload,tail,frame.dynamic,tail,frame.dynamicUpload.bytes-tail);
            Accel.uploadsReady(cmd);
            for (var upload:uploads) {
                long vertices=upload.entry.slice.address();
                upload.build.record(cmd,upload.entry.blas,vertices);
                if(upload.shadow!=null)upload.shadow.record(cmd,upload.entry.shadow.blas(),vertices);
            }
        } finally {
            uploads.clear();
        }
        frame.sceneUpload.mapped.position(Frame.HEADER);
        torches.begin(view,limit);
        boolean rebuild=water.map.begin(eye.x,eye.y,eye.z);
        if(shadowIndex && water.map.present() &&
                view.forward().y<Math.abs(view.right().y*view.tanX())+Math.abs(view.up().y*view.tanY()))
            casters.begin(frame);
        // Position subtraction is double precision, before conversion to the TLAS's float space.
        for (var entry:resident.values()) {
            int bx=SectionPos.x(entry.node)<<4, by=SectionPos.y(entry.node)<<4, bz=SectionPos.z(entry.node)<<4;
            if(frame.skyOcclusion!=null)frame.skyOcclusion.mark(frame.readySections,bx,by,bz);
            if(rebuild)water.map.add(entry.water,bx,by,bz);
            float x=(float)(bx-eye.x),y=(float)(by-eye.y),z=(float)(bz-eye.z);
            frame.add(entry.blas,entry.slice.address(),entry.terrain.opaque(),1|WaterPass.STATIC_MASK,x,y,z,
                    entry.opaqueOwners,entry.shadow==null?entry.blas:entry.shadow.blas());
            if (entry.shadow!=null && entry.shadow.waterOnly() && LightVisibility.nearby(x,y,z,entry.radius))
                frame.markWater(frame.count()-1);
            lights.section(entry.terrain.lights(),x,y,z,frame.count()-1);
            if(view.medium()==CameraMedium.AIR && !entry.terrain.fireBounds().isEmpty())
                torches.section(entry.terrain.fireBounds(),x,y,z,frame.count()-1);
        }
        lights.write(frame.sceneUpload.mapped);
        if(rebuild)water.map.finish();
        water.prepare(frame,eye,view.size(),seconds,config.water(),rebuild,water.map.present(),view.underWater(),events);
        water.clipBoats(frame,geometry.boats);
        try (var stack=MemoryStack.stackPush()) {
            var batch=accel.new Batch(stack);
            if (actors>0) {
                // Amortize the coverage scan only in crowds with many local shadow rays.
                boolean manyShadows=frame.sceneUpload.mapped.getInt(Frame.VIEW_BYTES-8)!=0 ||
                        frame.sceneUpload.mapped.getFloat(Frame.VIEW_BYTES-4)>=12;
                long indices=actors>=4096 && manyShadows
                        ? kernels.classifyActors(cmd,frame,geometry.views(),actors) : 0;
                var blas=batch.add(frame.actors,actors,frame.dynamic.address,indices);
                // Visible to world rays and the short actor-only waterline probes.
                frame.add(blas,frame.dynamic.address,0,1|WaterPass.ACTOR_MASK,0,0,0);
            }
            if (self>0) {
                long address=frame.dynamic.address+(long)actors*Geometry.QUAD;
                var blas=batch.add(frame.self,self,address,0);
                // Excluded from primary world rays (mask 1), included in self reflections/shadows (mask 16)
                // and short actor-only waterline/underwater probes (WaterPass.ACTOR_MASK = 4).
                frame.add(blas,address,0,16|WaterPass.ACTOR_MASK,0,0,0);
            }
            if (hands>0) {
                long address=frame.dynamic.address+(long)(actors+self)*Geometry.QUAD;
                var blas=batch.add(frame.hands,hands,address,0);
                frame.add(blas,address,0,2,0,0,0);
            }
            batch.record(cmd);
        }
        frame.worldQuads=actors;
        if (actors==0 && self==0 && water.sun()) {
            int wf=frame.sceneUpload.mapped.getInt(Frame.WATER_OFFSET)|WaterPass.NO_WORLD_ACTORS;
            frame.sceneUpload.mapped.putInt(Frame.WATER_OFFSET,wf);
        }
        try (var s=MemoryStack.stackPush()) {
            var build=lodQuads==0 ? null : frame.distant.attach(frame,s);
            var data=frame.sceneUpload.mapped;
            lights.append(data);
            frame.torchOffset=(data.position()-Frame.HEADER)/16;
            frame.torchCount=torches.append(data);
            frame.uploadScene(cmd,tiles);
            Accel.uploadsReady(cmd);
            if(build!=null)frame.distant.record(cmd,frame,kernels,geometry.views(),build);
        }
        if (lodQuads==0 && kernels.lighting.useVisibility(frame,view)) {
            try {
                buildVisibility(cmd,frame,eye,actors+self,kernels);
            } catch (IllegalStateException failed) {
                kernels.lighting.disableVisibility(failed);
            }
        } else frame.visibility.skip();
        Accel.bottomReady(cmd);
        casters.build(cmd,frame);
        var tlas=accel.rebuild(cmd,frame.tlas,true,frame.count(),frame.instances.address);
        Accel.topReady(cmd);
        return tlas;
    }
    private void buildVisibility(VkCommandBuffer cmd,Frame frame,Vec3 eye,int moving,Kernels kernels) {
        var visibility=frame.visibility;
        Vec3 anchor=visibility.begin(gpu,eye);
        // Match the instance numbers above, including sections outside
        // the working set. Allow one block of movement from the anchor.
        int id=0;
        for (var e:resident.values()) {
            if (!Float.isFinite(e.radius) || e.radius>128) return;
            float x=(float)((SectionPos.x(e.node)<<4)-anchor.x);
            float y=(float)((SectionPos.y(e.node)<<4)-anchor.y);
            float z=(float)((SectionPos.z(e.node)<<4)-anchor.z);
            if (LightVisibility.nearby(x,y,z,e.radius+1) &&
                    !visibility.addTerrain(e.blas,e.slice.address(),id,e.terrain.quads(),e.terrain.opaque(),x,y,z)) return;
            id++;
        }
        // Include the hidden avatar as well. A held lamp may ignore it but
        // we never certify a clear path through a potentially visible actor.
        var header=frame.sceneUpload.mapped;
        if (visibility.broad && header.getInt(Frame.WATER_OFFSET+4)>1 && header.getFloat(SkyOcclusion.INDEX)>0 &&
                visibility.groupActors(frame.dynamicUpload.mapped,moving)) moving=0;
        else if (!visibility.add(frame.dynamic.address,id,moving,0,0,0,0)) return;
        visibility.build(cmd,gpu,accel,kernels.layout,kernels.lighting.shadowBounds,moving);
    }
    int size() { return resident.size(); }
    boolean readyForStill() { return !resident.isEmpty() && buildList.isEmpty(); }
    void settings(Config next) { config=next; tiles.reset(); }
    void resetTimeline(WaterContacts.Snapshot contacts) {
        tiles.reset();
        water.resetTimeline(contacts);
    }
    @Override public void close() {
        resident.values().forEach(Entry::free);
        resident.clear();
        water.close();
        casters.close();
        arena.close();
    }
}
