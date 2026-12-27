package dev.voxlumen;

import java.nio.ByteBuffer;

/** Four interleaved sets of directions share one world-space cloud map. */
final class CloudHistory {
    private static final int SUN=Frame.SUN_OFFSET, MODE=10*16, ORIGIN=Frame.VIEW_BYTES-64;
    private final float[] current=new float[25];
    private final float[][] last=new float[4][current.length];
    private boolean ready,wasLit;

    // The shader uses the frame number modulo four to select the same texels.
    // Compare every retained set with the current view to bound cumulative drift.
    int stride(ByteBuffer scene,boolean reset) {
        int side=(int)scene.getFloat(ORIGIN+40);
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

    private boolean compatible(float[] prev) {
        // Keep weather, altitude, layer parameters and quality identical.
        for(int i=6;i<current.length;i++) if((i<17 || i>=19) && current[i]!=prev[i]) return false;
        if(current[3]!=prev[3] || (current[1]>-.155f)!=(prev[1]>-.155f)) return false;
        for(int i=0;i<3;i++) if(Math.abs(current[i]-prev[i])>.0005f) return false;
        // Limit wind + camera displacement in noise lattice units.
        float dx=current[4]-prev[4], dz=current[5]-prev[5];
        float limit=current[13]>4 ? .00125f : .0018f;
        float ux=current[17]-prev[17], uz=current[18]-prev[18];
        return dx*dx+dz*dz<=limit*limit && ux*ux+uz*uz<=.0009f*.0009f;
    }
}
