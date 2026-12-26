package dev.voxlumen;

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

    BlockSpriteIndex() {}
    static BlockSpriteIndex current() { return CURRENT.get(); }

    public static BlockSpriteIndex publish(List<TextureAtlasSprite> sprites) {
        var index = new BlockSpriteIndex();
        for (var sprite:sprites) {
            String name=sprite.contents().name().getPath();
            if (Geometry.material(0,name,0)!=0)
                index.add(sprite.getU0(),sprite.getV0(),sprite.getU1(),sprite.getV1(),name);
        }
        CURRENT.set(index);
        return index;
    }
    public void retire() { CURRENT.compareAndSet(this,EMPTY); }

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
