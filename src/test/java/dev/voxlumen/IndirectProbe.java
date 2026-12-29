package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;

final class IndirectProbe {
    static final int W=640,H=360;
    static final int EDGE_FRAMES=48;
    static final int STILL=48,PAN=64,BLOCK=72,REVEAL=88,OFF=100;
    static final int RUNS=DirectProbe.testNrd()?7:5,FRAMES=OFF*RUNS*3;
    final int[] samples={1,2,4,1,2,1,1};
    final boolean[] reuse={false,false,false,true,true,false,true};
    final Config[] configs=new Config[RUNS];
    final double[] delta=new double[W*H], times=new double[24];
    final double[] energy=new double[RUNS], noise=new double[RUNS], flicker=new double[RUNS], moving=new double[RUNS];
    double raw,rawSquare,mean,spatial,temporal,pan,block,off,rawBlocked,reveal,reveal4,rawReveal,filtered,peak;
    int mode,scene;
    IndirectProbe() {
        for(int i=0;i<RUNS;i++) {
            var p=new Properties();
            p.setProperty("restirGI",Boolean.toString(reuse[i]));
            // Measure only transported light. The blocked half must have zero energy.
            p.setProperty("fillLightStrength","0");
            p.setProperty("autoExposure","OFF");
            p.setProperty("enhancedLava","true");
            // Equal full-rate reference. GI itself must suppress default tile reuse.
            if(!reuse[i])p.setProperty("adaptiveRendering","false");
            p.setProperty("samples",Integer.toString(samples[i]));
            p.setProperty("denoise",i>=5?"3":"2");
            configs[i]=Config.parse(p);
        }
    }
    static void panel(ByteBuffer b,float x,float w,float h,float z,int color,int flags) {
        StormProbe.quad(b,color,flags,x-w,-h,z,x+w,-h,z,x+w,h,z,x-w,h,z);
    }
    // A fin divides two coplanar halves of the same 8x8 group. The eye sees
    // both receivers, but only the right four columns can see the emitter.
    int edge(Frame frame,int f) {
        var b=frame.sceneUpload.mapped;
        var cfg=configs[f<EDGE_FRAMES/2?1:4];
        View.writeEffects(b.duplicate().order(b.order()).position(Frame.EFFECTS),cfg);
        b.putFloat(96,0).putFloat(108,f%(EDGE_FRAMES/2)==0?0:1).putFloat(124,0).putFloat(140,0);
        b.putInt(Frame.FLAGS_OFFSET,View.flags(cfg));
        var dst=frame.dynamicUpload.mapped.clear();
        panel(dst,0,6,4,-4,0xffacacac,0);
        panel(dst,2.5f,.8f,2,.6f,0xffb0d4ff,10<<Geometry.EMISSION);
        float x=.045f;
        StormProbe.quad(dst,0xff000000,0,x,-4,-4,x,-4,-3.7f,x,4,-3.7f,x,4,-4);
        LightingProbe.selfBox(dst,14,0xff000000,0);
        return dst.position()/Geometry.QUAD;
    }

