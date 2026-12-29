package dev.voxlumen;

import java.nio.ByteBuffer;

/** Four interleaved sets of directions share one world-space cloud map. */
final class CloudHistory {
    private static final int SUN=Frame.SUN_OFFSET, MODE=10*16, ORIGIN=Frame.VIEW_BYTES-64;
    static final int SIDE=ORIGIN+40;
    private static final int MAX_SIDE=1344; // High quality at 150% of the 896-texel cap.
    private final float[] current=new float[25];
    private final float[][] last=new float[4][current.length];
    private boolean ready,wasLit,focused;
    private final float[] projection=new float[11]; // Camera basis and both half-angle tangents.

    // Retain the small-viewport budget and add at most one quality step as
    // output height rises. Changing reconstruction scale must not resize the sky.
    static int side(int outputHeight,int quality,int percent) {
        int extra=Math.clamp((outputHeight-720)*(quality+2)/16,0,192);
        int target=320+192*quality+extra;
        // An 8x8 workgroup must also fit when updating just one of four phases.
        return Math.ceilDiv(target*percent,16*100)*16;
    }

    static int hemispheres(ByteBuffer scene) {
        float y=scene.getFloat(ORIGIN+8),bottom=scene.getFloat(ORIGIN+16);
        float ceiling=scene.getFloat(Frame.HIGH_CLOUD+12)>0
                ? scene.getFloat(Frame.HIGH_CLOUD+16)+scene.getFloat(Frame.HIGH_CLOUD+20)
                : bottom+scene.getFloat(ORIGIN+20);
        return y>bottom && y<ceiling ? 2 : 1;
    }

    // Fit the actual number of maps before upload so compute dispatch, cloud
    // lookup and the air grid all agree even on a small storage-buffer range.
    static int fit(ByteBuffer scene,int budget) {
        int side=(int)scene.getFloat(SIDE);
        if(side==0)return 0;
        if(side<0 || side>MAX_SIDE || side%16!=0) throw new IllegalStateException("Invalid cloud map side");
        int count=hemispheres(scene);
        if(8*count*side*side>budget) {
            side=(int)Math.sqrt(budget/(8*count)) & ~15;
            scene.putFloat(SIDE,side);
        }
        return count*side*side;
    }

    // Zoom magnifies only the camera cone. Leave both hemispheres and
    // the air grid intact and use spare storage for at most half a hemisphere.
    static int focusPixels(ByteBuffer scene) {
        float tanX=scene.getFloat(12),tanY=scene.getFloat(28);
        if(tanX<=0 || tanY<=0 || tanY>=.625f || tanX>=1.25f)return 0;
        return focusCapacity(scene);
    }

    static int focusCapacity(ByteBuffer scene) {
        int side=(int)scene.getFloat(SIDE);
        if(side==0)return 0;
        int height=side/2;
        int w=scene.getInt(Frame.DIMENSIONS+8), h=scene.getInt(Frame.DIMENSIONS+12);
        if(w<=0 || h<=0)return 0;
        int width=Math.min(side,8*Math.ceilDiv(height*w,8*h));
        return width*height;
    }

    // In contrast to the world-space map, a change of direction or FOV
    // invalidates every projected ray. Never interleave old camera positions.
    int focusUpdate(ByteBuffer scene,int stride) {
        int side=(int)scene.getFloat(SIDE);
        int extra=scene.getInt(Volumetrics.GRID+12)-Volumetrics.SKY_PIXELS-hemispheres(scene)*side*side;
        if(side==0 || extra<=0) { focused=false; return 0; }
        boolean changed=!focused || stride>0;
        focused=true;
        for(int i=0;i<projection.length;i++) {
            float v=scene.getFloat(i*4);
            changed|=projection[i]!=v;
            projection[i]=v;
        }
        return changed ? extra/(side/2) : 0;
    }

    // The shader uses the frame number modulo four to select the same texels.
    // Compare every retained set with the current view to bound cumulative drift.
    int stride(ByteBuffer scene,boolean reset) {
        int side=(int)scene.getFloat(SIDE);
        if(side==0) { ready=false; return 0; }
        // Illumination is baked into cloud texels. Refresh all directions during
        // a return stroke and once after it, even with speed set to zero.
        boolean lit=false;
        for(int i=0;i<scene.getInt(Lightning.COUNT);i++)
            lit|=scene.getFloat(Weather.END+i*Lightning.STRIDE+12)>0;
        for(int i=0;i<4;i++) current[i]=scene.getFloat(SUN+i*4);
        for(int i=0;i<12;i++) current[i+4]=scene.getFloat(ORIGIN+i*4);
        current[16]=scene.getFloat(Frame.WEATHER_OFFSET+4);
        for(int i=0;i<8;i++) current[17+i]=scene.getFloat(Frame.HIGH_CLOUD+4*i);
        int phase=scene.getInt(MODE)&3;
        boolean full=reset || !ready || lit || wasLit;
        wasLit=lit;
        for(int i=0;i<4 && !full;i++) {
            if(i!=phase && !compatible(last[i])) full=true;
        }
        if(full) {
            for(var set:last) System.arraycopy(current,0,set,0,current.length);
            ready=true;
            return 1;
        }
        if(java.util.Arrays.equals(current,last[phase])) return 0;
        System.arraycopy(current,0,last[phase],0,current.length);
        return 2;
    }

    private static float drift(float delta,int period) {
        return delta-period*Math.round(delta/period);
    }

    private static boolean crossed(float y,float oldY,float base,float depth) {
        return (y>base)!=(oldY>base) || (y<base+depth)!=(oldY<base+depth);
    }

    private boolean compatible(float[] prev) {
        // Never retain a texel across a change in hemisphere or layer layout.
        for(int i=7;i<current.length;i++) if((i<17 || i>=19) && current[i]!=prev[i]) return false;
        if(crossed(current[6],prev[6],current[8],current[9]))return false;
        if(current[3]!=prev[3] || (current[1]>-.155f)!=(prev[1]>-.155f)) return false;
        for(int i=0;i<3;i++) if(Math.abs(current[i]-prev[i])>.0005f) return false;
        // The two wind fields wrap independently. Small vertical movements can
        // retain the other phases, but extra resolution needs a tighter bound.
        float dx=drift(current[4]-prev[4],256), dz=drift(current[5]-prev[5],256);
        float dy=current[6]-prev[6], lowY=1.95f*dy/current[9];
        float scale=Math.max(1,current[14]/896);
        float limit=current[13]>4 ? .00125f : .0018f;
        if((dx*dx+dz*dz+lowY*lowY)*scale>limit*limit)return false;
        if(current[20]<=0)return true;
        if(crossed(current[6],prev[6],current[21],current[22]))return false;
        float ux=drift(current[17]-prev[17],64), uz=drift(current[18]-prev[18],64);
        float highY=dy/Math.max(1,current[22]);
        return (ux*ux+uz*uz+highY*highY)*scale<=.0009f*.0009f;
    }
}
