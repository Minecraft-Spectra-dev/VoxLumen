package dev.voxlumen;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.util.*;

/** Cache by both render-section identity and published mesh. A relocated section cannot alias old terrain. */
final class Scene implements AutoCloseable {
    private Config config;
    private final Gpu gpu;
    private final Arena arena;
    private final Accel accel;
    private final IdentityHashMap<RenderSection,Entry> resident = new IdentityHashMap<>();
    private final PriorityQueue<Candidate> pending = new PriorityQueue<>(Comparator.comparingDouble(Candidate::score).reversed());
    private final ArrayList<Candidate> buildList = new ArrayList<>();
    private final ArrayList<Upload> uploads = new ArrayList<>();
    private boolean warned;
    private final LightSet lights = new LightSet();
    private final WaterPass water;
    private static final int UPLOAD_BUDGET = 6<<20;
    private record Candidate(RenderSection section, SectionMesh mesh, Geometry.Terrain terrain, double score) {}
    private record Upload(Entry entry, Accel.Build build) {}
    private record Entry(long node, SectionMesh source, Arena.Slice slice, Accel.Structure blas,
                         Geometry.Terrain terrain,WaterMap.Tile water) {
        void free() { blas.close(); slice.release(); }
    }
    Scene(Gpu gpu, Accel accel, Config config) {
        this.gpu=gpu;
        this.accel=accel;
        this.config=config;
        water=new WaterPass(gpu);
        arena=new Arena(gpu,config.memoryMiB());
    }
    private static double distance(RenderSection s,Vec3 eye) {
        var p=s.getRenderOrigin();
        double x=p.getX()+8-eye.x, y=p.getY()+8-eye.y, z=p.getZ()+8-eye.z;
        return x*x+y*y+z*z;
    }

