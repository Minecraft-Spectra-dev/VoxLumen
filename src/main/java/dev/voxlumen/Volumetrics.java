package dev.voxlumen;

import java.nio.ByteBuffer;

/** The air grid follows both cloud hemispheres and the sky view table in binding 9. Each cell is RGBA16F. */
final class Volumetrics {
    private Volumetrics() {}
    static final int AIR=Frame.VOLUME_OFFSET, LIGHT=AIR+16, GRID=LIGHT+16;
    static final int SKY_WIDTH=128, SKY_HEIGHT=80;
    static final int CLOUD_PIXELS=2*Kernels.MAX_SKY*Kernels.MAX_SKY+SKY_WIDTH*SKY_HEIGHT;

    static void write(ByteBuffer out,Config.Volumes v) {
        float gain=v.enabled()?.01f:0;
        float direction=out.getFloat(Frame.SUN_OFFSET+4)>=0?v.sun():v.moon();
        out.putFloat(gain*v.density()).putFloat(v.distance()).putFloat(.01f*v.anisotropy()).putFloat(.01f*v.cloudShadows());
        out.putFloat(gain*direction).putFloat(gain*v.local()).putFloat(gain*v.lightning()).putFloat(gain*v.water());
        int layers=switch(v.quality()) {case 0 -> 12; case 1 -> 24; default -> 40;};
        out.putInt(0).putInt(0).putInt(layers).putInt(CLOUD_PIXELS);
    }

    // Called after the emitters and bolts are known, before uploading the frame.
    static void plan(ByteBuffer view,int maxStorage) {
        view.putLong(GRID,0);
        int layers=view.getInt(GRID+8);
        if(view.getFloat(AIR)<=0 || layers<=0)return;
        boolean sky=view.getFloat(Frame.SKY_OFFSET+12)>.5f && view.getFloat(Frame.SUN_OFFSET+12)>0
                && view.getFloat(LIGHT)>0 && Math.abs(view.getFloat(Frame.SUN_OFFSET+4))>0;
        boolean local=view.getFloat(LIGHT+4)>0 && view.getFloat(Frame.VIEW_BYTES-4)>0;
        boolean flash=false;
        if(view.getFloat(LIGHT+8)>0)for(int i=0;i<view.getInt(Lightning.COUNT);i++)
            if(view.getFloat(Weather.END+i*Lightning.STRIDE+12)>0) {flash=true;break;}
        if(!sky && !local && !flash)return;
        float range=Math.min(view.getFloat(AIR+4),view.getFloat(2*16+12));
        if(range<=0)return;
        // Keep resolution independent of DLSS jitter and cap both axes on ultrawide displays.
        int rows=layers==12?96:layers==24?160:240;
        int w=Math.min(2*rows,Math.ceilDiv(view.getInt(9*16),3));
        int h=Math.min(rows,Math.ceilDiv(view.getInt(9*16+4),3));
        // An additional layer stores the sky correction, which excludes clear-air radiance.
        while(8L*(CLOUD_PIXELS+(long)w*h*(layers+1))>maxStorage && w>0 && h>0) {w/=2;h/=2;}
        if(w<=0 || h<=0)return;
        view.putFloat(AIR+4,range);
        view.putInt(GRID,w).putInt(GRID+4,h);
    }

    static int bytes(ByteBuffer view) {
        return 8*(CLOUD_PIXELS+view.getInt(GRID)*view.getInt(GRID+4)*(1+view.getInt(GRID+8)));
    }
}
