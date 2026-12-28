package dev.voxlumen;

import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.SectionPos;
import static dev.voxlumen.Geometry.*;

/** Only accepted build outputs cross from Sodium's extraction thread to the ray scene. */
public final class SodiumTerrain {
    private static final AtomicReference<Session> CURRENT=new AtomicReference<>();

    private SodiumTerrain() {}

    public interface Output {
        void vl$setSnapshot(Snapshot snapshot);
        Snapshot vl$snapshot();
    }

    public record Snapshot(Terrain full,Terrain culled,Throwable error) implements SectionLink {
        @Override public Terrain vl$terrain(boolean leafCulling) { return leafCulling?culled:full; }
    }

    public static final class Section implements TerrainSection {
        private final Object world;
        private final long node;
        private SectionLink mesh;

        private Section(Object world,long node) { this.world=world; this.node=node; }
        @Override public long vl$node() { return node; }
        @Override public SectionLink vl$mesh() {
            var current=CURRENT.get();
            return current!=null && current.world==world ? mesh : null;
        }
    }

    public static Session open() {
        var session=new Session();
        CURRENT.set(session);
        return session;
    }

    public static String failure() {
        var session=CURRENT.get();
        return session==null?null:session.failure;
    }

    /** Render thread only. This view stays structurally unchanged until the next frame. */
    public static Collection<Section> sections() {
        var session=CURRENT.get();
        return session==null ? List.of() : session.drain();
    }

    public static final class Session {
        private final Object world=new Object();
        private final Long2ObjectOpenHashMap<Section> sections=new Long2ObjectOpenHashMap<>();
        private final Collection<Section> view=Collections.unmodifiableCollection(sections.values());
        private final Long2ObjectOpenHashMap<SectionLink> pending=new Long2ObjectOpenHashMap<>();
        private final LongOpenHashSet removed=new LongOpenHashSet();
        private volatile String failure;

        private Session() {}

        public void accept(Object section,Object output) {
            if(failure!=null || CURRENT.get()!=this)return;
            try {
                var snapshot=((Output)output).vl$snapshot();
                if(snapshot!=null && snapshot.error()!=null) {
                    fail(snapshot.error());
                    return;
                }
                // Sodium also constructs empty results without scheduling a meshing task.
                if(snapshot==null && !((Map<?,?>)Access.MESHES.get(output)).isEmpty())
                    throw new IllegalStateException("Sodium meshing hook missed a non-empty result");
                publish(((SectionPos)Access.POSITION.invoke(section)).asLong(),snapshot);
            } catch(ReflectiveOperationException | RuntimeException | LinkageError ex) {
                fail(ex);
            }
        }

        private void fail(Throwable ex) {
            failure="无法读取 Sodium 地形网格，请检查 Sodium 版本和其他渲染模组。";
            Config.LOG.error("Could not capture Sodium terrain",ex);
        }

        // Coalesce updates even when the ray tracer is paused. An unload followed by a
        // replacement at identical coordinates must still retire the old section handle.
        synchronized void publish(long node,SectionLink mesh) {
            if(mesh==null && !sections.containsKey(node))pending.remove(node);
            else pending.put(node,mesh);
        }

        public synchronized void unload(long node) {
            pending.remove(node);
            if(sections.containsKey(node))removed.add(node);
        }

        private synchronized Collection<Section> drain() {
            if(!removed.isEmpty()) {
                for(var it=removed.iterator();it.hasNext();)sections.remove(it.nextLong()).mesh=null;
                removed.clear();
            }
            if(!pending.isEmpty()) {
                for(var it=Long2ObjectMaps.fastIterator(pending);it.hasNext();) {
                    var entry=it.next();
                    long node=entry.getLongKey();
                    var section=sections.get(node);
                    if(section==null) {
                        if(entry.getValue()==null)continue;
                        sections.put(node,section=new Section(world,node));
                    }
                    section.mesh=entry.getValue();
                }
                pending.clear();
            }
            return view;
        }

        public void close() { CURRENT.compareAndSet(this,null); }
    }

    /** Called before the meshing worker releases its LevelSlice. Never retain a Sodium buffer. */
    public static void capture(Object context,Object output) {
        if(!(output instanceof Output target) || failure()!=null)return;
        Snapshot snapshot;
        try {
            snapshot=Access.read(context,output);
        } catch(ReflectiveOperationException | RuntimeException | LinkageError ex) {
            // Stale or cancelled builds are discarded by Sodium, including any capture error.
            snapshot=new Snapshot(null,null,ex);
        }
        target.vl$setSnapshot(snapshot);
    }

