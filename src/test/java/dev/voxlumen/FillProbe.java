package dev.voxlumen;

import java.nio.ByteBuffer;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.*;

/** Matched views with the same random sequence. Only the source, sky access
 * or fill strength changes. No metering or history conceals a light leak. */
final class FillProbe {
    private enum Shot {
        OFF, NORMAL, STRONG, NIGHT, WEAK, FAR, PANE_OFF, PANE_STRONG,
        CLOSED_POOL, OPEN_POOL, OPEN_POOL_STRONG, NIGHT_POOL, LAMP, SUBMERGED,
        CAVE_OFF, CAVE, CAVE_STRONG, CAVE_NIGHT, CAVE_CORNER, CAVE_PANE, CAVE_SKYLESS,
        WATER_DARK, WATER_SHALLOW, WATER_DEEP, WET_EYE, WET_EYE_OFF, WET_EYE_OPEN
    }
    static final int FRAMES=Shot.values().length;
    private static final int GRAY=0xff999999;
    private static double normal,pane,openWater,cave,shallow;

    static int mesh(Frame frame,int index) {
        Shot shot=Shot.values()[index];
        ByteBuffer scene=frame.sceneUpload.mapped;
        boolean night=shot==Shot.NIGHT || shot==Shot.NIGHT_POOL || shot==Shot.CAVE_NIGHT;
        int gain=switch(shot) {
            case OFF, PANE_OFF, OPEN_POOL, CAVE_OFF, WET_EYE_OFF -> 0;
            case NORMAL, NIGHT, CAVE, CAVE_NIGHT, CAVE_CORNER, CAVE_PANE, WATER_SHALLOW, WATER_DEEP,
                    WET_EYE, WET_EYE_OPEN -> 1;
            default -> 2;
        };
        scene.putFloat(108,0).putFloat(112,0).putFloat(116,night?-1:1).putFloat(120,0)
                .putFloat(124,1).putFloat(140,1).putInt(160,55).putInt(164,2).putInt(168,4<<8)
                .putLong(176,0).putLong(184,0).putFloat(Frame.EFFECTS+56,gain-1);
        var dst=frame.dynamicUpload.mapped.clear();
        var lights=new LightSet();
        if(shot.ordinal()>=Shot.CAVE_OFF.ordinal()) {
            // No sun, bounce, lamp, sky miss or exposure gain. Only the
            // receiver's interpolated ambient term can light this wall.
            scene.putInt(164,1).putFloat(124,0);
            if(shot==Shot.CAVE_SKYLESS)scene.putFloat(140,0);
            if(shot==Shot.CAVE_PANE) {
                wall(dst,-.65f,-1,GLASS|FULL_GLASS);
                wall(dst,-1.05f,-1,GLASS|FULL_GLASS);
            }
            if(shot.ordinal()>=Shot.WET_EYE.ordinal()) {
                // The eye is inside the curtain. The first interface leads to air.
                scene.putInt(172,CameraMedium.WATER.ordinal());
                if(shot!=Shot.WET_EYE_OPEN) {
                    frame.skyOcclusion=new SkyOcclusion();
                    frame.skyOcclusion.locate(new net.minecraft.world.phys.Vec3(8,8,8));
                    java.util.Arrays.fill(frame.skyOcclusion.lowest,64);
                }
            }
            if(shot.ordinal()>=Shot.WATER_DARK.ordinal())wall(dst,-.65f,-1,WATER|GLASS);
            wall(dst,shot==Shot.WATER_DEEP?-7:-2,shot==Shot.WATER_DARK?0xff000000:GRAY,
                    cornerMaterial(0,0,shot==Shot.CAVE_CORNER?0x6666:0xffff,0));
            LightingProbe.selfBox(dst,10,0xff000000,0);
        } else if(shot.ordinal()<Shot.CLOSED_POOL.ordinal()) {
            // The directly viewed wall is dark, but its first visible
            // reflector can carry daylight propagated from the entrance.
            boolean pane=shot==Shot.PANE_OFF || shot==Shot.PANE_STRONG;
            if(pane) {
                wall(dst,-.65f,-1,GLASS|FULL_GLASS);
                wall(dst,-1.05f,-1,GLASS|FULL_GLASS);
            }
            wall(dst,-2,GRAY,pane?210<<12:shot==Shot.WEAK?16<<12:0);
            LightingProbe.selfBox(dst,shot==Shot.FAR?24:6,GRAY,(shot==Shot.WEAK?16:210)<<12);
        } else {
            // Black out direct sunlight. Supply the sky signal on the free
            // water face to isolate scattering outside the near-field cache.
            boolean submerged=shot==Shot.SUBMERGED;
            boolean sky=shot==Shot.OPEN_POOL || shot==Shot.OPEN_POOL_STRONG || shot==Shot.NIGHT_POOL;
            float y=submerged?.5f:-.75f;
            scene.putFloat(20,0).putFloat(24,-1).putFloat(36,-1).putFloat(40,0);
            if(submerged)scene.putInt(172,CameraMedium.WATER.ordinal()).putFloat(Frame.WATER_OFFSET+28,y);
            int surface=cornerMaterial(WATER|GLASS,sky?0xf0f0f0f0:0,0);
            quad(dst,-1,surface,-6,y,-6,6,y,-6,6,y,6,-6,y,6);
            quad(dst,GRAY,0,-6,-4,-6,6,-4,-6,6,-4,6,-6,-4,6);
            LightingProbe.selfBox(dst,6,GRAY,submerged?210<<12:0);
            if(shot==Shot.LAMP)lights.add(new Light(0,-2,0,4,1,.4f,.1f,0),0,0,0);
        }
        lights.write(scene);
        return dst.position()/QUAD;
    }

