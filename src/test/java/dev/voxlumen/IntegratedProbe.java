package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.*;

/** Identical bright strips behind the camera isolate the reflected image on each swatch. */
final class IntegratedProbe {
    private enum Shot { FILTERED, PAN, RR, SINGLE }
    private static final int PERIOD=64, KEEP=32;
    static final int FRAMES=PERIOD*3+1;
    private static final String[] NAMES={"polished_andesite","iron_block","gold_block","netherite_block","raw_iron_block",
            "diamond_block","copper_block","exposed_copper","weathered_copper","oxidized_copper"};
    private static final int[] COLORS={0xff949494,0xffdedede,0xff32d9ff,0xff413b40,0xff89a4c4,
            0xffe6ec59,0xff5178c5,0xff6489ad,0xff65976b,0xff829f50};
    private final double[] times=new double[KEEP];
    private Shot shot;

    int mesh(Frame frame,int f) {
        int t=f%PERIOD;
        shot=Shot.values()[f/PERIOD];
        float step=shot==Shot.PAN?1/200f:0, x=(t-PERIOD+1)*step;
        int flags=(2<<8)|2|(shot==Shot.RR?View.RR_MODE_BIT:NativeTiles.AIR_PRIMARY);
        var b=frame.sceneUpload.mapped;
        b.putFloat(96,step).putFloat(108,t==0?0:1).putFloat(124,0).putLong(128,0).putLong(136,0)
                .putInt(160,t).putInt(Frame.PATH_DEPTH_OFFSET,shot==Shot.SINGLE?1:2).putInt(Frame.FLAGS_OFFSET,flags);
        if(shot==Shot.RR)b.putFloat(92,1);
        var dst=frame.dynamicUpload.mapped.clear();
        for(int i=0;i<NAMES.length;i++) {
            float cx=i%5-2-x,cy=i<5?.5f:-.5f;
            float l=cx-.49f,r=cx+.49f,d=cy-.49f,u=cy+.49f;
            quad(dst,COLORS[i],material(0,"block/"+NAMES[i],0),l,d,-2.5f,r,d,-2.5f,r,u,-2.5f,l,u,-2.5f);
            float a=(i%5-2)*2.4f-x;
            quad(dst,-1,7<<EMISSION,a-.32f,-3,1,a+.32f,-3,1,a+.32f,3,1,a-.32f,3,1);
        }
        wall(dst,1.1f,0xff000000,0);
        return dst.position()/QUAD;
    }

    void verify(Frame frame,ByteBuffer rgb,ByteBuffer guides,int f) {
        int t=f%PERIOD;
        if(t>=PERIOD-KEEP)
            times[t-PERIOD+KEEP]=NrdProbe.millis(frame,FrameStats.Stage.TRACE)+NrdProbe.millis(frame,FrameStats.Stage.INDIRECT);
        if(t!=PERIOD-1 && shot!=Shot.SINGLE)return;
        var pixels=new int[W*H];
        rgb.asIntBuffer().get(pixels);
        save("integrated",shot,pixels,Reconstruction.NATIVE);
        Arrays.sort(times);
        System.out.printf(Locale.ROOT,"Integrated %s trace + indirect median=%.4f ms%n",shot,times[KEEP/2]);
        int freshCopper=0;
        for(int i=0;i<NAMES.length;i++) {
            int x=W/2+Math.round((i%5-2)*W/6f),y=H/2+(i<5?107:-107);
            int p=16*(y*W+x);
            int center=mean(pixels,x,y),side=mean(pixels,x+66,y),contrast=center-side;
            System.out.printf(Locale.ROOT,"%s direct=%.4f response=%.4f center=%d side=%d%n",NAMES[i],
                    Float.float16ToFloat(guides.getShort(p)),Float.float16ToFloat(guides.getShort(p+6)),
                    center,side);
            if(i==6)freshCopper=contrast;
            if(shot==Shot.FILTERED && ((i==0 && contrast>25) || (i==1 && contrast<40) ||
                    (i==4 && contrast>35) || (i==6 && contrast<40) ||
                    (i==7 && contrast>Math.max(65,freshCopper*.65)) ||
                    ((i==8 || i==9) && contrast>30)))
                throw new AssertionError("Unexpected SPBR reflection response on "+NAMES[i]+": "+contrast);
        }
    }

    private static int mean(int[] pixels,int x,int y) {
        long sum=0;
        for(int dy=-8;dy<8;dy++)for(int dx=-8;dx<8;dx++) {
            int c=pixels[(y+dy)*W+x+dx];
            sum+=(c&255)*54L+((c>>8)&255)*183L+((c>>16)&255)*19L;
        }
        return (int)((sum/256+128)>>8);
    }
}
