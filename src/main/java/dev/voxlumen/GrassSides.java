package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.*;
import static dev.voxlumen.Geometry.*;

/**
 * Co-planar grass sides must have one intersection. Keep the base in its original BLAS
 * group and store the matching overlay attributes after the last indexed vertex. This
 * uses the same upload bytes as two quads, but intersection order no longer selects color.
 */
final class GrassSides {
    private record Face(Layer layer,int number,int global,int corners) {}
    private record Pair(int base,Face mask,int order) {}
    private final BitSet hidden;
    private final Pair[] pairs;
    final int opaque, count;

    private GrassSides(BitSet hidden,Pair[] pairs,int solid,int total) {
        this.hidden=hidden;
        this.pairs=pairs;
        opaque=solid-hidden.get(0,solid).cardinality();
        count=total-pairs.length;
    }
    static GrassSides pair(Layer solid,Layer cutout,Layer translucent) {
        if (!hasOverlay(solid) && !hasOverlay(cutout) && !hasOverlay(translucent)) return null;
        Layer[] layers={solid,cutout,translucent};
        var overlays=new HashMap<Integer,Face>();
        var pairs=new ArrayList<Pair>();
        var hidden=new BitSet();
        int total=0;
        // Layer and insertion order vary between vanilla and Fabric Indigo.
        for(int pass=0;pass<2;pass++) {
            int first=0;
            for(var layer:layers) {
                if(layer==null) continue;
                var faces=layer.faces();
                int flag=pass==0 ? GRASS_OVERLAY:GRASS_BASE;
                for(int i=0;i<faces.length/3;i++) {
                    int model=faces[3*i+2];
                    if((layer.materials()[model]&flag)==0) continue;
                    int corners=Geometry.corners(layer,model);
                    int plane=Geometry.plane(corners);
                    if(plane<0 || plane==2 || plane==3) continue;
                    int key=((faces[3*i]&0xffffff)<<3)|plane;
                    if(pass==0) {
                        overlays.put(key,new Face(layer,i,first+i,corners));
                    } else {
                        var mask=overlays.remove(key);
                        if(mask==null) continue;
                        int order=permutation(corners,mask.corners);
                        if(order<0) continue;
                        hidden.set(mask.global);
                        pairs.add(new Pair(first+i,mask,order));
                    }
                }
                first+=layer.count();
            }
            total=first;
        }
        if(pairs.isEmpty()) return null;
        // Compact indices once on the chunk worker. The render thread only walks the plan.
        int removed=0,next=hidden.nextSetBit(0);
        for(int i=0;i<pairs.size();i++) {
            var p=pairs.get(i);
            while(next>=0 && next<p.base) {removed++;next=hidden.nextSetBit(next+1);}
            pairs.set(i,new Pair(p.base-removed,p.mask,p.order));
        }
        return new GrassSides(hidden,pairs.toArray(Pair[]::new),solid==null?0:solid.count(),total);
    }
    private static boolean hasOverlay(Layer layer) {
        if(layer!=null) for(int m:layer.materials()) if((m&GRASS_OVERLAY)!=0) return true;
        return false;
    }
    private static int permutation(int base,int overlay) {
        int order=0;
        for(int k=0;k<4;k++) {
            int xyz=(base>>>(3*k))&7;
            int other=0;
            while(other<4 && ((overlay>>>(3*other))&7)!=xyz) other++;
            if(other==4)return -1;
            order|=other<<(k*2);
        }
        return order;
    }
    private int visible(ByteBuffer dst,Layer layer,int first) {
        if(layer==null) return first;
        for(int i=0;i<layer.count();i++)
            if(!hidden.get(first+i)) layer.writeQuad(dst,i,IDENTITY);
        return first+layer.count();
    }
    void writeVisible(ByteBuffer dst,Layer solid,Layer cutout,Layer translucent) {
        int start=dst.position();
        int next=visible(dst,solid,0);
        next=visible(dst,cutout,next);
        visible(dst,translucent,next);
        if(dst.position()-start!=count*QUAD) throw new IllegalStateException("Grass overlay index drift");
    }
    void writeMasks(ByteBuffer dst,int start,int indexed) {
        for(int n=0;n<pairs.length;n++) {
            var p=pairs[n];
            int addr=start+p.base*QUAD+24;
            // The upper 24 bits identify the unindexed quad. It always uses the blocks atlas.
            int tag=(dst.getInt(addr)&0xff)|GRASS_BASE|GRASS_OVERLAY|((indexed+n)<<8);
            for(int k=0;k<4;k++) dst.putInt(addr+k*STRIDE,tag);
            p.mask.layer.writeQuad(dst,p.mask.number,p.order);
        }
    }
}
