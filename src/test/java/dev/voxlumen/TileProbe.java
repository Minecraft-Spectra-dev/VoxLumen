package dev.voxlumen;

import java.nio.ByteBuffer;

import static dev.voxlumen.Geometry.*;

/** A moving colored occluder on a fixed plane. Exercise odd edges, history
 * rotation, motion, disappearance and block replacement without screenshots. */
final class TileProbe {
    static final int W=383, H=215, FRAMES=45;
    final NativeTiles tiles=new NativeTiles();

    private static int left(int frame) {
        if (frame<5 || frame>=27) return -100;
        return (frame*29)%(W+53)-53;
    }

    private static void quad(ByteBuffer out,float x0,float x1,float z,int rgba,int flags) {
        for(int i=0;i<4;i++) out.putFloat(i==0 || i==3 ? x0 : x1)
                .putFloat(i<2 ? -5 : 5).putFloat(z)
                .putFloat(0).putFloat(0).putInt(rgba).putInt(flags | (15<<EMISSION));
    }

    int mesh(Frame frame,int f) {
        var out=frame.dynamicUpload.mapped.clear();
        frame.sceneUpload.mapped.putFloat(108,f==0 || f==35 ? 0:1);
        if (f==31) tiles.reset();
        int l=left(f);
        quad(out,(2f*l/W-1)*2.4f,(2f*(l+53)/W-1)*2.4f,-2,0xff0000ff,DYNAMIC|CUTOUT);
        quad(out,-9,9,-4,f<31?0xffff0000:0xff00ff00,0);
        frame.worldQuads=1;
        return 2;
    }

    void verify(Frame frame,int f,ByteBuffer pixels) {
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
        if(f==FRAMES-1) System.out.println("Native cache PASS: "+(W*H*FRAMES)+" moving, uncovered and reset pixels");
    }
}
