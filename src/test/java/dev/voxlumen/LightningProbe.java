package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.util.Properties;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.*;

/** Controlled views of the same discharge through air, a window and a reflector. */
final class LightningProbe {
    private enum Shot {
        BEFORE, FAR, REPEAT, DECAY, QUIET, RETURN, AFTER, NEAR, GLASS_VIEW, OPAQUE,
        DARK_GROUND, LIT_GROUND, QUIET_GROUND, TWO, SUMMONED, UNDERFOOT, BURST
    }
    static final int FRAMES=Shot.values().length;
    private static final LightningPath shape=new LightningPath(817767L,164);
    private static final LightningPath other=new LightningPath(76921L,164);
    private static int[] before,far;
    private static double dark,peakSky;

    static int mesh(Frame frame,int f) {
        Shot shot=Shot.values()[f];
        boolean ground=shot==Shot.LIT_GROUND || shot==Shot.DARK_GROUND || shot==Shot.QUIET_GROUND;
        boolean near=ground || shot==Shot.NEAR || shot==Shot.GLASS_VIEW || shot==Shot.OPAQUE;
        var settings=new Properties();
        settings.setProperty("cloudHeight","184");
        settings.setProperty("cloudThickness","200");
        settings.setProperty("cloudSpeed","0");
        settings.setProperty("volumetricClouds",Boolean.toString(shot!=Shot.SUMMONED));
        var s=frame.sceneUpload.mapped;
        s.putFloat(96,0).putFloat(108,f==0?0:1).putFloat(44,88);
        s.putFloat(112,0).putFloat(116,-.6f).putFloat(120,.8f).putFloat(124,shot==Shot.SUMMONED?1:0);
        s.putInt(164,1).putInt(168,1<<8).putLong(176,0).putLong(184,0);
        s.position(13*16);
        View.writeAtmosphere(s,new Vec3(.5,68,.5),3,Config.parse(settings),true);
        if(shot!=Shot.SUMMONED)s.putFloat(Frame.WEATHER_OFFSET,1).putFloat(Frame.WEATHER_OFFSET+4,1);
        s.position(Frame.HEADER);
        if(shot!=Shot.BEFORE && shot!=Shot.AFTER && shot!=Shot.DARK_GROUND) {
            var bolts=frame.lightning=new Lightning();
            float pulse=switch(shot) {
                case QUIET,QUIET_GROUND -> -1;
                case DECAY -> .12f;
                default -> 1;
            };
            Vec3 foot=shot==Shot.UNDERFOOT ? new Vec3(.1,-1.5,-.65) :
                    near ? new Vec3(.63,-2,-8) : new Vec3(-11,-2,-158);
            bolts.add(shot==Shot.RETURN?other:shape,foot,pulse);
            if(shot==Shot.TWO)bolts.add(other,new Vec3(37,-2,-67),.85f);
            if(shot==Shot.BURST) {
                bolts.add(other,new Vec3(33,-2,-53),.84f);
                bolts.add(new LightningPath(42,836),new Vec3(-8,-2,-19),.75f);
                bolts.add(new LightningPath(46,328),new Vec3(4,-2,-15),.55f);
            }
        }
        var b=frame.dynamicUpload.mapped.clear();
        quad(b,ground?0xffb8b8b8:0xffce8742,ground?0:GLASS|WATER,-110,-2,0,110,-2,0,110,-2,-85,-110,-2,-85);
        if(shot==Shot.GLASS_VIEW) {
            wall(b,-1.25f,0x18ffffff,GLASS|FULL_GLASS);
            wall(b,-1.35f,0x18ffffff,GLASS|FULL_GLASS);
        }
        if(shot==Shot.OPAQUE)wall(b,-1.25f,0xff666666,0);
        return b.position()/QUAD;
    }
    private static int differing(int[] a,int[] b) {
        int n=0;
        for(int i=0;i<a.length;i++)if(Math.abs((a[i]&255)-(b[i]&255))>10)n++;
        return n;
    }
    private static void check(boolean ok,String message) { if(!ok)throw new AssertionError(message); }
    static void pixels(ByteBuffer src,int frame,Reconstruction mode) {
        Shot shot=Shot.values()[frame];
        int[] data=new int[W*H];
        src.asIntBuffer().get(data);
        save(shot,data,mode);
        int peaks=0,reflection=0,hot=0;
        double surface=0,sky=0;
        for(int i=0;i<data.length;i++) {
            check(data[i]>>>24==255,"Lightning alpha");
            int red=data[i]&255;
            if(i<W*H/2) {
                surface+=red;
                if(red>175)reflection++;
            } else {
                sky+=red;
                if(red>225)peaks++;
                if(red>190)hot++;
            }
        }
        surface*=2./(W*H);sky*=2./(W*H);
        System.out.printf("Strike %s | core %d hot %d reflection %d sky %.2f surface %.2f%n",
                shot,peaks,hot,reflection,sky,surface);
        switch(shot) {
            case BEFORE -> {before=data;check(peaks==0,"Ungrounded flash");}
            case FAR -> {
                far=data;
                peakSky=sky;
                check(hot>120 && reflection>40 && sky>24 && sky<160,"Distant discharge or specular path");
            }
            case REPEAT -> check(differing(far,data)<8000,"Unstable flash shape");
            case DECAY -> check(sky<peakSky*.64 && sky>3,"Return stroke did not decay");
            case QUIET -> check(peaks==0 && sky<4 && surface<3,"Accessibility flash suppression");
            case RETURN -> check(differing(data,far)>1200 && hot>120,"Seed did not reroute the bolt");
            case AFTER -> check(differing(data,before)<12,"Stale glow after the strike");
            case NEAR,GLASS_VIEW -> check(peaks>1200 && reflection>1000,"Missing channel through air or glass");
            case OPAQUE -> check(hot==0 && reflection==0,"Lightning through an opaque wall");
            case DARK_GROUND -> dark=surface;
            case LIT_GROUND -> check(surface>dark+75,"Missing direct flash illumination");
            case QUIET_GROUND -> check(surface<dark+2,"Ground flash with accessibility option");
            case TWO -> check(hot>800 && reflection>250 && sky>peakSky,"Simultaneous strikes");
            case SUMMONED -> check(hot>100 && reflection>40,"Clear-weather summoned strike");
            case UNDERFOOT -> check(hot>500 && sky<245,"Close strike vanished or whited out the scene");
            case BURST -> check(hot>1800 && reflection>400,"Strike packet overlap");
        }
    }
}