    // All Sodium names stay behind the optional worker entry point. Resolve public
    // members once per class loader, with no reflective calls inside the vertex loop.
    private static final class Access {
        private static final String CHUNK="net.caffeinemc.mods.sodium.client.render.chunk.";
        private static final Field SECTION,MESHES,CACHE,SORTING,BUILDERS;
        private static final Method POSITION,SLICE,TRANSLUCENT,DISCARD,VERTICES,BUFFER,MODIFIED,CREATE,FREE;

        static {
            try {
                var output=type("compile.ChunkBuildOutput");
                SECTION=output.getField("section");
                POSITION=SECTION.getType().getMethod("getPosition");
                MESHES=output.getField("meshes");
                SORTING=output.getField("translucentData");
                MODIFIED=SORTING.getType().getMethod("meshesWereModified");
                var context=type("compile.ChunkBuildContext");
                CACHE=context.getField("cache");
                BUILDERS=context.getField("buffers");
                SLICE=CACHE.getType().getMethod("getWorldSlice");
                var pass=type("terrain.TerrainRenderPass");
                CREATE=BUILDERS.getType().getMethod("createMesh",pass,int.class,boolean.class,boolean.class);
                TRANSLUCENT=pass.getMethod("isTranslucent");
                DISCARD=pass.getMethod("supportsFragmentDiscard");
                VERTICES=type("data.BuiltSectionMeshParts").getMethod("getVertexData");
                BUFFER=VERTICES.getReturnType().getMethod("getDirectBuffer");
                FREE=VERTICES.getReturnType().getMethod("free");
                var formats=type("vertex.format.ChunkMeshFormats");
                var current=formats.getMethod("getCurrent");
                var format=current.invoke(null);
                if(format!=formats.getField("COMPACT").get(null) ||
                        ((VertexFormat)current.getReturnType().getMethod("getVertexFormat").invoke(format)).getVertexSize()!=SodiumQuads.VERTEX)
                    throw new IllegalStateException("Unsupported Sodium vertex format");
            } catch(ReflectiveOperationException ex) {
                throw new ExceptionInInitializerError(ex);
            }
        }

        private static Class<?> type(String suffix) throws ClassNotFoundException {
            return Class.forName(CHUNK+suffix,false,SodiumTerrain.class.getClassLoader());
        }

        private static Layer readTranslucent(Object context,Object output,Object pass,ByteBuffer data,BlockSpriteIndex atlas)
                throws ReflectiveOperationException {
            var sorting=SORTING.get(output);
            if(sorting==null || !(boolean)MODIFIED.invoke(sorting))return SodiumQuads.decode(data,GLASS,atlas);
            // The BSP sorter can leave unused slots in the final vertex buffer. Ray tracing
            // needs the unsplit surfaces and has no raster index list to skip those slots.
            var original=CREATE.invoke(BUILDERS.get(context),pass,0,false,false);
            var vertices=VERTICES.invoke(original);
            try {
                return SodiumQuads.decode((ByteBuffer)BUFFER.invoke(vertices),GLASS,atlas);
            } finally {
                FREE.invoke(vertices);
            }
        }

        static Snapshot read(Object context,Object output) throws ReflectiveOperationException {
            var pos=(SectionPos)POSITION.invoke(SECTION.get(output));
            var region=(BlockAndTintGetter)SLICE.invoke(CACHE.get(context));
            var meshes=(Map<?,?>)MESHES.get(output);
            var atlas=BlockSpriteIndex.current();
            Layer solid=null,cutout=null,translucent=null;
            for(var entry:meshes.entrySet()) {
                var pass=entry.getKey();
                var data=(ByteBuffer)BUFFER.invoke(VERTICES.invoke(entry.getValue()));
                if((boolean)TRANSLUCENT.invoke(pass))translucent=readTranslucent(context,output,pass,data,atlas);
                else if((boolean)DISCARD.invoke(pass))cutout=SodiumQuads.decode(data,CUTOUT,atlas);
                else solid=SodiumQuads.decode(data,0,atlas);
            }
            var blocks=BlockLights.scan(pos,region);
            BlockLights.bind(blocks.emitters(),solid);
            BlockLights.bind(blocks.emitters(),cutout);
            BlockLights.bind(blocks.emitters(),translucent);
            if(cutout!=null || translucent!=null) {
                var cells=WaterBoundary.cells(pos,region);
                if(cutout!=null)cutout=WaterBoundary.bind(cutout,cells);
                if(translucent!=null)translucent=WaterBoundary.bind(translucent,cells);
            }
            var lights=BlockLights.finish(blocks.emitters());
            if(meshes.isEmpty() && lights.isEmpty())return null;
            var full=new Terrain(solid,cutout,translucent,lights);
            var culled=blocks.leaves()==null?full:blocks.leaves().cull(full);
            return new Snapshot(full,culled,null);
        }
    }
}