    static void pixels(ByteBuffer rgba,int index) {
        Shot shot=Shot.values()[index];
        double r=0,g=0,b=0;
        for(int y=92;y<124;y++)for(int x=176;x<208;x++) {
            int pixel=rgba.getInt(4*(y*384+x));
            r+=pixel&255; g+=pixel>>>8&255; b+=pixel>>>16&255;
        }
        r/=1024; g/=1024; b/=1024;
        System.out.printf("Fill %-18s | mean RGB %.3f %.3f %.3f%n",shot,r,g,b);
        boolean valid=switch(shot) {
            case OFF, NIGHT, WEAK, FAR, CLOSED_POOL, SUBMERGED -> Math.max(r,Math.max(g,b))<1;
            case NORMAL -> {normal=r;yield r>15 && r<80 && r>b;}
            case STRONG -> r>normal+8 && r<150;
            case PANE_OFF -> {pane=r;yield true;}
            case PANE_STRONG -> Math.abs(r-pane)<1;
            case OPEN_POOL -> {openWater=g;yield g>10 && g>r;}
            case OPEN_POOL_STRONG -> Math.abs(g-openWater)<1;
            case NIGHT_POOL -> g<openWater*.2;
            case LAMP -> r>40 && r>b;
            case CAVE_OFF, CAVE_SKYLESS, WATER_DARK, WET_EYE_OFF, WET_EYE_OPEN -> Math.max(r,Math.max(g,b))<1;
            case CAVE -> {cave=g;yield g>8 && g<75 && r<=g && b>=g;}
            case CAVE_STRONG -> g>cave+5 && g<120;
            case CAVE_NIGHT -> Math.abs(g-cave)<1;
            case CAVE_CORNER -> g>0 && g<.8*cave;
            case CAVE_PANE -> g>.6*cave && g<=cave;
            case WATER_SHALLOW -> {shallow=g;yield g>.4*cave && g<cave && b>r;}
            case WATER_DEEP -> g>0 && g<.8*shallow && b>r;
            case WET_EYE -> g>.6*cave && g<cave && b>r;
        };
        if(!valid)throw new AssertionError("Unexpected daylight transport in "+shot);
    }
}
