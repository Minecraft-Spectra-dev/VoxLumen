package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.*;

/** The central rays end on a black wall parallel to the sun. Only light
 * in the medium can change their radiance; the lit floor is a separate control. */
final class VolumeProbe {
    private enum Shot {
        OFF, CLOSED, SUN, REPEAT, PAN, STRONG, DENSE, ISOTROPIC, NO_AIR, NO_SUN, LOW, HIGH, NEAR_WALL, HAND_VIEW,
        DISTANT, SHORT,
        MOON, NO_MOON, RED_GLASS, WINDOW, CLOUD, NO_CLOUD_SHADOW,
        LAMP, BEHIND_WALL, NO_LAMP, HELD, SKYLESS,
        WET_OFF, WET_SUN, WET_FILTER, WET_SUBMERGED, WET_ZERO, WET_MOON, WET_MOON_ZERO, WET_LAMP, WET_LAMP_ZERO,
        WET_CLEAR_POOL, WET_RED_POOL, WET_SOLID_POOL, WET_TINTED_POOL,
        FLASH_OFF, FLASH, MUTED_OFF, MUTED, BACKLIT, BACKLIT_HIGH
    }
    static final int FRAMES=Shot.values().length;
    private static final float[] SLITS={-20,-1.65f,-.92f,.35f,1.45f,2.6f,3.18f,4.45f,5.3f,20};
    private static final float[] CLOSED={-20,20};
    private static final Vec3 EYE=new Vec3(0,-2.2,0);
    private static final LightningPath BOLT=new LightningPath(817767L,164);
    private static int[] reference;
    private static double sunlight,water,flash,night,muted,center,backlit;
    private static double waterRed,sunRed,sunGreen;
    private static double poolRed,poolGreen,poolBlue;
    private static void check(boolean ok,String message) {
        if(!ok)throw new AssertionError("Volumetrics: "+message);
    }
    private static void plane(ByteBuffer b,float y,float a,float z,float c,float back,int rgb,int flags) {
        quad(b,rgb,flags,a,y,back, a,y,z, c,y,z, c,y,back);
    }
    static int mesh(Frame frame,int index,WaterPass pass,RenderSize size) {
        Shot shot=Shot.values()[index];
        boolean wet=shot.name().startsWith("WET_");
        boolean pool=shot.name().endsWith("_POOL");
        boolean distant=shot==Shot.DISTANT || shot==Shot.SHORT;
        boolean moon=shot==Shot.MOON || shot==Shot.NO_MOON || shot==Shot.WET_MOON || shot==Shot.WET_MOON_ZERO;
        boolean lamp=switch(shot) {
            case LAMP, BEHIND_WALL, NO_LAMP, HELD, SKYLESS, WET_LAMP, WET_LAMP_ZERO -> true;
            default -> false;
        };
        boolean quiet=shot==Shot.MUTED || shot==Shot.MUTED_OFF;
        boolean bolt=shot==Shot.FLASH || shot==Shot.FLASH_OFF || quiet;
        var props=ProbeSettings.baseline();
        props.setProperty("volumetricClouds",Boolean.toString(shot==Shot.CLOUD || shot==Shot.NO_CLOUD_SHADOW));
        props.setProperty("cloudCoverage","100");
        props.setProperty("cloudDensity","300");
        props.setProperty("cloudSpeed","0");
        props.setProperty("waterWaves","false");
        props.setProperty("denoise","0");
        props.setProperty("exposureTenths","20");
        if(lamp || bolt)props.setProperty("volumeSun","0");
        switch(shot) {
            case OFF, WET_OFF, WET_CLEAR_POOL, WET_RED_POOL, WET_SOLID_POOL, WET_TINTED_POOL ->
                    props.setProperty("volumetricLighting","false");
            case STRONG -> props.setProperty("volumeSun","200");
            case DENSE -> props.setProperty("volumeDensity","200");
            case ISOTROPIC -> props.setProperty("volumeAnisotropy","0");
            case SHORT -> props.setProperty("volumeDistance","8");
            case NO_AIR -> props.setProperty("volumeDensity","0");
            case NO_SUN -> props.setProperty("volumeSun","0");
            case LOW -> props.setProperty("volumeQuality","0");
            case HIGH, BACKLIT_HIGH -> props.setProperty("volumeQuality","2");
            case NO_CLOUD_SHADOW -> props.setProperty("volumeCloudShadows","0");
            case NO_MOON, WET_MOON_ZERO -> props.setProperty("volumeMoon","0");
            case NO_LAMP, WET_LAMP_ZERO -> props.setProperty("volumeLocal","0");
            case WET_ZERO -> props.setProperty("volumeWater","0");
            case FLASH_OFF, MUTED_OFF -> props.setProperty("volumeLightning","0");
        }
        var cfg=Config.parse(props);
        var view=frame.sceneUpload.mapped;
        float sx=moon?-.55f:.55f;
        view.putFloat(96,0).putFloat(108,0).putFloat(112,sx)
            .putFloat(116,Math.copySign((float)Math.sqrt(1-sx*sx),sx)).putFloat(120,0)
            .putFloat(140,shot==Shot.SKYLESS?0:1).putInt(164,1).putInt(Frame.FLAGS_OFFSET,View.flags(cfg))
            .putInt(172,(wet?CameraMedium.WATER:CameraMedium.AIR).ordinal());
        view.putLong(176,0).putLong(184,0).position(13*16);
        View.writeAtmosphere(view,EYE,0,cfg,shot!=Shot.SKYLESS);
        if(shot==Shot.REPEAT || shot==Shot.PAN)view.putFloat(108,1);
        if(shot==Shot.PAN)view.putFloat(96,.25f);
        view.position(Frame.HEADER);
        var b=frame.dynamicUpload.mapped.clear();
        if(shot==Shot.BACKLIT || shot==Shot.BACKLIT_HIGH) {
            // A dark wall six blocks away, with the sun just above it.
            // Only the air between eye and wall may contribute radiance.
            view.putFloat(112,0).putFloat(116,.5f).putFloat(120,-.8660254f);
            quad(b,0xff000000,0,-24,-4,-6,24,-4,-6,24,1.1f,-6,-24,1.1f,-6);
            return 1;
        }
        for(int x=-11;x<11;x++)for(int z=-10;z<1;z++)
            plane(b,-2.2f,x,z+1,x+1,z,((x+z)&1)==0?0xffb1b1b1:0xff999999,1<<EMISSION);
        float top=2.27f;
        float back=distant?-16:-9;
        quad(b,0xff000000,0,-24,-4,back,24,-4,back,24,top,back,-24,top,back);
        if(pool) {
            // Suppress shafts and look at a black underwater receiver. The
            // cached upward and oblique sky probes are the only illumination.
            int roof=switch(shot) {
                case WET_SOLID_POOL -> 0;
                case WET_RED_POOL -> Geometry.glass("red_stained_glass")|FULL_GLASS;
                case WET_TINTED_POOL -> Geometry.glass("tinted_glass")|FULL_GLASS;
                default -> GLASS|FULL_GLASS;
            };
            plane(b,3,-48,48,48,-48,-1,roof);
            if(roof!=0)plane(b,4,-48,48,48,-48,-1,roof);
        } else if(!bolt) {
            float near=distant?-10:-4.25f,far=distant?-14:-5.75f;
            plane(b,top,-20,4,20,near,0xff383838,1<<EMISSION);
            plane(b,top,-20,far,20,-20,0xff383838,1<<EMISSION);
            float[] edges=shot==Shot.CLOSED || lamp?CLOSED:SLITS;
            for(int i=0;i<edges.length;i+=2)
                plane(b,top,edges[i],near,edges[i+1],far,0xff383838,1<<EMISSION);
        } else {
            frame.lightning=new Lightning();
            frame.lightning.add(BOLT,new Vec3(12,-2,-3),quiet?-1:1);
        }
        if(shot==Shot.NEAR_WALL)wall(b,-3,0xff000000,0);
        if(shot==Shot.RED_GLASS)plane(b,top+.01f,-12,-4.2f,12,-5.8f,-1,GLASS|(15<<GLASS_COLOR));
        if(shot==Shot.WINDOW) {
            wall(b,1,0xff000000,0); // Keep reflected sky out of the glass transmission measurement.
            wall(b,-1,-1,GLASS|FULL_GLASS);
            wall(b,-1.07f,-1,GLASS|FULL_GLASS);
        }
        if(lamp) {
            var emitters=new LightSet();
            emitters.add(shot==Shot.HELD ? BlockLights.source("torch",14,.12f,0,-.18f,0) :
                    BlockLights.source("torch",14,0,.37f,shot==Shot.BEHIND_WALL?-10:-4.5f,0),0,0,0);
            emitters.write(view);
        }
        if(wet) {
            plane(b,2.2f,-20,8,20,-15,-1,GLASS|WATER);
            if(shot==Shot.WET_FILTER || shot==Shot.WET_SUBMERGED) {
                // The camera rays under test are always below the two interfaces.
                float level=shot==Shot.WET_FILTER?top+.02f:1.65f;
                int glass=Geometry.glass("block/red_stained_glass");
                plane(b,level,-20,8,20,-15,-1,glass);
                plane(b,level+.125f,-20,8,20,-15,-1,glass);
            }
            pass.map.invalidate();
            if(pass.map.begin(EYE.x,EYE.y,EYE.z))WaterChecks.patch(pass.map,false,false);
            pass.prepare(frame,EYE,size,index,cfg.water(),true,true,true,null);
            check(pass.sun()!=moon,"Daylight cache "+shot);
            check(pass.scatter()==(shot==Shot.WET_SUN || shot==Shot.WET_FILTER || shot==Shot.WET_SUBMERGED ||
                    shot==Shot.WET_MOON || shot==Shot.WET_LAMP),
                    "Water scatter state "+shot);
        }
        int quads=b.position()/QUAD;
        if(shot==Shot.PAN)for(int i=0;i<b.position();i+=STRIDE)b.putFloat(i,b.getFloat(i)-.25f);
        if(shot==Shot.HAND_VIEW)wall(b,-.15f,0xff000000,DYNAMIC|HAND);
        return quads;
    }

