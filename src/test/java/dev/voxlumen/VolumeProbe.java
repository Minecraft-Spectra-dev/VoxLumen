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
        DISTANT, SHORT, SLIT, SLIT_STEP, GRAZING, SUN_5, SUN_10, SUN_15, GAP_25, GAP_50, GAP_80, GAP_100,
        OPEN_AIR, HIGH_AIR, SIDE_WALL, SUN_WALL,
        MOON, NO_MOON, RED_GLASS, WINDOW, CLOUD, NO_CLOUD_SHADOW,
        DYES_GAP, DYES_JOIN, DYES_REVERSED, DYES_WALL, DYES_TINTED,
        SKY_CLEAR, LOW_START, LOW_LATER, HIGH_START, HIGH_LATER, BOTH_START, BOTH_STORM,
        LAMP, BEHIND_WALL, NO_LAMP, HELD, HELD_LEFT, HELD_RIGHT, SKYLESS,
        MIX_COOL, MIX_WARM, MIX_REVERSED, MIX_BLOCKED, MIX_DENSE,
        WET_OFF, WET_SUN, WET_FILTER, WET_SUBMERGED, WET_ZERO, WET_MOON, WET_MOON_ZERO, WET_LAMP, WET_LAMP_ZERO,
        WET_CLEAR_POOL, WET_RED_POOL, WET_SOLID_POOL, WET_TINTED_POOL,
        FLASH_OFF, FLASH, MUTED_OFF, MUTED, BACKLIT, BACKLIT_HIGH, SUNSET_WALL
    }
    static final int FRAMES=Shot.values().length;
    private static final float[] SLITS={-20,-1.65f,-.92f,.35f,1.45f,2.6f,3.18f,4.45f,5.3f,20};
    private static final float[] CLOSED={-20,20};
    private static final Vec3 EYE=new Vec3(0,-2.2,0);
    private static final LightningPath BOLT=new LightningPath(817767L,164);
    private static int[] reference;
    private static double sunlight,water,flash,night,muted,center,backlit,slit,openAir,sideWall,gap;
    private static double waterRed,sunRed,sunGreen;
    private static double poolRed,poolGreen,poolBlue;
    private static double clearAir,clearGround,startAir,held;
    private static double clearR,clearB,mixR,mixG,mixB,dyeR,dyeG,dyeB;
    private static void check(boolean ok,String message) {
        if(!ok)throw new AssertionError("Volumetrics: "+message);
    }
    private static void plane(ByteBuffer b,float y,float a,float z,float c,float back,int rgb,int flags) {
        quad(b,rgb,flags,a,y,back, a,y,z, c,y,z, c,y,back);
    }
    // Keep the projected window in view as the sun skims the horizon.
    private record Opening(double height,double distance,double center,double width,float gap) {
        double slope() {return Math.sqrt(1-height*height)/height;}
        static Opening at(Shot shot) {
            double h=switch(shot) {
                case GRAZING -> .18;
                case SUN_5 -> Math.sin(Math.toRadians(5));
                case SUN_10 -> Math.sin(Math.toRadians(10));
                case SUN_15 -> Math.sin(Math.toRadians(15));
                default -> 0;
            };
            if(h>0)return new Opening(h,5,shot==Shot.GRAZING?11.9:2.27*Math.sqrt(1-h*h)/h-.5,1.1,1.5f);
            float gap=switch(shot) {
                case GAP_25 -> .25f;
                case GAP_50 -> .5f;
                case SLIT, SLIT_STEP, GAP_80 -> .8f;
                case GAP_100 -> 1;
                default -> 0;
            };
            if(gap==0)return null;
            double z=shot==Shot.SLIT?21.9:shot==Shot.SLIT_STEP?21.85:24;
            return new Opening(Math.sqrt(1-.55*.55),z,3.6,4.4,gap);
        }
    }
    // A flat receiver and the air in front of a black wall see nearly the
    // same patch of cloud. A dimmer sun should dim both in the same frame.
    private static int cloudScene(Frame frame,Shot shot) {
        boolean upper=shot==Shot.HIGH_START || shot==Shot.HIGH_LATER;
        boolean both=shot==Shot.BOTH_START || shot==Shot.BOTH_STORM;
        var props=ProbeSettings.baseline();
        props.setProperty("volumetricClouds",Boolean.toString(shot!=Shot.SKY_CLEAR));
        props.setProperty("cloudShadows","100");
        props.setProperty("volumeCloudShadows","100");
        props.setProperty("cloudSpeed","100");
        props.setProperty("highClouds",Boolean.toString(upper || both));
        props.setProperty("cloudCoverage",upper?"1":"56");
        props.setProperty("highCloudCoverage","64");
        props.setProperty("highCloudDensity","180");
        props.setProperty("cloudHeight","300");
        props.setProperty("cloudThickness","120");
        props.setProperty("highCloudGap","800");
        props.setProperty("volumeQuality","0");
        props.setProperty("denoise","0");
        var cfg=Config.parse(props);
        var v=frame.sceneUpload.mapped;
        int time=switch(shot) {
            case LOW_LATER -> 75;
            case HIGH_LATER -> 87;
            case BOTH_STORM -> 48;
            default -> 0;
        };
        float rain=shot==Shot.BOTH_STORM?.44f:0;
        v.putFloat(96,0).putFloat(108,time==0?0:1).putFloat(112,.55f).putFloat(116,.83516465f)
            .putFloat(120,0).putFloat(124,1-rain).putFloat(Frame.WEATHER_OFFSET,rain)
            .putFloat(Frame.WEATHER_OFFSET+4,rain*.6f).putInt(164,1).putInt(Frame.FLAGS_OFFSET,View.flags(cfg))
            .putLong(176,0).putLong(184,0).position(13*16);
        View.writeAtmosphere(v,new Vec3(0,64,0),time,cfg,true);
        if(upper)v.putLong(Frame.VIEW_BYTES-64,0); // Hold the lower wind still.
        v.position(Frame.HEADER);
        var b=frame.dynamicUpload.mapped.clear();
        wall(b,-9,0xff000000,0);
        plane(b,-2.2f,-20,1,20,-12,0xffababab,0);
        return 2;
    }
    static int mesh(Frame frame,int index,WaterPass pass,RenderSize size) {
        Shot shot=Shot.values()[index];
        if(shot.ordinal()>=Shot.SKY_CLEAR.ordinal() && shot.ordinal()<=Shot.BOTH_STORM.ordinal())
            return cloudScene(frame,shot);
        Opening opening=Opening.at(shot);
        boolean wet=shot.name().startsWith("WET_");
        boolean pool=shot.name().endsWith("_POOL");
        boolean distant=shot==Shot.DISTANT || shot==Shot.SHORT;
        boolean moon=shot==Shot.MOON || shot==Shot.NO_MOON || shot==Shot.WET_MOON || shot==Shot.WET_MOON_ZERO;
        boolean lamp=switch(shot) {
            case LAMP, BEHIND_WALL, NO_LAMP, HELD, HELD_LEFT, HELD_RIGHT, SKYLESS,
                    MIX_COOL, MIX_WARM, MIX_REVERSED, MIX_BLOCKED, MIX_DENSE, WET_LAMP, WET_LAMP_ZERO -> true;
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
        if(shot.name().startsWith("MIX_"))props.setProperty("volumeQuality","0");
        if(shot.name().startsWith("DYES_"))props.setProperty("glassTintStrength","100");
        switch(shot) {
            case OFF, WET_OFF, WET_CLEAR_POOL, WET_RED_POOL, WET_SOLID_POOL, WET_TINTED_POOL ->
                    props.setProperty("volumetricLighting","false");
            case SUNSET_WALL -> {
                props.setProperty("volumeQuality","0");
                props.setProperty("volumeSun","150");
                props.setProperty("volumeDensity","190");
                props.setProperty("volumeAnisotropy","50");
                props.setProperty("volumeDistance","32");
            }
            case STRONG -> props.setProperty("volumeSun","200");
            case DENSE -> props.setProperty("volumeDensity","200");
            case ISOTROPIC -> props.setProperty("volumeAnisotropy","0");
            case SHORT -> props.setProperty("volumeDistance","8");
            case NO_AIR -> props.setProperty("volumeDensity","0");
            case NO_SUN -> props.setProperty("volumeSun","0");
            case LOW, SIDE_WALL, SUN_WALL -> props.setProperty("volumeQuality","0");
            case HIGH, BACKLIT_HIGH -> props.setProperty("volumeQuality","2");
            case NO_CLOUD_SHADOW -> props.setProperty("volumeCloudShadows","0");
            case NO_MOON, WET_MOON_ZERO -> props.setProperty("volumeMoon","0");
            case NO_LAMP, WET_LAMP_ZERO -> props.setProperty("volumeLocal","0");
            case WET_ZERO -> props.setProperty("volumeWater","0");
            case FLASH_OFF, MUTED_OFF -> props.setProperty("volumeLightning","0");
        }
        if(opening!=null)props.setProperty("volumeQuality","0");
        var cfg=Config.parse(props);
        var view=frame.sceneUpload.mapped;
        float sx=moon?-.55f:.55f;
        view.putFloat(96,0).putFloat(108,0).putFloat(112,sx)
            .putFloat(116,Math.copySign((float)Math.sqrt(1-sx*sx),sx)).putFloat(120,0)
            .putFloat(140,shot==Shot.SKYLESS?0:1).putInt(164,1).putInt(Frame.FLAGS_OFFSET,View.flags(cfg))
            .putInt(172,(wet?CameraMedium.WATER:CameraMedium.AIR).ordinal());
        view.putLong(176,0).putLong(184,0).position(13*16);
        Vec3 eye=switch(shot) {
            case OPEN_AIR -> new Vec3(0,64,0);
            case HIGH_AIR -> new Vec3(0,1264,0);
            default -> EYE;
        };
        View.writeAtmosphere(view,eye,0,cfg,shot!=Shot.SKYLESS);
        if(shot==Shot.REPEAT || shot==Shot.PAN)view.putFloat(108,1);
        if(shot==Shot.PAN)view.putFloat(96,.25f);
        view.position(Frame.HEADER);
        var b=frame.dynamicUpload.mapped.clear();
        if(shot==Shot.OPEN_AIR || shot==Shot.HIGH_AIR) {
            quad(b,0xff000000,0,-24,-6,-6,24,-6,-6,24,6,-6,-24,6,-6);
            return 1;
        }
        if(shot==Shot.SIDE_WALL || shot==Shot.SUN_WALL) {
            float horizontal=(float)Math.sqrt(1-.42*.42);
            boolean back=shot==Shot.SUN_WALL;
            view.putFloat(112,back?0:horizontal).putFloat(116,.42f).putFloat(120,back?-horizontal:0);
            quad(b,0xff000000,0,-24,-6,-6,24,-6,-6,24,0,-6,-24,0,-6);
            return 1;
        }
        if(opening!=null) {
            view.putFloat(112,(float)Math.sqrt(1-opening.height*opening.height)).putFloat(116,(float)opening.height);
            float back=opening.distance<10?-9:shot==Shot.SLIT_STEP?-39.95f:-40;
            float near=(float)(-opening.distance+.5*opening.gap),far=(float)(-opening.distance-.5*opening.gap);
            float left=(float)(opening.center-.5*opening.width),right=(float)(opening.center+.5*opening.width);
            quad(b,0xff000000,0,-64,-32,back,64,-32,back,64,32,back,-64,32,back);
            plane(b,2.27f,-64,4,64,near,0xff000000,0);
            plane(b,2.27f,-64,far,64,-64,0xff000000,0);
            plane(b,2.27f,-64,near,left,far,0xff000000,0);
            plane(b,2.27f,right,near,64,far,0xff000000,0);
            return 5;
        }
        if(shot==Shot.SUNSET_WALL) {
            // A ridge below a low sun at the far end of the Low preset air grid.
            view.putFloat(112,0).putFloat(116,.20f).putFloat(120,-(float)Math.sqrt(.96));
            quad(b,0xff000000,0,-64,-16,-32,64,-16,-32,64,5,-32,-64,5,-32);
            return 1;
        }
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
        if(shot.name().startsWith("DYES_")) {
            int red=Geometry.glass("red_stained_glass"),blue=Geometry.glass("light_blue_stained_glass");
            boolean reverse=shot==Shot.DYES_REVERSED;
            plane(b,top+.05f,-20,4,20,-20,-1,reverse?blue:red);
            if(shot==Shot.DYES_GAP) {
                plane(b,top+.15f,-20,4,20,-20,-1,red);
                plane(b,top+.25f,-20,4,20,-20,-1,blue);
            } else {
                int join=red|GLASS_JOIN|((blue>>>GLASS_COLOR)<<12);
                if(shot==Shot.DYES_TINTED)join=Geometry.glass("tinted_glass")|GLASS_JOIN|(15<<12);
                plane(b,top+.15f,-20,4,20,-20,-1,join);
            }
            plane(b,top+.35f,-20,4,20,-20,-1,reverse?red:blue);
            if(shot==Shot.DYES_WALL)plane(b,top+.45f,-20,4,20,-20,0xff000000,0);
        }
        if(shot==Shot.WINDOW) {
            wall(b,1,0xff000000,0); // Keep reflected sky out of the glass transmission measurement.
            wall(b,-1,-1,GLASS|FULL_GLASS);
            wall(b,-1.07f,-1,GLASS|FULL_GLASS);
        }
        if(lamp) {
            var emitters=new LightSet();
            if(shot.name().startsWith("MIX_")) {
                float dz=shot==Shot.MIX_BLOCKED?-10:-4.5f;
                float dy=shot==Shot.MIX_COOL?-.0125f:.0125f;
                Light warm=new Light(0,1.5f+dy,dz,5,1,.08f,.02f,0);
                Light cool=new Light(0,-1.5f+dy,dz,5,.02f,.11f,1,0);
                emitters.add(shot==Shot.MIX_REVERSED?cool:warm,0,0,0);
                int n=shot==Shot.MIX_DENSE?14:1;
                for(int j=0;j<n;j++) {
                    double angle=2*Math.PI*(j+.5)/n;
                    float radius=n==1?1.25f:1.5f;
                    emitters.add(new Light(radius*(float)Math.cos(angle),radius*(float)Math.sin(angle),dz,
                            5,.18f,.82f,.21f,0),0,0,0);
                }
                emitters.add(shot==Shot.MIX_REVERSED?warm:cool,0,0,0);
            } else if(shot==Shot.HELD || shot==Shot.HELD_LEFT || shot==Shot.HELD_RIGHT) {
                float x=shot==Shot.HELD_LEFT?-.2f:shot==Shot.HELD_RIGHT?.2f:.12f;
                emitters.add(BlockLights.source("torch",14,x,0,-.18f,0),0,0,0);
            } else emitters.add(BlockLights.source("torch",14,0,.37f,shot==Shot.BEHIND_WALL?-10:-4.5f,0),0,0,0);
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

    // Project the center of the roof opening onto each scanline. A lit
    // average alone cannot distinguish a continuous shaft from bright dots.
    private static double shaftCore(ByteBuffer guides,int w,int h,Shot shot) {
        Opening opening=Opening.at(shot);
        double slope=opening.slope(),z=opening.distance,center=opening.center,width=opening.width;
        double sum=0, dark=0, weakest=Double.MAX_VALUE;
        // At five degrees the shaft spans nearly the full field of view.
        // Compare nearby scanlines so the phase lobe is not mistaken for a gap.
        int rows=0;
        double previous=0;
        for(int y=h*43/100;y<h*57/100;y++) {
            double dy=((y+.5)*2/h-1)*.675;
            double core=0, edge=0;
            int count=0, outside=0;
            for(int x=0;x<w;x++) {
                double dx=((x+.5)*2/w-1)*1.2;
                double distance=Math.abs(dx*z+(2.27-dy*z)*slope-center)/width;
                double g=Float.float16ToFloat(guides.getShort(16*(y*w+x)+2));
                if(distance<.2) {core+=g;count++;}
                if(distance>1.1 && distance<1.5) {edge+=g;outside++;}
            }
            check(count>0 && outside>0,"Aperture outside probe view");
            core/=count;
            if(shot==Shot.SUN_5 && rows>0)
                check(Math.min(core,previous)>.68*Math.max(core,previous),"Discontinuous grazing light");
            previous=core;
            dark+=edge/outside;
            weakest=Math.min(weakest,core);
            sum+=core;
            rows++;
        }
        double mean=sum/rows;
        check(mean>.0001 && weakest>(shot==Shot.SUN_5?.30:.55)*mean,
                "Broken or missing light shaft "+shot+" min/mean "+weakest/mean);
        check(dark<sum*.02,"Excess light outside the opening "+shot+" dark "+dark/sum);
        return mean;
    }

    private static double greenPatch(ByteBuffer guides,int w,int h,int y0,int y1) {
        double sum=0;
        int count=0;
        for(int y=h*y0/720;y<h*y1/720;y++)for(int x=w*530/1280;x<w*750/1280;x++) {
            sum+=Float.float16ToFloat(guides.getShort((y*w+x)*16+2));
            count++;
        }
        return sum/count;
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
            case OFF, CLOSED, NO_AIR, NO_SUN, NO_MOON, NO_LAMP, BEHIND_WALL, NEAR_WALL, HAND_VIEW, SHORT,
                    DYES_TINTED, DYES_WALL, MIX_BLOCKED ->
                    check(peak<.00001,"Leak or disabled effect "+shot);
            case SUN -> {
                check(green>.00035 && peak>green*1.8,"No distinct sun shafts");
                int lit=0;
                for(int i=0;i<W*H/4;i++)if((data[i]>>8&255)>140)lit++;
                check(lit>W*H/100,"Missing illuminated floor");
                sunlight=green;
                clearR=red;
                clearB=blue;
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
            case SLIT -> slit=shaftCore(guides,width,height,shot);
            case SLIT_STEP -> check(Math.abs(shaftCore(guides,width,height,shot)/slit-1)<.04,
                    "Small forward step changed narrow shaft energy");
            case GRAZING, SUN_5, SUN_10, SUN_15 -> shaftCore(guides,width,height,shot);
            case GAP_25, GAP_50, GAP_80, GAP_100 -> {
                double energy=shaftCore(guides,width,height,shot)/Opening.at(shot).gap;
                if(shot!=Shot.GAP_25)check(Math.abs(energy/gap-1)<.10,"Narrow aperture energy "+shot);
                gap=energy;
            }
            case SIDE_WALL, SUN_WALL -> {
                double core=0;
                for(int y=height*296/720;y<height*356/720;y++)
                    for(int x=width*510/1280;x<width*770/1280;x++)
                        core+=Float.float16ToFloat(guides.getShort((y*width+x)*16+2));
                if(shot==Shot.SIDE_WALL)sideWall=core;
                else check(core/sideWall>13 && core/sideWall<17,"Forward lobe "+core/sideWall);
            }
            case OPEN_AIR -> {check(green>.0001,"Missing clear air");openAir=green;}
            case HIGH_AIR -> check(Math.abs(green/openAir-Math.exp(-1))<.025,"Air density at altitude");
            case LOW, HIGH -> check(Math.abs(green/sunlight-1)<.22,"Quality changed energy");
            case MOON -> check(blue>red*1.8 && green>.00005 && green<sunlight,"Moon color or power");
            case RED_GLASS -> check(red>green*3 && blue<red*.3,"Stained glass transmission");
            case DYES_GAP -> {
                // Red and light blue, two interfaces each. The palette stores sqrt(linear).
                check(Math.abs(red/clearR-.06944)<.004 && Math.abs(green/sunlight-.01774)<.002 &&
                        Math.abs(blue/clearB-.02161)<.002,"Incorrect double filter");
                dyeR=red;dyeG=green;dyeB=blue;
            }
            case DYES_REVERSED, DYES_JOIN -> check(Math.abs(red/dyeR-1)<.01 && Math.abs(green/dyeG-1)<.01 &&
                    Math.abs(blue/dyeB-1)<.01,"Glass interface changed transmitted color "+shot);
            case WINDOW -> check(green>sunlight*.6 && green<sunlight*1.2,"Glass did not preserve the air behind it");
            case CLOUD -> check(green<sunlight*.85,"Clouds did not shadow the medium");
            case NO_CLOUD_SHADOW -> check(Math.abs(green/sunlight-1)<.01,"Cloud shadow slider");
            case SKY_CLEAR -> {
                clearAir=greenPatch(guides,width,height,320,400);
                clearGround=greenPatch(guides,width,height,60,148);
                check(clearAir>.0001 && clearGround>.1,"Dark clear-sky reference");
            }
            case LOW_START, LOW_LATER, HIGH_START, HIGH_LATER, BOTH_START, BOTH_STORM -> {
                double air=greenPatch(guides,width,height,320,400)/clearAir;
                double ground=greenPatch(guides,width,height,60,148)/clearGround;
                check(Math.abs(air-ground)<.035,"Cloud shadow out of sync "+shot+" "+air+" vs "+ground);
                if(shot==Shot.LOW_START || shot==Shot.HIGH_START || shot==Shot.BOTH_START)startAir=air;
                else check(air>0 && air<startAir-.06,"No moving shadow "+shot+" "+air+" vs "+startAir);
            }
            case LAMP, HELD, SKYLESS -> check(red>blue*2 && green>.0002,"Missing warm local light "+shot);
            case HELD_LEFT -> {check(green>.0002,"Hand light lost");held=green;}
            case HELD_RIGHT -> check(Math.abs(green/held-1)<.025,"Unbalanced hand light");
            case MIX_COOL, MIX_WARM, MIX_REVERSED, MIX_DENSE -> {
                double r=0,g=0,b=0;
                int n=0;
                for(int y=height/2-5;y<height/2+5;y++)for(int x=width/2-5;x<width/2+5;x++) {
                    int i=16*(y*width+x);
                    r+=Float.float16ToFloat(guides.getShort(i));
                    g+=Float.float16ToFloat(guides.getShort(i+2));
                    b+=Float.float16ToFloat(guides.getShort(i+4));
                    n++;
                }
                r/=n;g/=n;b/=n;
                if(shot==Shot.MIX_DENSE)check(g>mixG*6 && r>mixR && b>mixB,"Lost dense sources");
                else {
                    check(Math.min(r,Math.min(g,b))>.001,"Missing light in mixed illumination "+shot);
                    if(shot!=Shot.MIX_COOL) {
                        double limit=shot==Shot.MIX_WARM?.04:.002;
                        check(Math.abs(r/mixR-1)<limit && Math.abs(g/mixG-1)<limit &&
                                Math.abs(b/mixB-1)<limit,"Light selection popped "+shot);
                    }
                    mixR=r;mixG=g;mixB=b;
                }
            }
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
            case SUNSET_WALL -> check(green>.0001 && peak<.025 && red>green && green>blue,
                    "Sunset scatter obscured the ridge or lost the warm beam");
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
