package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Project the bright parts of the sprite onto each attached face during section meshing. */
final class LichenLights {
    private record Spot(float u,float v,float weight,float r,float g,float b) {}
    private final List<Spot> spots=new ArrayList<>();
    private final float u0,v0,u1,v1;

    LichenLights(ByteBuffer rgba,int width,int height,int w,int h,float u0,float v0,float u1,float v1) {
        this.u0=u0; this.v0=v0; this.u1=u1; this.v1=v1;
        // One centroid per quarter-face in each axis keeps all six vanilla
        // tips distinct. A higher resolution pack adds no extra shadow rays.
        float[][] bins=new float[16][6];
        float total=0;
        for(int y=0;y<height;y++)for(int x=0;x<width;x++) {
            int i=4*(y*width+x);
            float a=(rgba.get(i+3)&255)/255f;
            if(a<.28f)continue;
            float r=linear(rgba.get(i)),g=linear(rgba.get(i+1)),b=linear(rgba.get(i+2));
            // Match the integrated material in radiance.glsl before mip filtering.
            float t=Math.clamp((.2126f*r+.7152f*g+.0722f*b-.31f)/.13f,0f,1f);
            float weight=a*Math.max(t*t*(3-2*t),Math.clamp(3*r+2.65f*g-5.45f*b,0f,1f));
            if(weight==0)continue;
            float u=(x%w+.5f)/w,v=(y%h+.5f)/h;
            var cell=bins[(int)(v*4)*4+(int)(u*4)];
            cell[0]+=weight*u; cell[1]+=weight*v; cell[2]+=weight;
            cell[3]+=weight*r; cell[4]+=weight*g; cell[5]+=weight*b;
            total+=weight;
        }
        for(var cell:bins) {
            float weight=cell[2];
            if(weight==0)continue;
            float peak=Math.max(cell[3],Math.max(cell[4],cell[5]));
            spots.add(new Spot(u0+(u1-u0)*(cell[0]/weight),v0+(v1-v0)*(cell[1]/weight),
                    weight/total,cell[3]/peak,cell[4]/peak,cell[5]/peak));
        }
    }

    private static float linear(byte value) {
        float c=(value&255)/255f;
        return c*c;
    }

    private static float coordinate(Geometry.Layer layer,int m,int axis,float s,float t) {
        float p=layer.coordinate(m,0,axis);
        float x=p+s*(layer.coordinate(m,1,axis)-p)+t*(layer.coordinate(m,3,axis)-p);
        // Place a flat emitter half a texel off its support. Coplanar
        // receivers would otherwise see the tips at zero incident cosine.
        return Math.clamp(x,1f/32,31f/32);
    }

    boolean project(BlockLights.Emitter light,Geometry.Layer layer,int m,int key) {
        float u=layer.uv(m,0,0),v=layer.uv(m,0,1);
        float midU=.5f*(u+layer.uv(m,2,0)),midV=.5f*(v+layer.uv(m,2,1));
        if(midU<u0 || midU>=u1 || midV<v0 || midV>=v1)return false;
        float du=layer.uv(m,1,0)-u,dv=layer.uv(m,1,1)-v;
        float eu=layer.uv(m,3,0)-u,ev=layer.uv(m,3,1)-v;
        float det=du*ev-dv*eu;
        if(Math.abs(det)<1e-12f)return false;
        for(int axis=0;axis<3;axis++) {
            float plane=layer.coordinate(m,0,axis);
            if(plane!=layer.coordinate(m,1,axis) || plane!=layer.coordinate(m,2,axis) ||
                    plane!=layer.coordinate(m,3,axis))continue;
            // The model contains a front and a back for the same patch.
            int side=1<<(2*axis+(plane>.5f?1:0));
            if((light.mask&side)!=0)return true;
            light.mask|=side;
            if(light.tips==null)light.tips=new ArrayList<>(spots.size());
            float power=light.level*light.level*.026f*BlockLights.LICHEN_COVERAGE;
            for(var spot:spots) {
                float s=((spot.u-u)*ev-(spot.v-v)*eu)/det;
                float t=((spot.v-v)*du-(spot.u-u)*dv)/det;
                if(s<0 || s>1 || t<0 || t>1)continue;
                light.tips.add(new Geometry.Light((key&15)+coordinate(layer,m,0,s,t),
                        ((key>>4)&15)+coordinate(layer,m,1,s,t),(key>>8)+coordinate(layer,m,2,s,t),
                        power*spot.weight,spot.r,spot.g,spot.b,0));
            }
            return true;
        }
        return false;
    }
}
