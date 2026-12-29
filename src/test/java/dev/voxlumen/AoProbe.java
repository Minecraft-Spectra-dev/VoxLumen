package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.*;

/** A black enclosure isolates ambient fill. The vertical contact lies at x=W/2. */
final class AoProbe {
    private enum Shot { BAKED, CONTACT, SMALL, WIDE, WEAK, CORNERS, ZERO, GLASS, NO_FILL,
                        LAMP_OFF, LAMP_ON, GI, FOOT, BODY, CACHED, PAN, REBLUR }
    private static final int PERIOD=48, KEEP=24;
    static final int FRAMES=PERIOD*(Shot.values().length-(DirectProbe.testNrd()?0:1));
    private final double[] times=new double[KEEP], previous=new double[W*H];
    private final int[] output=new int[W*H];
    private double edge,flat,mid,flicker,reference,open,body,spread,lit;
    private Shot shot;

    int mesh(Frame frame,int f) {
        int t=f%PERIOD;
        shot=Shot.values()[f/PERIOD];
        boolean floor=shot==Shot.FOOT || shot==Shot.BODY;
        boolean moving=shot==Shot.PAN;
        var p=new Properties();
        p.setProperty("rtao",Boolean.toString(shot!=Shot.BAKED && shot!=Shot.LAMP_OFF));
        p.setProperty("aoStrength",shot==Shot.WEAK?"25":"70");
        p.setProperty("aoRadius",shot==Shot.SMALL?"25":shot==Shot.WIDE?"200":"100");
        p.setProperty("fillLightStrength",shot==Shot.NO_FILL?"0":"28");
        p.setProperty("adaptiveRendering",Boolean.toString(moving || shot==Shot.CACHED));
        p.setProperty("autoExposure","OFF");
        p.setProperty("samples","1");
        p.setProperty("denoise",shot==Shot.REBLUR?"3":"2");
        p.setProperty("bounces",shot==Shot.GI?"2":"3");
        p.setProperty("restirGI",Boolean.toString(shot==Shot.GI));
        var cfg=Config.parse(p);
        var b=frame.sceneUpload.mapped;
        View.writeEffects(b.duplicate().order(b.order()).position(Frame.EFFECTS),cfg);
        View.writeShadows(b.duplicate().order(b.order()).position(Frame.SHADOW_OFFSET),66,100);
        float step=7.2f/W, x=moving?(t-PERIOD+1)*step:0;
        b.putFloat(96,moving?step:0).putFloat(108,t==0?0:1).putFloat(124,0).putFloat(140,1)
                .putInt(160,t).putInt(Frame.PATH_DEPTH_OFFSET,cfg.bounces()).putInt(Frame.FLAGS_OFFSET,View.flags(cfg));
        var dst=frame.dynamicUpload.mapped.clear();
        int gray=0xffc0c0c0;
        if(floor) {
            for(int offset:new int[]{0,48})
                b.putFloat(offset+20,0).putFloat(offset+24,-1).putFloat(offset+36,-1).putFloat(offset+40,0);
            quad(dst,gray,cornerMaterial(0,0,0xffff,0),-6,-1.6f,-6,6,-1.6f,-6,6,-1.6f,6,-6,-1.6f,6);
        } else {
            int shade=shot==Shot.CORNERS?0x4444:shot==Shot.ZERO?0:0xcccc;
            wall(dst,-3,gray,cornerMaterial(0,0,shade,0));
            int flags=shot==Shot.GLASS?GLASS|FULL_GLASS:cornerMaterial(0,0,0x9999,0);
            quad(dst,gray,flags,-x,-1,-3,-x,1,-3,-x,1,-2,-x,-1,-2);
            if(shot!=Shot.GLASS) {
                quad(dst,0xff8da3bd,cornerMaterial(0,0,0xcccc,0),-x,-1,-2,1-x,-1,-2,1-x,1,-2,-x,1,-2);
                quad(dst,gray,flags,1-x,-1,-3,1-x,1,-3,1-x,1,-2,1-x,-1,-2);
            }
        }
        if(shot==Shot.LAMP_OFF || shot==Shot.LAMP_ON) {
            var lights=new LightSet();
            lights.add(new Light(-.6f,.25f,-1.5f,2,1,.7f,.5f,0),0,0,0);
            lights.write(b);
        }
        LightingProbe.selfBox(dst,12,0xff000000,0);
        int count=dst.position()/QUAD;
        if(shot==Shot.BODY)
            quad(dst,0xff000000,DYNAMIC,-.45f,-1.55f,-.45f,.45f,-1.55f,-.45f,.45f,-1.55f,.45f,-.45f,-1.55f,.45f);
        return count;
    }