    static void pixels(ByteBuffer image,ByteBuffer guides,RenderSize size,int index,Reconstruction mode) {
        Shot shot=Shot.values()[index];
        int[] data=new int[W*H];
        image.asIntBuffer().get(data);
        int width=size.width(),height=size.height();
        double red=0,green=0,blue=0,peak=0,moment=0;
        int samples=0;
        for(int y=height*2/5;y<height*3/5;y++)for(int x=width/8;x<width*7/8;x++) {
            int offset=16*(x+y*width);
            double r=Float.float16ToFloat(guides.getShort(offset));
            double g=Float.float16ToFloat(guides.getShort(offset+2));
            double b=Float.float16ToFloat(guides.getShort(offset+4));
            check(Double.isFinite(r+g+b) && Math.min(r,Math.min(g,b))>=0,"Invalid radiance");
            red+=r;green+=g;blue+=b;peak=Math.max(peak,g);samples++;
            moment+=g*(x+.5)/width;
        }
        double centroid=moment/Math.max(green,1e-9);
        red/=samples; green/=samples; blue/=samples;
        System.out.printf("Volume %-16s | HDR mean %.7f %.7f %.7f peak G %.7f%n",shot,red,green,blue,peak);
        switch(shot) {
            case OFF, CLOSED, NO_AIR, NO_SUN, NO_MOON, NO_LAMP, BEHIND_WALL, NEAR_WALL, HAND_VIEW, SHORT ->
                    check(peak<.00001,"Leak or disabled effect "+shot);
            case SUN -> {
                check(green>.00035 && peak>green*1.8,"No distinct sun shafts");
                int lit=0;
                for(int i=0;i<W*H/4;i++)if((data[i]>>8&255)>140)lit++;
                check(lit>W*H/100,"Missing illuminated floor");
                sunlight=green;
                center=centroid;
                reference=data;
            }
            case REPEAT -> check(green==sunlight && (mode!=Reconstruction.NATIVE || Arrays.equals(reference,data)),
                    "Static view shimmer");
            case STRONG -> check(Math.abs(green/sunlight-2)<.02,"Sun strength");
            case PAN -> check(center-centroid>.008 && center-centroid<.034,"Shafts did not follow the world");
            case DENSE -> check(green>sunlight*1.6 && green<sunlight*2,"Air density");
            case ISOTROPIC -> check(green>sunlight*1.15,"Air phase function");
            case DISTANT -> check(green>.0002,"Shafts missing past eight blocks");
            case LOW, HIGH -> check(Math.abs(green/sunlight-1)<.22,"Quality changed energy");
            case MOON -> check(blue>red*1.8 && green>.00005 && green<sunlight,"Moon color or power");
            case RED_GLASS -> check(red>green*3 && blue<red*.3,"Stained glass transmission");
            case WINDOW -> check(green>sunlight*.6 && green<sunlight*1.2,"Glass did not preserve the air behind it");
            case CLOUD -> check(green<sunlight*.85,"Clouds did not shadow the medium");
            case NO_CLOUD_SHADOW -> check(Math.abs(green/sunlight-1)<.01,"Cloud shadow slider");
            case LAMP, HELD, SKYLESS -> check(red>blue*2 && green>.0002,"Missing warm local light "+shot);
            case WET_OFF -> {water=green;waterRed=red;}
            case WET_SUN -> {
                sunGreen=green-water;
                sunRed=red-waterRed;
                check(sunGreen>.001 && sunRed>.0001,"Sunlight missing in water");
            }
            case WET_FILTER, WET_SUBMERGED -> check(Math.abs((red-waterRed)/sunRed-.72)<.12 &&
                    Math.abs((green-water)/sunGreen-.032)<.06,"Water beam dye "+shot);
            case WET_ZERO -> check(green==water,"Water slider did not disable shafts");
            case WET_MOON -> night=green;
            case WET_MOON_ZERO -> check(night>green+.00004,"Underwater moonlight");
            case WET_LAMP -> check(green>water+.001,"Underwater lamp");
            case WET_LAMP_ZERO -> check(green<=water+.00005,"Underwater local slider");
            case WET_CLEAR_POOL -> {
                poolRed=red;poolGreen=green;poolBlue=blue;
                check(red>.001 && green>.01 && blue>.01,"Missing sky through clear glass");
            }
            case WET_RED_POOL -> check(Math.abs(red/poolRed-.72)<.08 && green/poolGreen<.06 &&
                    blue/poolBlue<.06,"Water sky did not retain dye");
            case WET_SOLID_POOL, WET_TINTED_POOL -> check(Math.max(red,Math.max(peak,blue))<.00001,
                    "Sky entered a covered pool "+shot);
            case FLASH_OFF -> flash=blue;
            case FLASH -> check(blue>flash+.0002,"Lightning did not illuminate the air");
            // Hidden flashes retain the dim discharge itself.
            case MUTED_OFF -> muted=blue;
            case MUTED -> check(blue==muted && blue<.00001,"Hidden lightning still scattered");
            case BACKLIT -> {
                backlit=green;
                check(green>.0001 && peak<.025,"Clear air washed out a nearby silhouette");
            }
            case BACKLIT_HIGH -> check(peak<.025 && Math.abs(green/backlit-1)<.15,"Backlight depends on air quality");
        }
        switch(shot) {
            case OFF, SUN, MOON, RED_GLASS, LAMP, WET_SUN, WET_MOON, WET_LAMP, FLASH ->
                    save("volumetric",shot,data,mode);
        }
    }
}
