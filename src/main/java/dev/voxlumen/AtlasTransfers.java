package dev.voxlumen;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.voxlumen.mixin.*;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.lwjgl.system.MemoryUtil;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

/** Texture uploads use transfer commands instead of rendering a pair of triangles per sprite. */
public final class AtlasTransfers implements AutoCloseable {
    public interface Source {
        NativeImage[] vl$images();
        Sequence vl$sequence();
    }
    public record Sequence(int[] indices,int[] durations,int columns,boolean interpolate) {
        public static Sequence from(AnimationAccess animation) {
            List<?> frames=animation.vl$frames();
            int[] ids=new int[frames.size()], durations=new int[frames.size()];
            for (int i=0;i<ids.length;i++) {
                var frame=(FrameAccess)frames.get(i);
                ids[i]=frame.vl$index();
                durations[i]=Math.max(1,frame.vl$time());
            }
            return new Sequence(ids,durations,animation.vl$columns(),animation.vl$interpolate());
        }
    }
    private static final class Tile {
        final NativeImage[] images;
        final int x,y,pad,w,h;
        final Sequence sequence;
        int frame,time;
        Tile(TextureAtlasSprite sprite,int width) {
            var source=(Source)sprite.contents();
            images=source.vl$images();
            sequence=source.vl$sequence();
            x=sprite.getX(); y=sprite.getY();
            pad=Math.round(sprite.getU0()*width)-x;
            w=sprite.contents().width(); h=sprite.contents().height();
            if (pad<0 || sprite.isAnimated()!=(sequence!=null)) throw new IllegalStateException("Unexpected sprite metadata");
        }
        boolean advance() {
            boolean dirty=sequence.interpolate;
            if (++time>=sequence.durations[frame]) {
                int current=frame;
                frame=(frame+1)%sequence.indices.length;
                dirty|=sequence.indices[current]!=sequence.indices[frame];
                time=0;
            }
            return dirty;
        }
        void write(ByteBuffer out,int base,int stride,int level) {
            var image=images[level];
            int sw=w>>level,sh=h>>level;
            int dw=(w+pad*2)>>level, dh=(h+pad*2)>>level;
            int a=0,b=0,alpha=0;
            if (sequence!=null) {
                int old=sequence.indices[frame], next=sequence.indices[(frame+1)%sequence.indices.length];
                a=(old%sequence.columns)*sw+(old/sequence.columns)*sh*image.getWidth();
                b=(next%sequence.columns)*sw+(next/sequence.columns)*sh*image.getWidth();
                if (sequence.interpolate) alpha=(int)(256L*time/sequence.durations[frame]);
            }
            ByteBuffer raw=image.getPixelBytes().order(ByteOrder.nativeOrder());
            blit(raw,image.getWidth(),a,b,alpha,sw,sh,out,base,stride,dw,dh);
        }
    }
    private final GpuTexture target;
    private final List<Tile> animated=new ArrayList<>();
    private ByteBuffer scratch;
    public AtlasTransfers(GpuTexture target,List<TextureAtlasSprite> sprites) {
        this.target=target;
        var all=new ArrayList<Tile>(sprites.size());
        for (var sprite:sprites) {
            var tile=new Tile(sprite,target.getWidth(0));
            all.add(tile);
            if (tile.sequence!=null) animated.add(tile);
        }
        try {
            for (int level=0;level<target.getMipLevels();level++) {
                int width=target.getWidth(level),height=target.getHeight(level);
                long bytes=(long)width*height*4;
                if (bytes<=32L<<20) {
                    var data=MemoryUtil.memCalloc((int)bytes);
                    try {
                        for (var tile:all) tile.write(data,(tile.y>>level)*width+(tile.x>>level),width,level);
                        upload(data,level,0,0,width,height);
                    } finally { MemoryUtil.memFree(data); }
                } else {
                    for (var tile:all) update(tile,level);
                }
            }
        } catch (Throwable e) { close(); throw e; }
    }
    private void update(Tile tile,int level) {
        int w=(tile.w+tile.pad*2)>>level,h=(tile.h+tile.pad*2)>>level;
        int bytes=Math.multiplyExact(Math.multiplyExact(w,h),4);
        if (scratch==null || scratch.capacity()<bytes) {
            if (scratch!=null) { MemoryUtil.memFree(scratch); scratch=null; }
            scratch=MemoryUtil.memAlloc(bytes);
        }
        scratch.clear().limit(bytes);
        tile.write(scratch,0,w,level);
        upload(scratch,level,tile.x>>level,tile.y>>level,w,h);
    }
    private void upload(ByteBuffer data,int level,int x,int y,int w,int h) {
        RenderSystem.getDevice().createCommandEncoder().writeToTexture(target,data,level,0,x,y,w,h);
    }
    public void tick() {
        for (var tile:animated) if (tile.advance()) {
            for (int level=0;level<target.getMipLevels();level++) update(tile,level);
        }
    }
    public void close() {
        if (scratch!=null) { MemoryUtil.memFree(scratch); scratch=null; }
        animated.clear();
    }
    /** Expand clamped edge texels into atlas padding. All offsets and strides here are pixels. */
    static void blit(ByteBuffer src,int pitch,int first,int second,int mix,int w,int h,
                     ByteBuffer dst,int start,int stride,int dw,int dh) {
        if (w<=0 || h<=0 || w>dw || h>dh || mix<0 || mix>256) throw new IllegalArgumentException("Bad sprite");
        int left=(dw-w)/2, top=(dh-h)/2;
        for (int y=0;y<dh;y++) {
            int row=Math.clamp(y-top,0,h-1)*pitch, dest=start+y*stride;
            if (mix==0 && dw==w) {
                dst.put(dest*4,src,(first+row)*4,w*4);
                continue;
            }
            for (int x=0;x<dw;x++) {
                int j=row+Math.clamp(x-left,0,w-1);
                int a=src.getInt((first+j)*4);
                if (mix!=0) {
                    int b=src.getInt((second+j)*4);
                    int rb=((a&0x00ff00ff)*(256-mix)+(b&0x00ff00ff)*mix)>>>8;
                    int ga=(((a>>>8)&0x00ff00ff)*(256-mix)+((b>>>8)&0x00ff00ff)*mix);
                    a=(rb&0x00ff00ff)|(ga&0xff00ff00);
                }
                dst.putInt((dest+x)*4,a);
            }
        }
    }
}
