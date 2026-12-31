package dev.voxlumen;

import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.minecraft.util.Util;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import static org.lwjgl.vulkan.VK12.*;

/** Render-thread lifetime. The same texture may move to a different dynamic slot every frame. */
public final class LabPbr implements AutoCloseable {
    private static final Map<Identifier,Atlas> atlases=new HashMap<>();
    private static int generation;
    private static final long ENTITY_CACHE=256L<<20;
    private final LinkedHashMap<Identifier,Material> cache=new LinkedHashMap<>(32,.75f,true);
    private final Map<Identifier,Pending> pending=new HashMap<>();
    private int revision;
    private long entityBytes;
    private boolean enabled;

    record Region(Identifier name,int x,int y,int w,int h,AtlasTransfers.Sequence sequence,int rows) {}
    public static final class Atlas {
        private final Identifier id;
        private final int width,height;
        private final List<Region> sprites;
        private long ticks;
        private Atlas(Identifier id,int width,int height,List<Region> sprites) {
            this.id=id;
            this.width=width;
            this.height=height;
            this.sprites=List.copyOf(sprites);
        }
        public void tick() { ticks++; }
        long ticks() { return ticks; }
        public void retire() { if(atlases.remove(id,this))generation++; }
    }

    public static Atlas publish(Identifier id,GpuTexture texture,List<TextureAtlasSprite> sprites) {
        int width=texture.getWidth(0),height=texture.getHeight(0);
        var regions=new ArrayList<Region>(sprites.size());
        for(var sprite:sprites) {
            var contents=sprite.contents();
            var source=(AtlasTransfers.Source)contents;
            regions.add(new Region(contents.name().withPrefix("textures/"),Math.round(sprite.getU0()*width),
                    Math.round(sprite.getV0()*height),contents.width(),contents.height(),source.vl$sequence(),
                    source.vl$images()[0].getHeight()/contents.height()));
        }
        return publish(id,width,height,regions);
    }

    static Atlas publish(Identifier id,int width,int height,List<Region> regions) {
        var atlas=new Atlas(id,width,height,regions);
        atlases.put(id,atlas);
        generation++;
        return atlas;
    }

    boolean refresh(Gpu gpu,boolean active) {
        if(revision==generation && enabled==active)return false;
        revision=generation;
        enabled=active;
        discardPending();
        for(var material:cache.values())if(material.buffer!=null)gpu.later(material.buffer::close);
        cache.clear();
        entityBytes=0;
        return true;
    }

    private static final class Pending {
        final CompletableFuture<MaterialAtlas.Prepared> result;
        volatile boolean discarded;
        Pending(Atlas atlas,ResourceProvider resources) {
            result=CompletableFuture.supplyAsync(()->{
                var maps=new MaterialAtlas(atlas.width,atlas.height);
                for(var r:atlas.sprites) {
                    if(discarded)return null;
                    maps.add(resources,r.name,r.x,r.y,r.w,r.h,r.sequence,r.rows);
                }
                return maps.prepare(()->discarded);
            },Util.backgroundExecutor());
        }
        void discard() {
            discarded=true;
            result.thenAccept(prepared->{ if(prepared!=null)prepared.close(); });
        }
    }

    boolean readyForStill() { return pending.isEmpty(); }

    private void discardPending() {
        for(var job:pending.values())job.discard();
        pending.clear();
    }

    boolean bind(Gpu gpu,VkCommandBuffer cmd,ByteBuffer scene,Map<Identifier,Integer> slots,ResourceProvider resources,
            ByteBuffer quads) {
        for(int i=Frame.MATERIALS;i<Frame.LIGHT_GRID;i+=8)scene.putLong(i,0);
        if(!enabled)return false;
        boolean changed=false;
        for(var entry:slots.entrySet()) {
            var id=entry.getKey();
            var material=cache.get(id);
            if(material==null) {
                try {
                    var atlas=atlases.get(id);
                    if(atlas!=null) {
                        var job=pending.computeIfAbsent(id,key->new Pending(atlas,resources));
                        if(!job.result.isDone())continue;
                        pending.remove(id);
                        try(var prepared=job.result.join()) {
                            material=prepared==null?Material.EMPTY:prepared.upload(gpu,cmd,atlas,id);
                            changed|=material.buffer!=null;
                        }
                    } else {
                        material=standalone(gpu,cmd,resources,id);
                        if(material.buffer!=null)entityBytes+=material.buffer.bytes;
                    }
                } catch(RuntimeException ex) {
                    Config.LOG.warn("LabPBR disabled for {} this reload: {}",id,ex.toString());
                    material=Material.EMPTY;
                }
                cache.put(id,material);
            }
            if(material.buffer==null)continue;
            if(material.coverage!=null && !material.coverage.used(quads,entry.getValue()))continue;
            material.animate(cmd);
            scene.putLong(Frame.MATERIALS+8*entry.getValue(),material.buffer.address);
        }
        // Keep the active working set and both stitched atlases. Free older
        // standalone textures only after the last in-flight submission retires.
        if(entityBytes>ENTITY_CACHE)for(var it=cache.entrySet().iterator();entityBytes>ENTITY_CACHE && it.hasNext();) {
            var entry=it.next();
            var victim=entry.getValue();
            if(victim.buffer==null || victim.atlas!=null || slots.containsKey(entry.getKey()))continue;
            it.remove();
            entityBytes-=victim.buffer.bytes;
            gpu.later(victim.buffer::close);
        }
        return changed;
    }

    private static Material standalone(Gpu gpu,VkCommandBuffer cmd,ResourceProvider resources,Identifier id) {
        String path=id.getPath();
        if(!path.startsWith("textures/") || path.startsWith("textures/atlas/") || !path.endsWith(".png"))
            return Material.EMPTY;
        var maps=new MaterialAtlas(1,1);
        maps.add(resources,id.withPath(path.substring(0,path.length()-4)),0,0,1,1,null,1);
        try(var prepared=maps.prepare(()->false)) {
            return prepared==null?Material.EMPTY:prepared.upload(gpu,cmd,null,id);
        }
    }

    record Material(Gpu.Buffer buffer,Atlas atlas,List<MaterialAtlas.Animation> animations,MaterialAtlas.Coverage coverage) {
        static final Material EMPTY=new Material(null,null,List.of(),null);
        void animate(VkCommandBuffer cmd) {
            if(animations.isEmpty())return;
            long time=atlas==null?0:atlas.ticks;
            try(var stack=MemoryStack.stackPush()) {
                var update=stack.mallocInt(3);
                for(var animation:animations) {
                    if(animation.advance(time,update))
                        vkCmdUpdateBuffer(cmd,buffer.handle,animation.offset(),update);
                }
            }
        }
    }

    public void close() {
        discardPending();
        for(var material:cache.values())if(material.buffer!=null)material.buffer.close();
        cache.clear();
        entityBytes=0;
    }
}
