package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;

/** Dense colored point and area lights with a moving occluder and a stained pane. */
final class DirectProbe {
    static boolean testNrd() {
        return DirectProbe.class.getResource("/voxlumen/win64/nrd.sha256") != null;
    }
    static final int W=640,H=360,PERIOD=72,BOUNDARY=PERIOD*7,FRAMES=BOUNDARY+6+(testNrd()?2*PERIOD:0);
    private static final int PAN=40,REVEAL=52,CHANGE=60;
    private final double[] times=new double[24],last=new double[W*H];
    private final int[][] reference=new int[PERIOD][W*H];
    private double delta,error,bias,ghost,peak,mean;
    private double stratifiedError,stratifiedMotion,stratifiedFlicker,restirFlicker;
    private int mode,count,faces;

    private static void quad(ByteBuffer b,float x0,float x1,float y0,float y1,float z,int color,int flags) {
        StormProbe.quad(b,color,flags,x0,y0,z,x1,y0,z,x1,y1,z,x0,y1,z);
    }

    int mesh(Frame frame,Kernels.Images images,int f) {
        int t=f>=BOUNDARY+6?(f-BOUNDARY-6)%PERIOD:f%PERIOD;
        boolean area=f>=3*PERIOD;
        boolean boundary=f>=BOUNDARY && f<BOUNDARY+6;
        boolean nrd=f>=BOUNDARY+6;
        mode=nrd?(f-BOUNDARY-6)/PERIOD*2:boundary?2:area?f/PERIOD-3:f/PERIOD;
        count=boundary?new int[]{23,24,24,24,24,23}[t]:48;
        faces=boundary?new int[]{23,24,15,16,16,23}[t]:area?count:0;
        images.direct.enabled=mode>=2;
        images.direct.reuse=mode!=3;
        float x=.016f*Math.clamp(t-PAN+1,0,REVEAL-PAN);
        var b=frame.sceneUpload.mapped;
        b.putFloat(96,t>=PAN && t<REVEAL?.016f:0).putFloat(108,t==0?0:1).putFloat(124,0).putFloat(140,0);
        for(int i=128;i<140;i+=4) b.putFloat(i,0);
        b.putInt(160,t).putInt(168,(nrd?3:2)|256|(mode==0 || nrd?0:NativeTiles.TRACK));
        View.writeShadows(b.duplicate().order(b.order()).position(Frame.SHADOW_OFFSET),67,100);
        var dst=frame.dynamicUpload.mapped.clear();
        quad(dst,-6-x,6-x,-4,4,-4,0xffa0a0a0,0);
        float shift=t<REVEAL?0:2;
        quad(dst,-.25f-x+shift,.25f-x+shift,-1.4f,1.4f,-2.85f,0xff606060,Geometry.DYNAMIC);
        int glass=Geometry.glass("block/red_stained_glass");
        quad(dst,.9f-x,1.5f-x,-1,1,-2.5f,0x99ffffff,glass);
        quad(dst,.9f-x,1.5f-x,-1,1,-2.7f,0x99ffffff,glass);
        var set=new LightSet();
        for(int i=0;i<count;i++) {
            float px=(i%8-3.5f)*1.25f-x,py=(i/8-2.5f)*1.1f;
            boolean warm=(i%8<4)^(t>=CHANGE);
            set.add(new Geometry.Light(px,py,-1.3f,area?.24f:.18f,
                    warm?1:.1f,.38f,warm?.09f:1,i<faces?63:0),0,0,0);
        }
        set.write(b);
        return dst.position()/Geometry.QUAD;
    }

    void verify(Frame frame,ByteBuffer rgb,int f) {
        boolean nrd=f>=BOUNDARY+6;
        int t=nrd?(f-BOUNDARY-6)%PERIOD:f%PERIOD;
        if(t==0) delta=error=bias=ghost=peak=mean=0;
        boolean reuse=mode>=2 && count>=24 && faces>=16;
        var view=frame.sceneUpload.mapped;
        if(view.getInt(Frame.VIEW_BYTES-8)!=(reuse?2:nrd?0:1))throw new AssertionError("Unexpected local mode");
        if(nrd && (view.getInt(Frame.FLAGS_OFFSET)&255)!=3)throw new AssertionError("NRD fell back");
        if(f>=BOUNDARY && !nrd) {
            int c=rgb.getInt((W*H/2+W/4)*4);
            if((c&0xffffff)==0)throw new AssertionError("Black DI threshold frame");
            return;
        }
        if(t>=16 && t<PAN)times[t-16]=NrdProbe.millis(frame,FrameStats.Stage.LOCAL);
        for(int y=40;y<H-40;y++) for(int x=48;x<W-48;x++) {
            int k=y*W+x, c=rgb.getInt(k*4);
            if(mode==0) reference[t][k]=c;
            double lum=0;
            for(int shift=0;shift<24;shift+=8) {
                double value=(c>>>shift)&255, ref=(reference[t][k]>>>shift)&255;
                double diff=value-ref;
                lum+=value/3.;
                if(t>=16 && t<PAN) {
                    bias+=diff;
                    error+=Math.abs(diff);
                }
                if(t>=PAN)ghost+=Math.abs(diff);
                if(t>=16)peak=Math.max(peak,Math.abs(diff));
            }
            if(t>=16 && t<PAN) {
                delta+=Math.abs(lum-last[k]);
                mean+=lum;
            }
            last[k]=lum;
        }
        if(t==PERIOD-1) {
            Arrays.sort(times);
            double pixels=(W-96)*(H-80), n=pixels*24;
            System.out.printf(Locale.ROOT,"DI %s %s localMedian=%.4f ms mean=%.3f flicker=%.3f bias=%.3f RGB-MAE=%.3f moving-MAE=%.3f peak=%.1f%n",
                    nrd?"REBLUR":f<3*PERIOD?"point":"area",mode==2&&!reuse?"fallback":new String[]{"full","stratified","ReSTIR","fresh-only"}[mode],
                    times[12],mean/n,delta/n,bias/(3*n),error/(3*n),ghost/(3*pixels*(PERIOD-PAN)),peak);
            if(mean/n<10 || mean/n>220 || Math.abs(bias)/(3*n)>4)throw new AssertionError("Invalid DI energy");
            if(mode==1) {
                stratifiedError=error;
                stratifiedMotion=ghost;
                stratifiedFlicker=delta;
            }
            if(reuse && !nrd && mode==2) {
                if(error>=stratifiedError || ghost>=stratifiedMotion || delta>=stratifiedFlicker)
                    throw new AssertionError("ReSTIR did not improve stratified sampling");
                restirFlicker=delta;
            }
            if(mode==3 && delta<=restirFlicker)throw new AssertionError("No benefit from temporal reuse");
            if(mode==2 && (error/(3*n)>8 || ghost/(3*pixels*(PERIOD-PAN))>12 || delta/n>4))
                throw new AssertionError("Unstable direct resampling");
        }
    }
}