    void verify(Frame frame,Kernels.Images images,ByteBuffer rgb,int f,Reconstruction mode) {
        int t=f%PERIOD;
        if(t==0)edge=flat=mid=flicker=0;
        if(images.gi.active!=(shot==Shot.GI))throw new AssertionError("Unexpected GI routing");
        boolean moving=shot==Shot.PAN;
        if(shot==Shot.REBLUR && images.denoiser()!=3)throw new AssertionError("REBLUR fell back");
        if(mode==Reconstruction.NATIVE && (moving || shot==Shot.CACHED)) {
            int flags=frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET);
            int expected=moving || t<2?NativeTiles.AIR_PRIMARY:t==2?NativeTiles.SEED:NativeTiles.REUSE;
            if((flags&expected)==0)throw new AssertionError("Adaptive AO path missing at "+shot+" frame "+t);
        }
        int border=W/2+(moving?PERIOD-1-t:0);
        if(t>=PERIOD-KEEP) {
            times[t-PERIOD+KEEP]=NrdProbe.millis(frame,FrameStats.Stage.TRACE)
                    +NrdProbe.millis(frame,FrameStats.Stage.INDIRECT)
                    +NrdProbe.millis(frame,FrameStats.Stage.RESOLVE);
        }
        for(int y=H/2-88;y<H/2+88;y++)for(int x=border-340;x<border-3;x++) {
            int k=y*W+x, c=rgb.getInt(k*4),d=border-x;
            double l=.2126*(c&255)+.7152*((c>>8)&255)+.0722*((c>>16)&255);
            if(t>=PERIOD-KEEP) {
                double norm=176.*KEEP;
                if(d<=19)edge+=l/(16*norm);
                if(d>=56 && d<=87)mid+=l/(32*norm);
                if(d>=309)flat+=l/(32*norm);
                if(d<=99)flicker+=Math.abs(l-previous[k+(moving?1:0)])/(96*norm);
            }
            previous[k]=l;
        }
        if(t!=PERIOD-1)return;
        Arrays.sort(times);
        System.out.printf(Locale.ROOT,"RTAO %-8s contact=%.3f mid=%.3f open=%.3f delta=%.4f median=%.4f ms%n",
                shot,edge,mid,flat,flicker,(times[KEEP/2-1]+times[KEEP/2])*.5);
        if(shot==Shot.BAKED || shot==Shot.CONTACT || shot==Shot.WIDE || shot==Shot.PAN) {
            rgb.asIntBuffer().get(output);
            StormProbe.save("rtao",shot,output,mode);
        }
        boolean ok=switch(shot) {
            case BAKED -> { open=flat; yield open>3 && Math.abs(edge-flat)<1; }
            case CONTACT -> {
                reference=edge; spread=mid;
                yield edge>.45*flat && edge<.93*flat && mid>edge && Math.abs(open-flat)<1 && flicker<1;
            }
            case SMALL -> edge>reference && Math.abs(mid-flat)<1;
            case WIDE -> mid<spread && Math.abs(open-flat)<1;
            case WEAK -> edge>reference && edge<=flat+.1;
            case CORNERS, ZERO, GI, CACHED, REBLUR -> Math.abs(reference-edge)<1 && Math.abs(flat-open)<1 && edge<.93*flat;
            case GLASS -> Math.abs(open-edge)<1;
            case NO_FILL -> edge<.5 && flat<.5;
            case LAMP_OFF -> {lit=edge;yield lit>40;}
            case LAMP_ON -> Math.abs(lit-edge)<3;
            case FOOT -> {body=edge;yield body>3;}
            case BODY -> Math.abs(body-edge)<.5;
            case PAN -> Math.abs(reference-edge)<2 && flicker<1.5;
        };
        if(!ok)throw new AssertionError("Unexpected RTAO response for "+shot);
    }
}