    void verifyEdge(Kernels.Images image,ByteBuffer noisy,int f) {
        boolean on=f>=EDGE_FRAMES/2;
        if(image.gi.active!=on)throw new AssertionError("GI edge routing");
        if(f%(EDGE_FRAMES/2)==0)raw=rawBlocked=0;
        for(int y=40;y<H-40;y++)for(int x=W/2;x<W/2+8;x++) {
            double signal=linear(noisy,y*(W+2)+x);
            if(x<W/2+4)rawBlocked+=signal;
            else raw+=signal;
        }
        if((f+1)%(EDGE_FRAMES/2)==0) {
            System.out.printf(Locale.ROOT,"GI edge reuse=%s lit=%.4f blocked=%.7f%n",on,raw,rawBlocked);
            if(!(raw>1 && rawBlocked<1e-6))throw new AssertionError("GI crossed the fin or lost the emitter");
            if(!on)energy[0]=raw;
            else if(Math.abs(raw/energy[0]-1)>.15)throw new AssertionError("GI darkened the lit half of the fin");
        }
    }
    int mesh(Frame frame,int f) {
        int t=f%OFF;
        mode=(f/OFF)%RUNS;
        scene=f/(OFF*RUNS);
        var b=frame.sceneUpload.mapped;
        var cfg=configs[mode];
        View.writeEffects(b.duplicate().order(b.order()).position(Frame.EFFECTS),cfg);
        frame.skyOcclusion=null;
        float dx=.03f;
        float x=dx*Math.clamp(t-STILL+1,0,PAN-STILL);
        b.putFloat(96,t>=STILL&&t<PAN?dx:0).putFloat(108,t==0?0:1);
        b.putFloat(124,0).putFloat(140,scene==0?0:1);
        b.putFloat(128,0).putFloat(132,0).putFloat(136,0);
        b.putInt(160,t).putInt(Frame.PATH_DEPTH_OFFSET,cfg.bounces()).putInt(Frame.FLAGS_OFFSET,View.flags(cfg));
        var dst=frame.dynamicUpload.mapped.clear();
        panel(dst,-x,6,4,-4,0xffacacac,0);
        if(scene<2) {
            if(scene==1) {
                frame.skyOcclusion=new SkyOcclusion();
                frame.skyOcclusion.locate(new net.minecraft.world.phys.Vec3(8,8,8));
                Arrays.fill(frame.skyOcclusion.lowest,64);
            }
            if(t<REVEAL) {
                if(scene==0) panel(dst,-x,.4f,.4f,.6f,0xffb0d4ff,10<<Geometry.EMISSION);
                else panel(dst,-x,.18f,.99f,.6f,-1,Geometry.LAVA|15<<Geometry.EMISSION);
            }
            if(t>=PAN && t<BLOCK)panel(dst,-x,4,4,.15f,0xff000000,Geometry.DYNAMIC);
            LightingProbe.selfBox(dst,14,0xff000000,0);
        } else {
            // A diffuse reflector facing the sun, with a partial opening above it.
            b.putFloat(112,0).putFloat(116,.8f).putFloat(120,-.6f).putFloat(124,1);
            float w=t<REVEAL?1.2f:0;
            if(w>0)panel(dst,-x,w,1.15f,.6f,0xffb9d9f8,0);
            if(t>=PAN && t<BLOCK)panel(dst,-x,4,4,.15f,0xff000000,Geometry.DYNAMIC);
            panel(dst,-x,24,24,2,0xff000000,0);
            for(int i=-1;i<=1;i+=2) {
                float side=i*5-x;
                StormProbe.quad(dst,0xff000000,0,side,-5,-8,side,5,-8,side,5,4,side,-5,4);
                float y=i*10;
                StormProbe.quad(dst,0xff000000,0,-10-x,y,-4.3f,10-x,y,-4.3f,10-x,y,4,-10-x,y,4);
            }
            // Skylight enters behind the wall at y=10. The camera-facing
            // hemisphere of the receiver only sees the reflector or black.
            for(int i=-1;i<=1;i+=2) {
                float side=i*5-x;
                StormProbe.quad(dst,0xff000000,0,side,-10,-4.3f,side,10,-4.3f,side,10,3,side,-10,3);
            }
        }
        return dst.position()/Geometry.QUAD;
    }
    private static double lum(int c) {
        return .2126*(c&255)+.7152*((c>>8)&255)+.0722*((c>>16)&255);
    }
    private static double linear(ByteBuffer data,int i) {
        return .2126*Float.float16ToFloat(data.getShort(i*16))+
               .7152*Float.float16ToFloat(data.getShort(i*16+2))+
               .0722*Float.float16ToFloat(data.getShort(i*16+4));
    }
    void verify(Frame frame,Kernels.Images image,ByteBuffer rgb,ByteBuffer noisy,ByteBuffer output,int f) {
        int t=f%OFF;
        if(image.gi.active!=reuse[mode] || image.denoiser()!=configs[mode].denoise() ||
                (frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET)&NativeTiles.TRACK)!=0)
            throw new AssertionError("Invalid test mode");
        if(t==0) raw=rawSquare=mean=spatial=temporal=pan=block=off=rawBlocked=reveal=rawReveal=filtered=peak=0;
        boolean still=t>=STILL-24 && t<STILL;
        if(still)times[t-STILL+24]=NrdProbe.millis(frame,FrameStats.Stage.INDIRECT);
        double total=0,signal=0;
        for(int y=H/2-64;y<H/2+64;y++) for(int x=W/2-80;x<W/2+80;x++) {
            int k=y*W+x;
            double v=lum(rgb.getInt(k*4));
            double light=linear(noisy,k);
            if(!(light>=0 && light<17))throw new AssertionError("Invalid radiance "+light);
            total+=v;
            signal+=light;
            if(still) {
                raw+=light;
                rawSquare+=light*light;
                mean+=v;
                filtered+=linear(output,k);
                spatial+=Math.abs(v-.25*(lum(rgb.getInt((k-1)*4))+lum(rgb.getInt((k+1)*4))+
                        lum(rgb.getInt((k-W)*4))+lum(rgb.getInt((k+W)*4))));
                temporal+=Math.abs(v-delta[k]);
                peak=Math.max(peak,v);
            }
            if(t>=STILL&&t<PAN&&x<W/2+78)pan+=Math.abs(v-delta[k+2]);
            delta[k]=v;
        }
        if(t>=PAN&&t<BLOCK || t>=REVEAL)rawBlocked=Math.max(rawBlocked,signal);
        if(t==PAN)block=total;
        if(t==REVEAL)off=total;
        if(t==BLOCK) {reveal=total;rawReveal=signal;}
        if(t==BLOCK+3)reveal4=total;
        if(t==OFF-1) {
            Arrays.sort(times);
            double p=128.*160,n=p*24;
            energy[mode]=raw/n;
            noise[mode]=Math.sqrt(Math.max(0.,rawSquare/n-raw*raw/(n*n)));
            flicker[mode]=temporal/n;
            moving[mode]=pan/(128.*158*(PAN-STILL));
            System.out.printf(Locale.ROOT,"GI %s %s s%d %s median=%.4f mean=%.3f raw=%.6f rawSD=%.6f filtered=%.6f flicker=%.4f spatial=%.4f pan=%.4f peak=%.1f block=%.3f off=%.3f rawLeak=%.7f reveal=%.3f reveal4=%.3f rawReveal=%.6f%n",
                    new String[]{"panel","cave","sun"}[scene],image.denoiserName(),samples[mode],reuse[mode]?"reuse":"base",
                    times[12],mean/n,energy[mode],noise[mode],filtered/n,flicker[mode],spatial/n,
                    moving[mode],peak,block/p,off/p,rawBlocked/p,reveal/p,reveal4/p,rawReveal/p);
            if(!(energy[mode]>.001 && filtered/n>0 && rawBlocked/p<1e-6 && rawReveal/p>energy[mode]*.65))
                throw new AssertionError("Missing energy, light leak or delayed raw recovery");
            if(reuse[mode]) {
                int base=mode>=5?5:mode-3;
                if(Math.abs(energy[mode]/energy[base]-1)>.08 || noise[mode]>.70*noise[base])
                    throw new AssertionError("GI changed mean radiance or did not reduce raw noise");
                if(mode==4 && scene!=1 && (flicker[mode]>.85*flicker[base] || moving[mode]>moving[base]))
                    throw new AssertionError("GI lost the expected temporal improvement");
                if(mode==3 && scene==0 && (flicker[mode]>flicker[base] || peak>1.8*mean/n+9.))
                    throw new AssertionError("Fast recovery introduced hot spots in the dark room");
                if(mode==4 && scene==2 && reveal4/p<.70*mean/n)
                    throw new AssertionError("Dark history hid the returning sunlight");
            }
        }
    }
}
