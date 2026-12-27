package dev.voxlumen;

import java.nio.ByteBuffer;

import static dev.voxlumen.Geometry.*;

/** A moving colored occluder on a fixed plane. Exercise odd edges, history
 * rotation, motion, disappearance and block replacement without screenshots. */
final class TileProbe {
    static final int W=383, H=215, ANIMATED=45, FRAMES=ANIMATED+7;
    final NativeTiles tiles=new NativeTiles();

    private static int left(int frame) {
        if (frame<5 || frame>=27) return -100;
        return (frame*29)%(W+53)-53;
    }

    private static void quad(ByteBuffer out,float x0,float x1,float z,int rgba,int flags) {
        for(int i=0;i<4;i++) out.putFloat(i==0 || i==3 ? x0 : x1)
                .putFloat(i<2 ? -5 : 5).putFloat(z)
                .putFloat(0).putFloat(0).putInt(rgba).putInt(flags);
    }

    int mesh(Frame frame,int f) {
        var out=frame.dynamicUpload.mapped.clear();
        if(f>=ANIMATED) {
            // Change only the material sample. Neither the light list nor the
            // geometry can tell the cache that the next atlas frame is visible.
            int phase=f-ANIMATED;
            if(phase==0) tiles.reset();
            frame.worldQuads=0;
            var view=frame.sceneUpload.mapped;
            view.putFloat(108,phase==0?0:1).putFloat(124,0);
            view.putInt(Frame.FLAGS_OFFSET,2|(1<<8)|Frame.VANILLA_FIRE|Frame.VANILLA_LAVA);
            int rgb=(phase&1)==0 ? 0xff0000ff : 0xff00ff00;
            quad(out,-4,-.8f,-2,rgb,CUTOUT|NETHER_PORTAL|(15<<EMISSION));
            quad(out,-.8f,.8f,-2,rgb,LAVA|(15<<EMISSION));
            quad(out,.8f,4,-2,rgb,CUTOUT|FLAME|(15<<EMISSION));
            quad(out,-7,7,-4,0xff000000,0);
            return 4;
        }
        frame.worldQuads=1;
        frame.sceneUpload.mapped.putFloat(108,f==0 || f==35 ? 0:1);
        if (f==31) tiles.reset();
        int l=left(f);
        quad(out,(2f*l/W-1)*2.4f,(2f*(l+53)/W-1)*2.4f,-2,0xff0000ff,DYNAMIC|CUTOUT|(15<<EMISSION));
        quad(out,-9,9,-4,f<31?0xffff0000:0xff00ff00,15<<EMISSION);
        return 2;
    }

    void verify(Frame frame,int f,ByteBuffer pixels) {
        if(f>=ANIMATED) {
            int step=f-ANIMATED, shift=(step&1)*8;
            if(step>=3 && (frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)==0)
                throw new AssertionError("Did not exercise animated tiles");
            for(int i=0;i<W*H;i++) {
                int rgb=pixels.getInt(i*4)&0xffffff;
                if(((rgb>>>shift)&255)<150 || (rgb&~(255<<shift))!=0)
                    throw new AssertionError("Stale animated tile at "+step+" pixel "+i%W+","+i/W+" rgb "+Integer.toHexString(rgb));
            }
            if(f==FRAMES-1)System.out.println("Animated tiles PASS: Nether portal and vanilla fire/lava");
            return;
        }
        int flags=frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET);
        if((flags&NativeTiles.TRACK)==0 || ((flags&NativeTiles.REUSE)!=0)!=(f>=3 && (f<31 || f==34 || f>=38)))
            throw new AssertionError("Native cache invalidation at "+f+" flags "+flags);
        int l=left(f);
        for(int y=0;y<H;y++)for(int x=0;x<W;x++) {
            int c=pixels.getInt(4*(y*W+x));
            int channel=x>=l && x<l+53 ? 0 : f<31 ? 16:8;
            if(((c>>>channel)&255)<210 || (c&0xffffff&~(255<<channel))!=0)
                throw new AssertionError("Stale native tile frame "+f+" pixel "+x+","+y+" color "+Integer.toHexString(c));
        }
        if(f==ANIMATED-1) System.out.println("Native cache PASS: "+(W*H*ANIMATED)+" moving, uncovered and reset pixels");
    }
}
