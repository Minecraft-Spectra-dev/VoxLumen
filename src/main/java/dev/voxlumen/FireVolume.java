package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.*;
import static dev.voxlumen.Geometry.*;

/** Non-opaque intersection bounds. The tracer integrates a 3-D density field
 * inside them and never shades the triangles themselves. */
record FireVolume(float x,float y,float z,float rx,float ry,float rz,int flags) {
    private static final int[][] CORNERS={{0,4,6,2},{5,1,3,7},{0,1,5,4},{6,7,3,2},{1,0,2,3},{4,5,7,6}};
    static final int FACES=CORNERS.length;

    void write(ByteBuffer dst) {
        // Items carry a half-axis instead of upright extents. Enclose the
        // tilted flame in its camera-relative box even when looking down.
        boolean tilted=(flags&FIRE_KIND)==ITEM_TORCH;
        float r=tilted?.63f*(float)Math.sqrt(rx*rx+ry*ry+rz*rz):0;
        for(var face:CORNERS)for(int k=0;k<4;k++) {
            int v=face[k];
            dst.putFloat(x+((v&1)==0?-1:1)*(Math.abs(rx)+r))
               .putFloat(y+((v&2)==0?-1:1)*(Math.abs(ry)+r))
               .putFloat(z+((v&4)==0?-1:1)*(Math.abs(rz)+r));
            // Both triangles use 0/2 for vertex A and 1/3 for vertex B.
            // Reuse their otherwise unused UV and tint slots, with no new buffers.
            if((k&1)==0)dst.putFloat(x).putFloat(y).putFloat(z);
            else dst.putFloat(rx).putFloat(ry).putFloat(rz);
            dst.putInt(flags|CUTOUT|FIRE_VOLUME);
        }
    }

    record Mesh(Layer solid,Layer cutout,Layer translucent,List<FireVolume> fires) {}
    static Mesh collect(Layer solid,Layer cutout,Layer translucent) {
        var volumes=new ArrayList<FireVolume>();
        var fires=new LinkedHashMap<Integer,Bounds>();
        solid=extract(solid,volumes,fires);
        cutout=extract(cutout,volumes,fires);
        translucent=extract(translucent,volumes,fires);
        for(var entry:fires.entrySet()) volumes.add(entry.getValue().volume(entry.getKey()));
        return new Mesh(solid,cutout,translucent,List.copyOf(volumes));
    }
    // Collapse all crossed, mirrored and sloping sheets of the same block.
    // A wall fire still hugs its support, and a campfire keeps its logs.
    private static final class Bounds {
        final int flags;
        float x0=1,y0=1,z0=1,x1,y1,z1;
        Bounds(int flags) {this.flags=flags;}
        void include(Layer layer,int model) {
            for(int k=0;k<4;k++) {
                float x=layer.coordinate(model,k,0),y=layer.coordinate(model,k,1),z=layer.coordinate(model,k,2);
                x0=Math.min(x0,x); y0=Math.min(y0,y); z0=Math.min(z0,z);
                x1=Math.max(x1,x); y1=Math.max(y1,y); z1=Math.max(z1,z);
            }
        }
        FireVolume volume(int pos) {
            float rx=Math.clamp((x1-x0)*.5f,.16f,.5f),rz=Math.clamp((z1-z0)*.5f,.16f,.5f);
            float ry=Math.clamp((y1-y0)*.5f,.16f,.75f);
            float x=channel(pos)+Math.clamp((x0+x1)*.5f,rx,1-rx);
            float z=channel(pos>>>16)+Math.clamp((z0+z1)*.5f,rz,1-rz);
            return new FireVolume(x,channel(pos>>>8)+Math.max(ry,(y0+y1)*.5f),z,rx,ry,rz,flags);
        }
    }
    private static Layer extract(Layer layer,List<FireVolume> volumes,Map<Integer,Bounds> fires) {
        if(layer==null)return null;
        if(layer instanceof JoinedLayer joined) {
            var base=extract(joined.base(),volumes,fires);
            return base==joined.base()?layer:new JoinedLayer(base,joined.quads(),joined.tints());
        }
        boolean present=false;
        for(int m:layer.materials()) {
            int kind=m&FIRE_KIND;
            if(kind==TORCH || kind==CANDLE || kind==FLAME) { present=true; break; }
        }
        if(!present)return layer;
        int[] faces=layer.faces(),kept=null;
        int count=0;
        for(int i=0;i<faces.length;i+=3) {
            int pos=faces[i],model=faces[i+2];
            int material=instanceMaterial(layer.materials()[model],pos);
            int kind=material&FIRE_KIND;
            if(kind==FLAME) {
                fires.computeIfAbsent(pos,k->new Bounds(material)).include(layer,model);
                if(kept==null) { kept=faces.clone();count=i; }
                continue;
            }
            if(kept!=null) { System.arraycopy(faces,i,kept,count,3);count+=3; }
            if(kind!=TORCH && kind!=CANDLE)continue;
            // Projected area of the upward 2x2 texel cap, including tilted
            // wall torches and each candle in a multi-candle model.
            float ax=layer.coordinate(model,0,0),az=layer.coordinate(model,0,2);
            float bx=layer.coordinate(model,1,0),bz=layer.coordinate(model,1,2);
            float cx=layer.coordinate(model,2,0),cz=layer.coordinate(model,2,2);
            float area=(bz-az)*(cx-ax)-(bx-ax)*(cz-az);
            if(area<.013f || area>.017f)continue;
            float x=channel(pos)+(ax+cx)*.5f,z=channel(pos>>>16)+(az+cz)*.5f;
            float y=channel(pos>>>8)+(layer.coordinate(model,0,1)+layer.coordinate(model,2,1))*.5f;
            boolean candle=kind==CANDLE;
            float r=candle?.055f:.112f,h=candle?.082f:.18f;
            volumes.add(new FireVolume(x,y+h+(candle?.04f:-.014f),z,r,h,r,(material&~FIRE_KIND)|WICK));
        }
        if(kept==null)return layer;
        int[] compact=Arrays.copyOf(kept,count);
        if(layer instanceof ModelQuads m)return new ModelQuads(compact,m.models(),m.materials());
        var p=(PackedQuads)layer;
        return new PackedQuads(compact,p.corners(),p.materials());
    }
}
