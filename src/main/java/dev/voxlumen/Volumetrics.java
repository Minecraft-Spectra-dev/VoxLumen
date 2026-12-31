package dev.voxlumen;

import java.nio.ByteBuffer;

/** Binding 9 stores the sky table, cloud hemispheres and air grid in eight bytes per texel. */
final class Volumetrics {
    private Volumetrics() {}
    static final int AIR=Frame.VOLUME_OFFSET, LIGHT=AIR+16, GRID=LIGHT+16;
    static final int SKY_WIDTH=128, SKY_HEIGHT=80;
    // The height-dependent direct beam follows the sky view table in binding 9.
    static final int SKY_PIXELS=SKY_WIDTH*SKY_HEIGHT+16;

    static void write(ByteBuffer out,Config.Volumes v) {
        float gain=v.enabled()?.01f:0;
        float direction=out.getFloat(Frame.SUN_OFFSET+4)>=0?v.sun():v.moon();
        out.putFloat(gain*v.density()).putFloat(v.distance()).putFloat(.01f*v.anisotropy()).putFloat(.01f*v.cloudShadows());
        out.putFloat(gain*direction).putFloat(gain*v.local()).putFloat(gain*v.lightning()).putFloat(gain*v.water());
        int layers=switch(v.quality()) {case 0 -> 12; case 1 -> 24; default -> 40;};
        out.putInt(0).putInt(0).putInt(layers).putInt(SKY_PIXELS);
    }

    // Called after the emitters and bolts are known, before uploading the frame.
    static void plan(ByteBuffer view,int maxStorage) {
        view.putLong(Frame.FOG_GRID,0).putLong(Frame.FOG_GRID+8,0);
        planGrid(view,maxStorage);
        int focus=CloudHistory.focusPixels(view);
        if(focus>0 && 8*focus<=maxStorage-bytes(view))
            view.putInt(GRID+12,view.getInt(GRID+12)+focus);
        if(view.getFloat(Frame.FOG+12)>0) {
            // Fog has its own altitude interval and continues beyond the local light grid.
            int quality=view.getInt(GRID+8);
            int layers=quality==12?12:quality==24?16:20;
            int w=Math.min(layers*16, Math.ceilDiv(view.getInt(Frame.DIMENSIONS),4));
            int h=Math.min(layers*10, Math.ceilDiv(view.getInt(Frame.DIMENSIONS+4),4));
            int base=bytes(view)/8;
            while(w>0 && h>0 && base+w*h*layers>maxStorage/8) {w/=2;h/=2;}
            if(w>0 && h>0) view.putInt(Frame.FOG_GRID,w).putInt(Frame.FOG_GRID+4,h)
                    .putInt(Frame.FOG_GRID+8,layers).putInt(Frame.FOG_GRID+12,base);
        }
    }

    private static void planGrid(ByteBuffer view,int maxStorage) {
        view.putLong(GRID,0);
        int layers=view.getInt(GRID+8);
        boolean air=view.getFloat(AIR)>0 && layers>0;
        int available=maxStorage-8*SKY_PIXELS;
        if(available<0)throw new IllegalArgumentException("Sky table exceeds storage buffer range");
        // On constrained devices reserve a quarter of the remaining space
        // for air. The usual presets fit in full, even inside a cloud layer.
        int base=SKY_PIXELS+CloudHistory.fit(view,air ? available-available/4 : available);
        view.putInt(GRID+12,base);
        if(!air)return;
        boolean sky=view.getFloat(Frame.SKY_OFFSET+12)>.5f && view.getFloat(Frame.SUN_OFFSET+12)>0
                && view.getFloat(LIGHT)>0 && Math.abs(view.getFloat(Frame.SUN_OFFSET+4))>0;
        boolean local=view.getFloat(LIGHT+4)>0 && view.getFloat(Frame.VIEW_BYTES-4)>0;
        boolean flash=false;
        if(view.getFloat(LIGHT+8)>0)for(int i=0;i<view.getInt(Lightning.COUNT);i++)
            if(view.getFloat(Weather.END+i*Lightning.STRIDE+12)>0) {flash=true;break;}
        if(!sky && !local && !flash)return;
        float range=Math.min(view.getFloat(AIR+4),view.getFloat(2*16+12));
        if(range<=0)return;
        // Reserve enough rows for grazing light without resizing the cache as the sun moves.
        int columns=layers==12?192:layers==24?320:480;
        int rows=layers==12?144:layers==24?192:240;
        int w=Math.min(columns,Math.ceilDiv(view.getInt(9*16),3));
        int h=Math.min(rows,Math.ceilDiv(view.getInt(9*16+4),3));
        // An additional layer stores the sky correction, which excludes clear-air radiance.
        while(8L*(base+(long)w*h*(layers+1))>maxStorage && w>0 && h>0) {w/=2;h/=2;}
        if(w<=0 || h<=0)return;
        view.putFloat(AIR+4,range);
        view.putInt(GRID,w).putInt(GRID+4,h);
    }

    // Reserve the zoom view with the sky, without changing shader offsets
    // or displacing either the cloud hemispheres or the scattering grid.
    static int capacity(ByteBuffer view,int maxStorage) {
        int bytes=bytes(view);
        if(CloudHistory.focusPixels(view)>0)return bytes; // Already planned, or out of space.
        int extra=8*CloudHistory.focusCapacity(view);
        return extra<=maxStorage-bytes ? bytes+extra : bytes;
    }

    static int bytes(ByteBuffer view) {
        int fog=view.getInt(Frame.FOG_GRID)*view.getInt(Frame.FOG_GRID+4)*view.getInt(Frame.FOG_GRID+8);
        return 8*(view.getInt(GRID+12)+view.getInt(GRID)*view.getInt(GRID+4)*(1+view.getInt(GRID+8))+fog);
    }
}
