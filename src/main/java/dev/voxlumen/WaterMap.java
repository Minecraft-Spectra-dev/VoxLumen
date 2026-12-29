package dev.voxlumen;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import net.minecraft.core.SectionPos;
import static dev.voxlumen.WaterContacts.DRY;

/**
 * A moving window of actual liquid faces. Rebuilt from resident section meshes only when
 * the window moves or the section set changes. No world reads on the render thread.
 */
final class WaterMap {
    static final int SIDE=32, AREA=SIDE*SIDE, LAYERS=2;
    static final float STEP=.43f;
    private static final int PAD=7, STRIDE=SIDE+PAD*2, PLANE=STRIDE*STRIDE;
    private final float[] heights=new float[PLANE*LAYERS];
    private final boolean[] frozen=new boolean[PLANE*LAYERS];
    private final int[] distance=new int[PLANE*LAYERS];
    private float[] current=new float[AREA*LAYERS], old=new float[AREA*LAYERS];
    private final float[] links=new float[AREA*LAYERS];
    // Reference the same section tiles as Scene, without a second set of columns.
    private final Long2ObjectOpenHashMap<Tile> tiles=new Long2ObjectOpenHashMap<>();
    private double eyeY;
    int x,z,moveX,moveZ,layers;
    private int band,revision;
    private boolean dirty=true;

    WaterMap(){Arrays.fill(current,DRY);}

    // A top face may also be submitted backwards by the liquid renderer. Identical
    // heights collapse during insertion. Side faces and the bottom lip are excluded.
    record Tile(float[] tops,BitSet frozen) {
        Tile(float[] tops){this(tops,null);}
        static Tile read(Geometry.Layer layer) {
            if (layer==null) return null;
            int[] mat=layer.materials(), faces=layer.faces();
            float[] out=null;
            BitSet covers=null;
            int count=0;
            for (int i=0;i<faces.length;i+=3) {
                int model=faces[i+2];
                if ((mat[model]&Geometry.WATER)==0) continue;
                if (out==null) out=new float[Math.min(3*layer.count(),768)];
                float minX=100,minZ=100,maxX=-100,maxZ=-100,y=0;
                for(int k=0;k<4;k++){
                    float x=layer.coordinate(model,k,0),z=layer.coordinate(model,k,2);
                    y+=layer.coordinate(model,k,1)*.25f;
                    minX=Math.min(minX,x);maxX=Math.max(maxX,x);
                    minZ=Math.min(minZ,z);maxZ=Math.max(maxZ,z);
                }
                if (maxX-minX<.5f || maxZ-minZ<.5f || y<.012f) continue;
                if(count==out.length) out=Arrays.copyOf(out,out.length*2);
                int p=faces[i];
                if((p&WaterBoundary.JOIN)!=0){
                    if(covers==null)covers=new BitSet();
                    covers.set(count/3);
                    y=1;
                }
                out[count++]=Geometry.channel(p)+(minX+maxX)*.5f;
                out[count++]=Geometry.channel(p>>>8)+y;
                out[count++]=Geometry.channel(p>>>16)+(minZ+maxZ)*.5f;
            }
            return out==null ? null : new Tile(Arrays.copyOf(out,count),covers);
        }
    }

    void invalidate(){dirty=true;}
    boolean present(){return !tiles.isEmpty();}
    int revision(){return revision;}
    Tile insert(long node,Geometry.Layer layer) {
        Tile tile=Tile.read(layer);
        insertTile(node,tile);
        return tile;
    }
    void insertTile(long node,Tile tile) {
        if(tile==null)remove(node);
        else if(tiles.put(node,tile)!=tile)changed(node);
    }
    void remove(long node){if(tiles.remove(node)!=null)changed(node);}
    private void changed(long node){
        revision++;
        int sx=SectionPos.x(node)*16, sz=SectionPos.z(node)*16;
        if(sx+16>x-PAD && sx<x+SIDE+PAD && sz+16>z-PAD && sz<z+SIDE+PAD)dirty=true;
    }

    // World page (tx,tz) spans eight blocks per axis, wholly within a
    // section in X/Z. A rounded waterline can straddle a section seam in Y.
    boolean page(int tx,int tz,int y,float[] tops) {
        Arrays.fill(tops,0,64,DRY);
        int x0=(tx&1)*8,z0=(tz&1)*8;
        long wet=0,sealed=0;
        for(int sy=(y-1)>>4;sy<=y>>4;sy++) {
            Tile tile=tiles.get(SectionPos.asLong(tx>>1,sy,tz>>1));
            if(tile==null)continue;
            float[] faces=tile.tops;
            for(int i=0;i<faces.length;i+=3) {
                float top=(sy<<4)+faces[i+1];
                if(Math.round(top)!=y)continue;
                int u=(int)Math.floor(faces[i])-x0,v=(int)Math.floor(faces[i+2])-z0;
                if(u<0 || v<0 || u>=8 || v>=8)continue;
                int k=v*8+u;
                long bit=1L<<k;
                // A reversed duplicate of a capped face must not reopen the ice.
                if(tile.frozen!=null && tile.frozen.get(i/3)) {
                    sealed|=bit;
                    tops[k]=DRY;
                } else if((sealed&bit)==0 && Math.abs(top-y)<Math.abs(tops[k]-y)) {
                    wet|=bit;
                    tops[k]=top;
                }
            }
        }
        return (wet&~sealed)!=0;
    }
    boolean begin(double cameraX,double cameraY,double cameraZ) {
        int cx=((int)Math.floor(cameraX+2)&~3)-SIDE/2,cz=((int)Math.floor(cameraZ+2)&~3)-SIDE/2;
        int vertical=(int)Math.floor(cameraY/8);
        if (!dirty && cx==x && cz==z && vertical==band) return false;
        dirty=false;
        moveX=cx-x;moveZ=cz-z;
        x=cx;z=cz;eyeY=cameraY;band=vertical;
        Arrays.fill(heights,DRY);
        Arrays.fill(frozen,false);
        return true;
    }

