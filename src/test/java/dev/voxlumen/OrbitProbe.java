package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.world.phys.Vec3;

/** Offscreen sky probes use a level camera. Row zero is the bottom of the view. */
final class OrbitProbe {
    private enum Shot {
        GROUND, START, ENTER, EXIT, FULL, SPACE, NIGHT, MID, NO_CLOUDS, END, PAUSED, MOVED, LOOP, CLEAR_END,
        MASK, MIRROR, MIRROR_MOVED, RING_OFF, FINE, SUBPIXEL, GROUND_LIT, GROUND_FIGHT, WALL_LIT, WALL_FIGHT,
        SKY_FIGHT, SKY_RECOVERY, CLOSE, CLOSE_REPEAT, CLOSE_SHIFT, CLOSE_OFF, NETHER, RETURN
    }
    static final int W=960,H=540,FRAMES=Shot.values().length;
    private static final int[][] images=new int[FRAMES][W*H];

    static int mesh(Frame frame,int f) {
        Shot shot=Shot.values()[f];
        boolean end=switch(shot) {
            case END,PAUSED,MOVED,LOOP,CLEAR_END,MASK,MIRROR,MIRROR_MOVED,RING_OFF,FINE,SUBPIXEL,
                    GROUND_LIT,GROUND_FIGHT,WALL_LIT,WALL_FIGHT,SKY_FIGHT,SKY_RECOVERY,
                    CLOSE,CLOSE_REPEAT,CLOSE_SHIFT,CLOSE_OFF -> true;
            default -> false;
        };
        boolean sky=!end && shot!=Shot.NETHER;
        int start=Config.parse(ProbeSettings.baseline()).clouds().ceiling()+640;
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
            case CLOSE,CLOSE_REPEAT,CLOSE_SHIFT,CLOSE_OFF -> 1693;
            default -> 3;
        };
        var props=ProbeSettings.baseline();
        props.setProperty("cloudSpeed","0");
        props.setProperty("shadowBlurStrength","0");
        if(shot==Shot.NO_CLOUDS || shot==Shot.CLEAR_END) props.setProperty("volumetricClouds","false");
        var scene=frame.sceneUpload.mapped;
        scene.putFloat(108,0).putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET,1<<8);
        float y=shot==Shot.NIGHT?-1:1;
        if(end) View.writeEndLight(scene.position(Frame.SUN_OFFSET));
        else scene.position(Frame.SUN_OFFSET).putFloat(0).putFloat(y).putFloat(0)
                .putFloat(sky?1:0).putFloat(Frame.SKY_OFFSET+12,sky?1:0);
        View.writeAtmosphere(scene.position(13*16),new Vec3(.5,h,.5),time,Config.parse(props),sky,end);
        boolean mask=shot==Shot.MASK,mirror=shot==Shot.MIRROR || shot==Shot.MIRROR_MOVED;
        boolean floor=shot==Shot.GROUND_LIT || shot==Shot.GROUND_FIGHT;
        boolean wall=shot==Shot.WALL_LIT || shot==Shot.WALL_FIGHT;
        if(shot==Shot.RING_OFF || shot==Shot.FINE)scene.putFloat(Frame.EFFECTS+48,shot==Shot.RING_OFF?-1:1);
        if(shot==Shot.GROUND_FIGHT || shot==Shot.WALL_FIGHT || shot==Shot.SKY_FIGHT)
            scene.putFloat(Frame.EFFECTS+52,.32f);
        if(shot==Shot.SKY_RECOVERY)scene.putFloat(Frame.EFFECTS+52,.32f*EndSky.deathWeight(100,0));
        if(shot.ordinal()>=Shot.CLOSE.ordinal() && shot.ordinal()<=Shot.CLOSE_OFF.ordinal()) {
            // The near side of the belt fills the frame at this 33-degree
            // vertical field of view. Fixed orbit phase isolates the silhouette.
            double yaw=Math.toRadians(-136),pitch=Math.toRadians(-32);
            float x=(float)Math.sin(yaw),z=(float)Math.cos(yaw);
            float c=(float)Math.cos(pitch),s=(float)Math.sin(pitch);
            float t=(float)Math.tan(Math.toRadians(16.5));
            scene.position(0).putFloat(-z).putFloat(0).putFloat(-x).putFloat(t*W/H)
                .putFloat(-x*s).putFloat(c).putFloat(z*s).putFloat(t)
                .putFloat(-x*c).putFloat(-s).putFloat(z*c);
            if(shot==Shot.CLOSE_SHIFT)scene.putFloat(176,.125f);
            if(shot==Shot.CLOSE_OFF)scene.putFloat(Frame.EFFECTS+48,-1);
        }
        if(shot==Shot.SUBPIXEL)scene.putFloat(176,.125f);
        if(wall)scene.putInt(Frame.PATH_DEPTH_OFFSET,2);
        scene.position(Frame.HEADER);
        var dst=frame.dynamicUpload.mapped.clear();
        // A white floor isolates direct starlight, while the wall facing away
        // from the star sees only the diffuse sky on its second bounce.
        for(int i=0;i<4;i++) {
            float side=i==0 || i==3?-1:1;
            float top=i<2?-1:1;
            dst.putFloat(side*(mirror || floor?90:1)).putFloat(mirror || floor?-1:top*2)
                    .putFloat(mirror || floor?(i<2?0:-75):mask || wall?-3:3).putFloat(0).putFloat(0)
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
    private static long receiver(Shot shot,int base) {
        int[] data=images[shot.ordinal()];
        long total=0;
        for(int y=base;y<base+H/6;y++)for(int x=W*2/5;x<W*3/5;x++) {
            int v=data[y*W+x];
            total+=red(v)+blue(v);
        }
        return total;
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
            case RING_OFF -> {
                check(changed(Shot.END,shot,H/2,H)>3000,"End ring switch");
                if(!sr)check(changed(Shot.END,shot,0,150)==0,"Ring switch changed cloud deck");
            }
            case FINE -> {
                if(!sr)check(changed(Shot.END,shot,H/2,H)>100,"Missing extra asteroid detail");
            }
            case SUBPIXEL -> {
                if(sr)break;
                int[] original=images[Shot.END.ordinal()];
                int jumps=0;
                for(int i=W*(H/2);i<W*H;i++)
                    if(Math.abs(red(original[i])-red(data[i]))>80 || Math.abs(blue(original[i])-blue(data[i]))>80)jumps++;
                int shifted=changed(Shot.END,shot,H/2,H);
                System.out.printf("One eighth pixel | changed %d jumps %d%n",shifted,jumps);
                check(shifted>25 && jumps*4<shifted,"Subpixel sky movement caused abrupt silhouette changes");
            }
            case GROUND_FIGHT,WALL_FIGHT -> {
                boolean ground=shot==Shot.GROUND_FIGHT;
                int row=ground?H/10:H*2/5;
                long lit=receiver(ground?Shot.GROUND_LIT:Shot.WALL_LIT,row),fight=receiver(shot,row);
                check(fight>0 && fight<lit*.83,"Weak dragon response on "+shot);
            }
            case SKY_RECOVERY -> {
                long lit=receiver(Shot.END,H*2/3),fight=receiver(Shot.SKY_FIGHT,H*2/3),mid=receiver(shot,H*2/3);
                check(fight>0 && fight<lit*.8 && fight<mid && mid<lit,"End sky did not recover during dragon death");
            }
            case CLOSE_REPEAT -> {
                if(!sr)check(Arrays.equals(images[Shot.CLOSE.ordinal()],data),"Frozen asteroid material moved");
            }
            case CLOSE_SHIFT -> {
                if(sr)break;
                int[] fixed=images[Shot.CLOSE.ordinal()];
                int jumps=0;
                for(int i=0;i<W*H;i++)
                    if(Math.abs(red(fixed[i])-red(data[i]))>80 || Math.abs(blue(fixed[i])-blue(data[i]))>80)jumps++;
                int shifted=changed(Shot.CLOSE,shot,0,H);
                System.out.printf("Close rocks | changed %d jumps %d%n",shifted,jumps);
                check(shifted>100 && 4*jumps<shifted,"Close asteroid edges shimmer under subpixel motion");
            }
            case CLOSE_OFF -> check(changed(Shot.CLOSE,shot,H/2,H)>5000,"Missing near asteroid field");
            case NETHER -> check(sunlit==0 && peaks==0 && Math.abs(red(bottom)-red(zenith))<4,"Orbital sky leaked into Nether");
            case RETURN -> {
                if(!sr) check(Arrays.equals(images[Shot.SPACE.ordinal()],data),"Stale state after dimension switch");
                else check(center>190 && center<240 && edge+12<center,"DLSS return to orbit");
            }
        }
    }
}
