package dev.voxlumen;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Rain-exposed surface heights for loaded terrain, independent of the particle cylinder. */
public final class PuddleMap {
    public interface Source { PuddleMap vl$puddles(); }
    static final int MAX_RADIUS=32, SIDE=2*MAX_RADIUS+1, AREA=SIDE*SIDE;
    static final int MAX_BYTES=AREA*256*Short.BYTES;
    static final short DRY=Short.MIN_VALUE;
    static final int META=Frame.MATERIALS-8;
    private static final short[] EMPTY=new short[256];
    static { Arrays.fill(EMPTY,DRY); }

    // Replace whole tiles so an extracted camera never references a live chunk
    // or observes edits made while the following frame is being collected.
    private record Tile(int x,int z,long[] roof,short[] surface) {}
    private final Tile[] cache=new Tile[AREA];
    private final BlockPos.MutableBlockPos cursor=new BlockPos.MutableBlockPos();

    static final class Snapshot {
        final short[][] tiles=new short[AREA][];
        int radius;

        void append(ByteBuffer out) {
            int first=(out.position()-Frame.HEADER)/16;
            out.putInt(META,radius).putInt(META+4,first);
            int side=2*radius+1;
            var dst=out.asShortBuffer();
            for(int i=0;i<side*side;i++)dst.put(tiles[i]==null ? EMPTY : tiles[i]);
            out.position(out.position()+dst.position()*Short.BYTES);
        }
    }
    private static int slot(int x,int z) {
        return Math.floorMod(z,SIDE)*SIDE+Math.floorMod(x,SIDE);
    }
    // Biome interpolation at a chunk edge can depend on the next chunk.
    public void invalidate(int x,int z) {
        for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++) {
            int i=slot(x+dx,z+dz);
            Tile tile=cache[i];
            if(tile!=null && tile.x==x+dx && tile.z==z+dz)cache[i]=null;
        }
    }
    private Tile sample(ClientLevel level,Heightmap height,int x,int z) {
        short[] surface=null;
        for(int i=0;i<256;i++) {
            int u=i&15,v=i>>4;
            int y=height.getFirstAvailable(u,v);
            if(y<=level.getMinY() || level.getPrecipitationAt(cursor.set(x*16+u,y,z*16+v))!=Biome.Precipitation.RAIN)
                continue;
            if(surface==null)surface=EMPTY.clone();
            surface[i]=(short)y;
        }
        return new Tile(x,z,height.getRawData().clone(),surface);
    }

    void capture(Snapshot out,ClientLevel level,int cx,int cz,int radius) {
        // Warm the closest rings first. Only a height change or a new biome
        // packet requires another set of per-block precipitation queries.
        int side=2*radius+1,remaining=16;
        boolean wet=false;
        var source=level.getChunkSource();
        for(int ring=0;ring<=radius;ring++)for(int dz=-ring;dz<=ring;dz++) {
            int step=Math.abs(dz)==ring?1:2*ring;
            for(int dx=-ring;dx<=ring;dx+=step) {
                int index=(dz+radius)*side+dx+radius;
                out.tiles[index]=null;
                int x=cx+dx,z=cz+dz;
                var chunk=source.getChunkNow(x,z);
                if(chunk==null || !chunk.hasPrimedHeightmap(Heightmap.Types.MOTION_BLOCKING))continue;
                var height=chunk.getHeightmap(Heightmap.Types.MOTION_BLOCKING);
                int i=slot(x,z);
                Tile tile=cache[i];
                if(tile==null || tile.x!=x || tile.z!=z || !Arrays.equals(tile.roof,height.getRawData())) {
                    if(remaining==0)continue;
                    remaining--;
                    cache[i]=tile=sample(level,height,x,z);
                }
                out.tiles[index]=tile.surface;
                wet|=tile.surface!=null;
            }
        }
        out.radius=wet?radius:0;
    }
}
