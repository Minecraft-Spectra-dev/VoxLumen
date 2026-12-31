package dev.voxlumen;

import java.nio.ByteBuffer;
import static dev.voxlumen.Config.AutoExposure.*;
import static dev.voxlumen.Geometry.*;

/** Known linear HDR levels and a deterministic clock, independent of GPU or host frame rate. */
final class ExposureProbe {
    private record Shot(int millis,int light,Config.AutoExposure mode,int tenths) {}
    private static final Shot[] shots={
        new Shot(0,1,OFF,0), new Shot(100,1,HISTOGRAM,0),
        new Shot(200,1,HISTOGRAM,10), new Shot(300,1,HISTOGRAM,-10),
        new Shot(400,1,HISTOGRAM,0), // small highlight
        new Shot(500,1,HISTOGRAM,0), // bright first-person hand
        new Shot(600,6,OFF,0), new Shot(700,6,HISTOGRAM,0),
        new Shot(800,1,HISTOGRAM,0), new Shot(950,1,HISTOGRAM,0), // 100 + 150 ms
        new Shot(1050,1,OFF,0), new Shot(1150,6,HISTOGRAM,0),
        new Shot(1400,1,HISTOGRAM,0), // same transition in a single step
        new Shot(1550,6,HISTOGRAM,0), new Shot(1650,1,OFF,0),
        new Shot(1750,0,HISTOGRAM,0), new Shot(1850,0,OFF,0),
        new Shot(1950,15,HISTOGRAM,0),
        new Shot(2050,1,HIGHLIGHT_PRIORITY,0), // isolated hot pixels
        new Shot(2150,1,OFF,0), new Shot(2250,1,HIGHLIGHT_PRIORITY,0), // small saturated window
        new Shot(2350,1,CENTER_WEIGHTED,0), new Shot(2450,1,OFF,0), // day, reset
        new Shot(2550,1,CENTER_WEIGHTED,0), new Shot(2650,1,CENTER_WEIGHTED,10), // night, manual +1
        new Shot(2750,1,OFF,0), new Shot(2850,1,HISTOGRAM,0), // enclosed room
        new Shot(2950,1,HISTOGRAM,10), new Shot(3050,1,HISTOGRAM,0), // bias, then weak skylight
        new Shot(3150,1,HISTOGRAM,0), new Shot(3250,1,HISTOGRAM,0), // approach the opening
        new Shot(3350,1,OFF,0), new Shot(3450,1,HISTOGRAM,0), // low clear sun
        new Shot(3550,1,HISTOGRAM,10), new Shot(3650,1,OFF,0),
        new Shot(3750,1,HISTOGRAM,0), new Shot(3850,1,OFF,0), // sunset
        new Shot(3950,1,HISTOGRAM,0) // same card under overcast skies
    };
    private static final Config.AutoExposure[] modes=Config.AutoExposure.values();
    private static final int CENTER=shots.length, EDGE=CENTER+modes.length;
    static final int FRAMES=EDGE+modes.length;
    private static final double[] ev=new double[FRAMES];
    private static final int[] gray=new int[FRAMES];

