package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Properties;
import net.minecraft.world.phys.Vec3;

/** Offscreen sky probes use a level camera. Row zero is the bottom of the view. */
final class OrbitProbe {
    private enum Shot {
        GROUND, START, ENTER, EXIT, FULL, SPACE, NIGHT, MID, NO_CLOUDS, END, PAUSED, MOVED, LOOP, CLEAR_END,
        MASK, MIRROR, MIRROR_MOVED, NETHER, RETURN
    }
    static final int W=960,H=540,FRAMES=Shot.values().length;
    private static final int[][] images=new int[FRAMES][W*H];

    static int mesh(Frame frame,int f) {
        Shot shot=Shot.values()[f];
        boolean end=switch(shot) {
            case END,PAUSED,MOVED,LOOP,CLEAR_END,MASK,MIRROR,MIRROR_MOVED -> true;
            default -> false;
        };
        boolean sky=!end && shot!=Shot.NETHER;
        int start=Config.defaults().clouds().ceiling()+640;
        double h=switch(shot) {
            case START -> start;
            case ENTER -> start+1;
            case EXIT -> start+7199;
            case FULL -> start+7200;
            case MID -> 40000;
            default -> end || shot==Shot.GROUND?75:100000;
        };
        double time=switch(shot) {
            case MOVED,MIRROR_MOVED -> 9;
            case LOOP -> 3603;
            default -> 3;
        };
        var props=new Properties();
        props.setProperty("cloudSpeed","0");
        props.setProperty("shadowWidth","0");
        if(shot==Shot.NO_CLOUDS || shot==Shot.CLEAR_END) props.setProperty("volumetricClouds","false");
        var scene=frame.sceneUpload.mapped;
        scene.putFloat(108,0).putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET,1<<8);
        float y=shot==Shot.NIGHT?-1:1;
        if(end) View.writeEndLight(scene.position(Frame.SUN_OFFSET));
        else scene.position(Frame.SUN_OFFSET).putFloat(0).putFloat(y).putFloat(0)
                .putFloat(sky?1:0).putFloat(Frame.SKY_OFFSET+12,sky?1:0);
        View.writeAtmosphere(scene.position(13*16),new Vec3(.5,h,.5),time,Config.parse(props),sky,end);
        scene.position(Frame.HEADER);
        var dst=frame.dynamicUpload.mapped.clear();
        boolean mask=shot==Shot.MASK,mirror=shot==Shot.MIRROR || shot==Shot.MIRROR_MOVED;
        // A red foreground quad, a horizontal mirror, or a dummy behind the eye.
        for(int i=0;i<4;i++) {
            float side=i==0 || i==3?-1:1;
            float top=i<2?-1:1;
            dst.putFloat(side*(mirror?90:1)).putFloat(mirror?-1:top*2)
                    .putFloat(mirror?(i<2?0:-75):mask?-3:3).putFloat(0).putFloat(0)
                    .putInt(mask?0xff1010ff:-1).putInt(mirror?Geometry.METAL:mask?12<<Geometry.EMISSION:0);
        }
        return 1;
    }
    private static void check(boolean ok,String reason) {
        if(!ok) throw new AssertionError(reason);
    }
    private static int red(int p) {return p&255;}
    private static int blue(int p) {return p>>>16&255;}
    private static int changed(Shot a,Shot b,int from,int to) {
        int[] x=images[a.ordinal()],y=images[b.ordinal()];
        int count=0;
        for(int i=W*from;i<W*to;i++) {
            if(Math.abs(red(x[i])-red(y[i]))>10 || Math.abs(blue(x[i])-blue(y[i]))>10) count++;
        }
        return count;
    }
    private static int limb(int[] pixels,int x) {
        for(int y=H/2;y>0;y--) {
            if(red(pixels[W*y+x])>180) return y;
        }
        return 0;
    }
    static void pixels(ByteBuffer src,int f,boolean sr) {
        var shot=Shot.values()[f];
        var data=images[f];
        src.asIntBuffer().get(data);
        int bottom=data[W*40+W/2],zenith=data[W*(H-8)+W/2],sunlit=0,peaks=0;
        for(int i=(H/2+12)*W;i<(H-1)*W;i++) {
            if(red(data[i])>145 && blue(data[i])>174) sunlit++;
            if(red(data[i])>62 && red(data[i])>red(data[i-W])+18 && red(data[i])>red(data[i+W])+18) peaks++;
        }
        int center=limb(data,W/2),edge=limb(data,30);
        System.out.printf("Orbit %s | cloud %08x sky %08x limb %d/%d bright %d peaks %d%n",
                shot,bottom,zenith,center,edge,sunlit,peaks);
        switch(shot) {
            case GROUND -> check(blue(zenith)>110,"Missing ground sky");
            case ENTER,FULL -> {
                Shot before=shot==Shot.ENTER?Shot.START:Shot.EXIT;
                int delta=changed(before,shot,0,H);
                System.out.printf("Transition %s | changed %d%n",shot,delta);
                check(delta<W*H/(sr?12:50),"Sky discontinuity at "+shot);
            }
            case SPACE -> {
                check(center>190 && center<240 && edge+12<center,"Planet curvature at Y=100000");
                check(red(bottom)>75 && red(zenith)<55 && peaks>30,"Cloud deck or stars missing");
            }
            case NIGHT -> check(red(bottom)<75 && blue(bottom)>red(bottom) && peaks>30,"Night above the clouds");
            case MID -> check(blue(zenith)>blue(images[Shot.SPACE.ordinal()][W*(H-8)+W/2])+35 && center>210,
                    "Atmosphere failed to thin with altitude");
            case NO_CLOUDS -> check(changed(Shot.SPACE,shot,0,150)>70000,"Cloud switch at altitude");
            case END -> check(sunlit>3000 && blue(bottom)>red(bottom) && red(bottom)>65,"End ring or cloud deck");
            case PAUSED,LOOP -> {
                if(!sr) check(Arrays.equals(images[Shot.END.ordinal()],data),"Frozen time or orbital period");
            }
            case MOVED -> {
                int moved=changed(Shot.END,shot,H/2,H);
                System.out.printf("Orbit drift | changed %d%n",moved);
                check(moved>800 && moved<65000,"Ring motion");
                if(!sr) check(changed(Shot.END,shot,0,150)==0,"Stationary clouds moved with rocks");
            }
            case CLEAR_END -> {
                check(changed(Shot.END,shot,0,150)>70000,"Cloud switch in End");
                if(!sr) check(changed(Shot.END,shot,H/2,H)==0,"Cloud switch removed ring");
            }
            case MASK -> {
                for(int i=50;i<H-50;i++) {
                    int p=data[i*W+W/2];
                    check(red(p)>blue(p)+80,"Background leaked through geometry");
                }
            }
            case MIRROR_MOVED -> check(changed(Shot.MIRROR,shot,0,H/2-10)>500,"Animated ring missing in reflection");
            case NETHER -> check(sunlit==0 && peaks==0 && Math.abs(red(bottom)-red(zenith))<4,"Orbital sky leaked into Nether");
            case RETURN -> {
                if(!sr) check(Arrays.equals(images[Shot.SPACE.ordinal()],data),"Stale state after dimension switch");
                else check(center>190 && center<240 && edge+12<center,"DLSS return to orbit");
            }
        }
    }
}
