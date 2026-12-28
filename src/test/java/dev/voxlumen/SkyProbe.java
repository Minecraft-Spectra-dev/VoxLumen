package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import static dev.voxlumen.AtmosphereProbe.H;
import static dev.voxlumen.AtmosphereProbe.W;

/** Compare atmosphere controls with shafts, clouds and screen-space glare disabled. */
final class SkyProbe {
    private enum Shot {
        CLEAR, THIN, DENSE, SIMPLE, MONO, NO_HALO, NO_FOG, THICK_FOG,
        SUNLIT, MOONLIT, DARK, BRIGHT_NIGHT
    }
    static final int FRAMES=Shot.values().length;
    private static int clearUpper,clearRing,clearOuter,clearHorizon,clearFog,day,night,nightSky;

    static int mesh(Frame frame,int index) {
        Shot shot=Shot.values()[index];
        var p=ProbeSettings.baseline();
        p.setProperty("volumetricLighting","false");
        p.setProperty("volumetricClouds","false");
        p.setProperty("lensFlare","0");
        p.setProperty("bloomStrength","0");
        p.setProperty("atmosphere","true");
        p.setProperty("fogDensity","100");
        p.setProperty("skySaturation","100");
        p.setProperty("sunHalo","100");
        p.setProperty("nightBrightness","100");
        switch(shot) {
            case THIN -> p.setProperty("volumeDensity","0");
            case DENSE -> p.setProperty("volumeDensity","300");
            case SIMPLE -> p.setProperty("atmosphere","false");
            case MONO -> p.setProperty("skySaturation","0");
            case NO_HALO -> p.setProperty("sunHalo","0");
            case NO_FOG -> p.setProperty("fogDensity","0");
            case THICK_FOG -> p.setProperty("fogDensity","200");
            case DARK -> p.setProperty("nightBrightness","0");
            case BRIGHT_NIGHT -> p.setProperty("nightBrightness","200");
        }
        var cfg=Config.parse(p);
        var scene=frame.sceneUpload.mapped;
        scene.putFloat(108,0).putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET,View.flags(cfg));
        scene.putLong(176,0).putLong(184,0);
        // The projection in GpuSmoke.header puts a slope of .45 at row 450.
        // Turn the sun (or moon) behind the camera to illuminate the same card.
        float z=-1f/(float)Math.sqrt(1+.45*.45);
        float y=-.45f*z;
        switch(shot) {
            case SUNLIT -> { y=.6f; z=.8f; }
            case MOONLIT, DARK, BRIGHT_NIGHT -> { y=-.6f; z=-.8f; }
        }
        scene.putFloat(Frame.SUN_OFFSET,0).putFloat(Frame.SUN_OFFSET+4,y).putFloat(Frame.SUN_OFFSET+8,z);
        scene.position(13*16);
        View.writeAtmosphere(scene,new Vec3(0,70,0),0,cfg,true);
        scene.position(Frame.HEADER);
        var vertices=frame.dynamicUpload.mapped.clear();
        // Equidistant black cards isolate the effect of sky access on haze.
        // A near white card measures the incident sun or moon independently.
        for(int side=0;side<2;side++)for(int i=0;i<4;i++)
            vertices.putFloat(15*side+(i==0||i==3?-15:0)).putFloat(i<2?-16:16).putFloat(-106)
                    .putFloat(0).putFloat(0).putInt(0xff000000).putInt(side==0?240<<12:0);
        for(int i=0;i<4;i++) vertices.putFloat(i==0||i==3?-1:1).putFloat(i<2?-2.8f:-1.25f).putFloat(-6)
                .putFloat(0).putFloat(0).putInt(-1).putInt(0);
        return 3;
    }

    private static int red(int p) { return p&255; }
    private static int green(int p) { return p>>8&255; }
    private static int blue(int p) { return p>>16&255; }
    private static void check(boolean ok,String message) {
        if(!ok)throw new AssertionError(message);
    }
    static void pixels(int[] data,int index) {
        Shot shot=Shot.values()[index];
        int upper=data[(H-30)*W+W/4],horizon=data[(H/2+3)*W+W/4];
        int sun=450*W+W/2;
        int disc=red(data[sun]),ring=red(data[sun+20]),outer=red(data[sun+80]);
        int fog=green(data[H/2*W+W/2-20]),cave=green(data[H/2*W+W/2+20]);
        int card=green(data[(H/2-130)*W+W/2]);
        System.out.printf("Sky %s | upper %08x horizon %08x sun R %d/%d/%d fog G %d cave G %d card G %d%n",
                shot,upper,horizon,disc,ring,outer,fog,cave,card);
        check(cave<3,"Distance haze leaked into an unlit cave");
        switch(shot) {
            case CLEAR -> {
                check(disc>ring && ring>outer+22,"Missing radial solar glow");
                check(fog>20 && fog<green(horizon),"Distant card outside the fog gradient");
                clearUpper=upper; clearRing=ring; clearOuter=outer; clearHorizon=horizon; clearFog=fog;
            }
            case THIN -> check(blue(upper)>blue(clearUpper)/2 && green(upper)<green(clearUpper)-18 && fog<3
                    && disc>ring && ring>outer+22,"Zero local haze must retain the solar disc and aureole");
            case DENSE -> check(green(upper)>green(clearUpper)+18 && green(horizon)<green(clearHorizon)-10,
                    "Atmospheric optical thickness ignored when light shafts are disabled");
            case SIMPLE, NO_HALO -> check(ring<clearRing-25 && disc>clearRing && (shot==Shot.SIMPLE || outer<clearOuter-4),
                    "Sky or halo switch removed the disc or retained its glow");
            case MONO -> check(Math.abs(red(upper)-blue(upper))<=2 && Math.abs(green(upper)-red(upper))<=2,
                    "Atmospheric saturation did not reach neutral");
            case NO_FOG -> check(fog<3 && upper==clearUpper,"Fog disable affected the sky or left distance haze");
            case THICK_FOG -> check(fog>clearFog+12 && upper==clearUpper,"Fog density did not narrow the clear range");
            case SUNLIT -> {
                day=card;
                // Sample clear sky well outside the test cards. A downward
                // miss must fade gradually instead of repeating the same row.
                int tangent=green(data[H/2*W+W/4]);
                int below=green(data[(H/2-140)*W+W/4]);
                int near=green(data[(H/2-4)*W+W/4]);
                int above=green(data[(H/2+4)*W+W/4]);
                check(tangent>below+6 && Math.abs(above-near)<=3,"Sky discontinuity or flat lower hemisphere");
            }
            case MOONLIT -> {
                check(card>4 && card<day/2 && green(horizon)<green(clearHorizon)/3,"Moonlight too bright or absent");
                night=card; nightSky=green(horizon);
            }
            case DARK -> check(card<3 && green(horizon)<3,"Night light persisted at zero gain");
            case BRIGHT_NIGHT -> check(card>night+8 && green(horizon)>nightSky+5,"Night gain ignored by surfaces or sky");
        }
    }
}