    private static Shot shot(int f) {
        if(f<CENTER) return shots[f];
        return new Shot(shots[CENTER-1].millis+(f-CENTER+1)*100,f<EDGE?1:4,modes[(f-CENTER)%modes.length],0);
    }
    static boolean enabled(int frame) { return shot(frame).mode!=OFF; }
    static long time(int frame) { return shot(frame).millis*1_000_000L; }
    private static void quad(ByteBuffer dst,float left,float right,float z,int flags) {
        for(int i=0;i<4;i++) dst.putFloat(i==0||i==3?left:right).putFloat(i<2?-4:4).putFloat(z)
                .putFloat(0).putFloat(0).putInt(-1).putInt(flags);
    }
    static int mesh(Frame frame,int f) {
        var shot=shot(f);
        var props=ProbeSettings.baseline();
        props.setProperty("autoExposure",shot.mode.name());
        props.setProperty("exposureTenths",Integer.toString(shot.tenths));
        props.setProperty("toneMap","LINEAR");
        var config=Config.parse(props);
        // Invalidate reprojection like a sharp turn. Exposure must still adapt over time.
        var scene=frame.sceneUpload.mapped;
        scene.putFloat(108,0).putFloat(140,0).putInt(164,1).putInt(Frame.FLAGS_OFFSET,View.flags(config));
        // The same dim, emissive card with the sun or moon tangent to it.
        // Compare with the skyless case above and reset adaptation between runs.
        if(f>=21 && f<=30) {
            scene.putFloat(Frame.SKY_OFFSET+12,1).putFloat(Frame.SUN_OFFSET,0)
                    .putFloat(Frame.SUN_OFFSET+4,f==21 || f>=25?1:-1).putFloat(Frame.SUN_OFFSET+8,0);
        }
        if(f>=31 && f<CENTER) {
            float height=f==35?0:.215f;
            scene.putFloat(Frame.SKY_OFFSET+12,1).putFloat(Frame.SUN_OFFSET,(float)Math.sqrt(1-height*height))
                    .putFloat(Frame.SUN_OFFSET+4,height).putFloat(Frame.SUN_OFFSET+8,0)
                    .putFloat(Frame.SUN_OFFSET+12,f==37?0:1);
        }
        if(f>=25 && f<=30) {
            var sky=new SkyOcclusion();
            sky.locate(new net.minecraft.world.phys.Vec3(8,8,8));
            sky.eyeSky=Math.max(0,f-27);
            frame.skyOcclusion=sky;
        }
        View.writeGrading(scene.position(13*16),config.grading());
        scene.position(Frame.HEADER);
        var dst=frame.dynamicUpload.mapped.clear();
        if(f>=CENTER) {
            // Identical distribution: 25% dark subject, 55% midtones, 20% bright window.
            // Move the subject from the crosshair to the left edge without changing its size.
            quad(dst,-5,5,-3,4<<EMISSION);
            float left=f<EDGE?-.6f:-2.4f;
            quad(dst,left,left+1.2f,-2,1<<EMISSION);
            quad(dst,1.44f,3,-2,10<<EMISSION);
            return 3;
        }
        quad(dst,-5,5,-3,shot.light<<EMISSION);
        if(f==4) quad(dst,1.86f,1.98f,-2,15<<EMISSION);
        if(f==5) quad(dst,.08f,1,-.5f,DYNAMIC|HAND|(15<<EMISSION));
        if(f==18 || f==20) {
            float radius=f==18?.012f:.12f; // 0.5% or 5% of the field of view
            quad(dst,1.92f-radius,1.92f+radius,-2,10<<EMISSION);
            for(int i=0;i<4;i++) dst.putInt(QUAD+i*STRIDE+20,0xff4020ff);
            return 2;
        }
        return f==4?2:1;
    }
    private static void check(boolean condition,String detail) {
        if(!condition) throw new AssertionError("Exposure: "+detail);
    }
    static void pixels(ByteBuffer src,int f) {
        var shot=shot(f);
        int center=src.getInt(0);
        gray[f]=center&255;
        check((center>>>24)==255 && Math.abs(gray[f]-((center>>>8)&255))<=2
                && Math.abs(gray[f]-((center>>>16)&255))<=2,"non-neutral output");
        double gain=shot.mode==OFF?1:src.getFloat(12);
        ev[f]=Math.log(gain)/Math.log(2);
        System.out.printf("Exposure %d | %s | light %d | auto %.3f EV | bias %.1f EV | gray %d%n",
                f,shot.mode,shot.light,ev[f],shot.tenths*.1,gray[f]);
        // Check the actual pixels, including the fixed display scale and exactly one manual gain.
        double linear=.96*5.5*Math.pow(shot.light/15.,2)*gain*Math.pow(2,shot.tenths*.1);
        double srgb=linear<.0031308?linear*12.92:1.055*Math.pow(linear,1/2.4)-.055;
        check(Math.abs(255*Math.min(srgb,1)-gray[f])<4,"incorrect displayed gain at frame "+f);
        if(f>=CENTER) {
            if(shot.mode==HIGHLIGHT_PRIORITY) check((src.getInt(8)&255)<247,"window clipped");
            if(f==FRAMES-1) compareModes();
            return;
        }
        switch(f) {
            case 1 -> check(ev[f]>1.5 && gray[f]>gray[0]+25,"dark scene not lifted");
            case 2,3,4,5 -> {
                check(Math.abs(ev[f]-ev[1])<.02,"feedback, bright outlier or hand affected metering");
                if(f>=4) check((src.getInt(8)&255)>245,"missing highlight or hand");
            }
            case 7 -> check(ev[f]<-1 && gray[f]<gray[6]-40,"bright scene not reduced");
            case 9 -> check(ev[7]<ev[8] && ev[8]<ev[9] && ev[9]<ev[1]-.5,"abrupt dark adaptation");
            case 10,14 -> check(Math.abs(gray[f]-gray[0])<=2,"disabled mode retained history");
            case 11 -> check(Math.abs(ev[f]-ev[7])<.001,"stale history on re-enable");
            case 12 -> check(Math.abs(ev[f]-ev[9])<.001,"frame-rate dependent response");
            case 13 -> check(Math.abs(ev[f]-(ev[7]+ev[12])*.5)<.001,"bright adaptation half-life");
            case 15 -> check(Math.abs(ev[f]-2.5)<.001 && gray[f]<=1,"black frame or upper bound");
            case 17 -> check(Math.abs(ev[f]+2)<.001,"lower bound");
            case 18 -> check(Math.abs(ev[f]-ev[1])<.02,"hot pixels reduced highlight-priority exposure");
            case 20 -> check(ev[f]<-1 && (src.getInt(8)&255)<247,"small saturated window clipped");
            case 21 -> check(Math.abs(ev[f]-ev[1])<.02,"daytime auto exposure limited");
            case 22 -> check(Math.abs(gray[f]-gray[0])<=2,"fixed exposure changed at night");
            case 23 -> check(Math.abs(ev[f]-1)<.001 && gray[f]<gray[21]-8,"night auto exposure washed out the card");
            case 24 -> check(Math.abs(ev[f]-ev[23])<.001 && gray[f]>gray[23]+12,"manual night compensation ignored");
            case 25 -> check(Math.abs(gray[f]-gray[0])<=2,"fixed exposure changed in a closed room");
            case 26 -> check(Math.abs(ev[f])<.001 && Math.abs(gray[f]-gray[25])<=2,"sealed room lost contrast");
            case 27 -> check(Math.abs(ev[f]-ev[26])<.001 && gray[f]>gray[26]+8,"manual room compensation ignored");
            case 28,29,30 -> check(ev[f]>ev[f-1] && ev[f]-ev[f-1]<.5,"abrupt adaptation at the cave entrance");
            case 32 -> check(ev[f]>=0 && ev[f]<.4 && gray[f]<gray[21]-15,"backlit terrain overexposed");
            case 33 -> check(Math.abs(ev[f]-ev[32])<.001 && gray[f]>gray[32]+10,"manual sunset compensation ignored");
            case 35 -> check(ev[f]>ev[32]+.75 && ev[f]<ev[21],"sunset ceiling did not adapt");
            case 37 -> check(Math.abs(ev[f]-ev[1])<.02,"overcast card retained clear-sky ceiling");
        }
    }
    private static void compareModes() {
        double average=ev[CENTER+LOG_AVERAGE.ordinal()],histogram=ev[CENTER+HISTOGRAM.ordinal()];
        double weighted=ev[CENTER+CENTER_WEIGHTED.ordinal()],spot=ev[CENTER+SPOT.ordinal()];
        check(ev[CENTER+HIGHLIGHT_PRIORITY.ordinal()]<average-.5,"highlight protection");
        check(average+.15<histogram && histogram+.15<weighted && weighted+.5<spot,"metering modes indistinguishable");
        check(Math.abs(spot-ev[1])<.02 && ev[EDGE+SPOT.ordinal()]<-.5,"spot missed the subject");
        check(Math.abs(average-ev[EDGE+LOG_AVERAGE.ordinal()])<.04,"log average depends on subject position");
        check(weighted>ev[EDGE+CENTER_WEIGHTED.ordinal()]+.5,"missing center weighting");
    }
}