    private void queue(RenderSection section,SectionMesh mesh,Geometry.Terrain terrain,double score) {
        if(pending.size()>=config.sectionsPerFrame() && score>=pending.peek().score)return;
        pending.add(new Candidate(section,mesh,terrain,score));
        if(pending.size()>config.sectionsPerFrame()) pending.poll();
    }
    private int select(LevelRenderer renderer,Vec3 eye,int dynamicCount) {
        pending.clear(); buildList.clear();
        double radius=Math.min(config.radius(), renderer.viewArea()==null ? config.radius() :
                renderer.viewArea().getViewDistance())*16.0+14;
        var it=resident.keySet().iterator();
        while (it.hasNext()) {
            RenderSection section=it.next();
            Entry entry=resident.get(section);
            double d=distance(section,eye);
            if (entry.source!=section.getSectionMesh() || entry.node!=section.getSectionNode() || d>radius*radius) {
                it.remove();
                retire(entry);
            } else {
                // Keep the previous BLAS visible until its replacement fits
                // the normal per-frame upload and section budgets.
                var base=((Geometry.SectionLink)entry.source).vl$terrain(config.leafCulling());
                var desired=base.forFire(config.volumetricFire());
                if(desired==entry.terrain)continue;
                // A section filled entirely with leaves can have no external faces.
                if(desired.quads()==0) {
                    it.remove();
                    retire(entry);
                } else queue(section,entry.source,desired,d);
            }
        }
        for (var section:renderer.visibleSections()) {
            if (resident.containsKey(section)) continue;
            var mesh=section.getSectionMesh();
            if (!(mesh instanceof Geometry.SectionLink link)) continue;
            Geometry.Terrain terrain=link.vl$terrain(config.leafCulling());
            if (terrain==null) continue;
            if (terrain.quads()==0) {
                var pos=section.getRenderOrigin();
                for(var light:terrain.lights()) lights.add(light,(float)(pos.getX()-eye.x),
                        (float)(pos.getY()-eye.y),(float)(pos.getZ()-eye.z));
                continue;
            }
            double d=distance(section,eye);
            if (d<=radius*radius)queue(section,mesh,terrain.forFire(config.volumetricFire()),d);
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
    private void makeSpace(Vec3 eye,double priority) {
        if (!warned) {
            Config.LOG.warn("VoxLumen terrain cache is full. Prioritizing nearby geometry.");
            warned=true;
        }
        RenderSection victim=null;
        double far=priority+256;
        for (var section:resident.keySet()) {
            double d=distance(section,eye);
            if (d>far) { victim=section; far=d; }
        }
        if (victim!=null) retire(resident.remove(victim));
    }
    private void retire(Entry entry) {
        if(entry.water!=null)water.map.remove(entry.node);
        gpu.later(entry::free);
    }
    private void stageTerrain(VkCommandBuffer cmd,Frame frame,Vec3 eye,MemoryStack s) {
        uploads.clear();
        if (buildList.isEmpty()) return;
        int size=0;
        for (var c:buildList) size+=c.terrain.storageBytes();
        var staging=frame.staging(size);
        for (var c:buildList) {
            if (c.mesh!=c.section.getSectionMesh()) continue;
            var old=resident.get(c.section);
            if(old!=null && old.terrain==c.terrain)continue;
            var t=c.terrain;
            int dataBytes=t.storageBytes();
            int asOffset=FreeList.padded(dataBytes);
            var build=accel.new Build(s,false,t.quads(),t.opaque(),false);
            var slice=arena.allocate((long)asOffset+build.bytes);
            if (slice==null || old==null && resident.size()>=Frame.MAX_INSTANCES-3) {
                if (slice!=null) slice.release();
                makeSpace(eye,c.score);
                break;
            }
            int offset=staging.mapped.position();
            t.write(staging.mapped);
            if (staging.mapped.position()-offset!=dataBytes) throw new IllegalStateException("Terrain byte count");
            Gpu.copy(cmd,staging,offset,slice.buffer(),slice.offset(),dataBytes);
            var blas=accel.new Structure(slice.buffer(),slice.offset()+asOffset,build.bytes,false);
            long node=c.section.getSectionNode();
            // Switching fire or leaf layouts leaves the water columns unchanged.
            var tile=old==null?water.map.insert(node,t.translucent()):old.water;
            var entry=new Entry(node,c.mesh,slice,blas,t,tile);
            resident.put(c.section,entry);
            if(old!=null)gpu.later(old::free);
            uploads.add(new Upload(entry,build));
        }
    }

    Accel.Structure build(VkCommandBuffer cmd,Frame frame,LevelRenderer renderer,View view,Dynamic geometry,
                          double seconds,WaterContacts.Snapshot events) {
        Vec3 eye=view.eye();
        accel.begin();
        lights.reset();
        if(config.handLighting()) geometry.addLights(lights);
        int actors=geometry.worldQuads(), self=geometry.selfQuads(), hands=geometry.handQuads();
        int max=select(renderer,eye,Math.max(actors,Math.max(self,hands)));
        accel.ensureIndices(cmd,max);
        // At most 32 section builds share this short-lived stack frame. Reuse the layouts
        // used by the size query instead of asking the driver to size each BLAS twice.
        try (var s=MemoryStack.stackPush()) {
            stageTerrain(cmd,frame,eye,s);
            int bytes=(actors+self+hands)*Geometry.QUAD;
            if (bytes>0) Gpu.copy(cmd,frame.dynamicUpload,0,frame.dynamic,0,bytes);
            int tail=frame.dynamicUpload.mapped.limit();
            if(tail<frame.dynamicUpload.bytes)
                Gpu.copy(cmd,frame.dynamicUpload,tail,frame.dynamic,tail,frame.dynamicUpload.bytes-tail);
            Accel.uploadsReady(cmd);
            for (var upload:uploads) upload.build.record(cmd,upload.entry.blas,upload.entry.slice.address());
        } finally {
            uploads.clear();
        }
        frame.sceneUpload.mapped.position(Frame.HEADER);
        boolean rebuild=water.map.begin(eye.x,eye.y,eye.z);
        // Position subtraction is double precision, before conversion to the TLAS's float space.
        for (var section:resident.keySet()) {
            var entry=resident.get(section);
            var pos=section.getRenderOrigin();
            if(rebuild)water.map.add(entry.water,pos.getX(),pos.getY(),pos.getZ());
            float x=(float)(pos.getX()-eye.x),y=(float)(pos.getY()-eye.y),z=(float)(pos.getZ()-eye.z);
            frame.add(entry.blas,entry.slice.address(),entry.terrain.opaque(),1|WaterPass.STATIC_MASK,x,y,z);
            if (Math.abs(x+8)<40 && Math.abs(y+8)<40 && Math.abs(z+8)<40) {
                for(var light:entry.terrain.lights()) lights.add(light,x,y,z,frame.count()-1);
            }
        }
        lights.write(frame.sceneUpload.mapped);
        if(rebuild)water.map.finish();
        water.prepare(frame,eye,view.size(),seconds,config.water(),rebuild,water.map.present(),view.underWater(),events);
        water.clipBoats(frame,geometry.boats);
        if (actors>0) {
            var blas=accel.rebuild(cmd,frame.actors,false,actors,frame.dynamic.address);
            // Visible to world rays and the short actor-only waterline probes.
            frame.add(blas,frame.dynamic.address,0,1|WaterPass.ACTOR_MASK,0,0,0);
        }
        if (self>0) {
            long address=frame.dynamic.address+(long)actors*Geometry.QUAD;
            var blas=accel.rebuild(cmd,frame.self,false,self,address);
            // Excluded from primary world rays (mask 1), included in self reflections/shadows (mask 16)
            // and short actor-only waterline/underwater probes (WaterPass.ACTOR_MASK = 4).
            frame.add(blas,address,0,16|WaterPass.ACTOR_MASK,0,0,0);
        }
        if (hands>0) {
            long address=frame.dynamic.address+(long)(actors+self)*Geometry.QUAD;
            var blas=accel.rebuild(cmd,frame.hands,false,hands,address);
            frame.add(blas,address,0,2,0,0,0);
        }
        frame.uploadScene(cmd);
        Accel.uploadsReady(cmd);
        Accel.bottomReady(cmd);
        var tlas=accel.rebuild(cmd,frame.tlas,true,frame.count(),frame.instances.address);
        Accel.topReady(cmd);
        return tlas;
    }
    int size() { return resident.size(); }
    void settings(Config next) { config=next; }
    @Override public void close() {
        resident.values().forEach(Entry::free);
        resident.clear();
        water.close();
        arena.close();
    }
}