    void add(Tile tile,int sx,int sy,int sz) {
        if (tile==null || sx+16<=x-PAD || sx>=x+SIDE+PAD || sz+16<=z-PAD || sz>=z+SIDE+PAD) return;
        float[] faces=tile.tops;
        for (int i=0;i<faces.length;i+=3) {
            int u=sx-x+PAD+(int)Math.floor(faces[i]);
            int v=sz-z+PAD+(int)Math.floor(faces[i+2]);
            if (u>=0 && v>=0 && u<STRIDE && v<STRIDE)
                insert(u+v*STRIDE,sy+faces[i+1],tile.frozen!=null && tile.frozen.get(i/3));
        }
    }
    private void insert(int idx,float top,boolean capped) {
        for(int j=0;j<LAYERS;j++,idx+=PLANE) {
            float a=heights[idx];
            if (Math.abs(a-top)<.04f) {frozen[idx]|=capped;return;}
            if (a==DRY || Math.abs(top-eyeY)<Math.abs(a-eyeY) ||
                    Math.abs(top-eyeY)==Math.abs(a-eyeY) && top>a) {
                heights[idx]=top;
                boolean wasFrozen=frozen[idx];
                frozen[idx]=capped;capped=wasFrozen;
                if(a==DRY)return;
                top=a;
            }
        }
    }
    private int near(int cell,float h) {
        if(Math.abs(heights[cell]-h)<STEP)return frozen[cell]?0:distance[cell];
        if(Math.abs(heights[cell+PLANE]-h)<STEP)return frozen[cell+PLANE]?0:distance[cell+PLANE];
        return 0;
    }
    // Distance to the closest dry edge sets wind fetch. Samples outside the simulation
    // window keep deep open water from acquiring a square, camera-following border.
    void finish(){
        Arrays.fill(distance,PAD);
        for(int dir:new int[]{1,-1}) {
            for(int v=1;v<STRIDE-1;v++)for(int u=1;u<STRIDE-1;u++){
                int p=dir>0?v*STRIDE+u:PLANE-1-v*STRIDE-u;
                for(int i=p;i<PLANE*LAYERS;i+=PLANE){
                    float h=heights[i];if (h==DRY)continue;
                    distance[i]=Math.min(distance[i],1+Math.min(near(p-dir,h),near(p-dir*STRIDE,h)));
                }
            }
        }
        float[] swap=current;current=old;old=swap;
        layers=0;
        for(int v=0;v<SIDE;v++)for(int u=0;u<SIDE;u++)for(int j=0;j<LAYERS;j++) {
            int a=(v+PAD)*STRIDE+u+PAD+j*PLANE,i=v*SIDE+u+j*AREA;
            float h=current[i]=heights[a];
            if (h==DRY){links[i]=0;continue;}
            layers=Math.max(layers,j+1);
            // Keep a lighting column under ice but don't expose it to wind or moving bodies.
            if(frozen[a]){links[i]=-1;continue;}
            int ox=u+moveX,oz=v+moveZ,source=0;
            if(ox>=0&&ox<SIDE&&oz>=0&&oz<SIDE){
                int before=oz*SIDE+ox;
                for(int k=0;k<LAYERS;k++)if(Math.abs(old[before+k*AREA]-h)<STEP){source=k+1;break;}
            }
            links[i]=source*2f+Math.min(1f,(distance[a]-.7f)/(PAD-1));
        }
    }
    int slot(int cell,float y){
        for (int k=0;k<layers;k++)if(links[cell+k*AREA]>=0 && Math.abs(current[cell+k*AREA]-y)<STEP)return k;
        return -1;
    }
    float height(int cell,int slot){return current[cell+AREA*slot];}
    float fetch(int cell,int slot){return links[cell+AREA*slot]%2;}
    float surfaceAbove(double wx,double wy,double wz) {
        int u=(int)Math.floor(wx)-x,v=(int)Math.floor(wz)-z;
        if(u<0||v<0||u>=SIDE||v>=SIDE)return DRY;
        float y=Float.POSITIVE_INFINITY;
        for(int k=0;k<layers;k++){
            float h=height(v*SIDE+u,k);
            if(h>=wy-.12 && h<y)y=h;
        }
        return Float.isFinite(y)?y:DRY;
    }
    void write(ByteBuffer dst) {
        for(int k=0;k<AREA;k++)
            dst.putFloat(current[k]).putFloat(current[k+AREA]).putFloat(links[k]).putFloat(links[k+AREA]);
    }
}
