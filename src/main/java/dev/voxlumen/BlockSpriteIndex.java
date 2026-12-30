package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/**
 * Immutable after publication. Worker threads can recover material hints from texture UVs
 * without touching a live texture manager, native image or another renderer's private cache.
 */
public final class BlockSpriteIndex {
    private static final int GRID = 128;
    private record Entry(float u0,float v0,float u1,float v1,String name,Entry next) {}
    private final Entry[] cells = new Entry[GRID*GRID];
    private static final BlockSpriteIndex EMPTY = new BlockSpriteIndex();
    private static final AtomicReference<BlockSpriteIndex> CURRENT = new AtomicReference<>(EMPTY);
    private static final int PORTAL_FALLBACK=0x3c03ff;
    private int netherColor=PORTAL_FALLBACK;
    private LichenLights lichen;

    BlockSpriteIndex() {}
    static BlockSpriteIndex current() { return CURRENT.get(); }
    int netherColor() { return netherColor; }
    LichenLights lichen() { return lichen; }

    public static BlockSpriteIndex publish(List<TextureAtlasSprite> sprites) {
        var index = new BlockSpriteIndex();
        for (var sprite:sprites) {
            var id=sprite.contents().name();
            String name=id.getPath();
            if(name.equals("block/nether_portal") && id.getNamespace().equals("minecraft")) {
                var image=((AtlasTransfers.Source)sprite.contents()).vl$images()[0];
                index.netherColor=portalColor(image.getPixelBytes(),image.getWidth(),image.getHeight());
            } else if(name.equals("block/glow_lichen") && id.getNamespace().equals("minecraft")) {
                var image=((AtlasTransfers.Source)sprite.contents()).vl$images()[0];
                index.lichen=new LichenLights(image.getPixelBytes(),image.getWidth(),image.getHeight(),
                        sprite.contents().width(),sprite.contents().height(),
                        sprite.getU0(),sprite.getV0(),sprite.getU1(),sprite.getV1());
            }
            if (Geometry.material(0,name,0)!=0)
                index.add(sprite.getU0(),sprite.getV0(),sprite.getU1(),sprite.getV1(),name);
        }
        CURRENT.set(index);
        return index;
    }
    public void retire() { CURRENT.compareAndSet(this,EMPTY); }

    // Match the tracer's squared RGB response. Average the animation sheet once
    // at atlas upload, so its light does not pulse or require GPU readback.
    static int portalColor(ByteBuffer rgba,int width,int height) {
        long r=0,g=0,b=0;
        int dx=Math.max(1,width/128),dy=Math.max(1,height/512);
        for(int y=dy/2;y<height;y+=dy) for(int x=dx/2;x<width;x+=dx) {
            int i=(y*width+x)*4,a=rgba.get(i+3)&255;
            int red=rgba.get(i)&255,green=rgba.get(i+1)&255,blue=rgba.get(i+2)&255;
            r+=a*red*red; g+=a*green*green; b+=a*blue*blue;
        }
        long peak=Math.max(r,Math.max(g,b));
        if(peak==0)return PORTAL_FALLBACK;
        return (int)((255*r+peak/2)/peak)<<16 | (int)((255*g+peak/2)/peak)<<8 | (int)((255*b+peak/2)/peak);
    }

    private static int cell(float v) { return Math.clamp((int)(v*GRID),0,GRID-1); }
    void add(float x0,float y0,float x1,float y1,String name) {
        if (!(x1>x0 && y1>y0)) return;
        for (int y=cell(y0);y<=cell(y1);y++) for(int x=cell(x0);x<=cell(x1);x++) {
            int slot=y*GRID+x;
            cells[slot]=new Entry(x0,y0,x1,y1,name,cells[slot]);
        }
    }
    String lookup(float u,float v) {
        for (var e=cells[cell(v)*GRID+cell(u)];e!=null;e=e.next)
            if (u>=e.u0 && u<e.u1 && v>=e.v0 && v<e.v1) return e.name;
        return "";
    }
}
