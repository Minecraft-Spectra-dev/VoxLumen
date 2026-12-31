package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import static dev.voxlumen.AtmosphereProbe.H;
import static dev.voxlumen.AtmosphereProbe.W;

/** Compare atmosphere controls with shafts, clouds and screen-space glare disabled. */
final class SkyProbe {
    private enum Shot {
        CLEAR, THIN, DENSE, SIMPLE, MONO, NO_HALO, BANKS, THICK_FOG, SEA,
        SHELTERED, NO_FOG, NO_COVER, BELOW_LAYER, ABOVE_LAYER,
        SUNLIT, MOONLIT, DARK, BRIGHT_NIGHT, NOON, BARE_NOON, AFTERGLOW,
        DUSK_SEA, NIGHT_SEA
    }
    static final int FRAMES=Shot.values().length;
    private static int clearUpper,clearRing,clearOuter,clearHorizon,bankFog,day,night,nightSky,daySea;

    static int mesh(Frame frame,int index) {
        Shot shot=Shot.values()[index];
        var p=ProbeSettings.baseline();
        p.setProperty("volumetricLighting","false");
        p.setProperty("volumetricClouds","false");
        p.setProperty("lensFlare","0");
        p.setProperty("bloomStrength","0");
        p.setProperty("atmosphere","true");
        switch(shot) {
            case BANKS, THICK_FOG, NO_FOG, NO_COVER, BELOW_LAYER, ABOVE_LAYER -> p.setProperty("fogMode","1");
            case SEA, SHELTERED, DUSK_SEA, NIGHT_SEA -> p.setProperty("fogMode","2");
        }
        p.setProperty("fogCoverage","100");
        p.setProperty("fogHeight","60");
        p.setProperty("fogThickness","40");
        p.setProperty("fogDensity","100");
        p.setProperty("skySaturation","100");
        p.setProperty("sunHalo","100");
        p.setProperty("nightBrightness","100");
        switch(shot) {
            case THIN -> p.setProperty("volumeDensity","0");
            case DENSE -> p.setProperty("volumeDensity","300");
            case SIMPLE -> p.setProperty("atmosphere","false");
            case MONO -> p.setProperty("skySaturation","0");
            case NO_HALO, BARE_NOON -> p.setProperty("sunHalo","0");
            case NO_FOG -> p.setProperty("fogDensity","0");
            case NO_COVER -> p.setProperty("fogCoverage","0");
            case BELOW_LAYER -> p.setProperty("fogHeight","90");
            case ABOVE_LAYER -> p.setProperty("fogHeight","0");
            case THICK_FOG -> p.setProperty("fogDensity","200");
            case DARK, NIGHT_SEA -> p.setProperty("nightBrightness","0");
            case BRIGHT_NIGHT -> p.setProperty("nightBrightness","200");
        }
        if(shot==Shot.NOON || shot==Shot.BARE_NOON)p.setProperty("toneMap","REINHARD");
        var cfg=Config.parse(p);
        var scene=frame.sceneUpload.mapped;
        scene.putFloat(108,0).putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET,View.flags(cfg));
        scene.putLong(176,0).putLong(184,0);
        // The projection in GpuSmoke.header puts a slope of .45 at row 450.
        // Turn the sun (or moon) behind the camera to illuminate the same card.
        float z=-1f/(float)Math.sqrt(1+.45*.45);
        float y=-.45f*z;
        switch(shot) {
            case AFTERGLOW, DUSK_SEA -> { y=-.137f; z=-(float)Math.sqrt(1-y*y); }
            case SUNLIT -> { y=.6f; z=.8f; }
            case MOONLIT, DARK, BRIGHT_NIGHT, NIGHT_SEA -> { y=-.6f; z=-.8f; }
            case NOON, BARE_NOON -> {
                // Look straight up at a focal length of 4000 pixels. A
                // 0.53 degree disc spans 37 pixels at this magnification.
                y=1; z=0;
                scene.putFloat(12,.12f).putFloat(20,0).putFloat(24,1).putFloat(28,.0675f)
                     .putFloat(36,1).putFloat(40,0);
            }
        }
        scene.putFloat(Frame.SUN_OFFSET,0).putFloat(Frame.SUN_OFFSET+4,y).putFloat(Frame.SUN_OFFSET+8,z);
        scene.position(13*16);
        View.writeAtmosphere(scene,new Vec3(0,70,0),0,cfg,true);
        if(shot==Shot.SHELTERED) {
            frame.skyOcclusion=new SkyOcclusion();
            frame.skyOcclusion.locate(new Vec3(0,70,0));
        }
        scene.position(Frame.HEADER);
        var vertices=frame.dynamicUpload.mapped.clear();
        // Equidistant black cards isolate the effect of sky access on haze.
        // A near white card measures the incident sun or moon independently.
        for(int side=0;side<2;side++)for(int i=0;i<4;i++)
            vertices.putFloat(15*side+(i==0||i==3?-15:0)).putFloat(i<2?-16:16).putFloat(-106)
                    .putFloat(0).putFloat(0).putInt(0xff000000).putInt(side==0?240<<12:0);
        for(int i=0;i<4;i++) vertices.putFloat(i==0||i==3?-1:1).putFloat(i<2?-2.8f:-1.25f).putFloat(-6)
                .putFloat(0).putFloat(0).putInt(-1).putInt(0);
        if(shot==Shot.SEA) {
            // A short path across the horizon must not inherit the far
            // exit plane's rapidly changing depth spacing.
            for(int i=0;i<4;i++)vertices.putFloat(i==0||i==3?2:5).putFloat(i<2?-1:1).putFloat(-7)
                    .putFloat(0).putFloat(0).putInt(0xff000000).putInt(240<<12);
            return 4;
        }
        return 3;
    }

    private static int red(int p) { return p&255; }
    private static int green(int p) { return p>>8&255; }
    private static int blue(int p) { return p>>16&255; }
    private static void check(boolean ok,String message) {
        if(!ok)throw new AssertionError(message);
    }
    private static void noon(int[] data,boolean halo) {
        int mid=H/2*W+W/2,center=data[mid],limb=data[mid+17],outside=data[mid+20];
        // At the zenith the aureole should be symmetric with the camera
        // effects off. The halo slider must not change the disc's extent.
        int low=255,high=0;
        for(int i=0;i<96;i++) {
            double angle=i*(2*Math.PI/96);
            int x=W/2+(int)Math.floor(42*Math.cos(angle));
            int y=H/2+(int)Math.floor(42*Math.sin(angle));
            int value=green(data[y*W+x]);
            low=Math.min(low,value);
            high=Math.max(high,value);
        }
        System.out.printf("Noon halo %b | center %08x limb %08x outside %08x halo G %d..%d%n",
                halo,center,limb,outside,low,high);
        check(blue(center)>235 && blue(center)>blue(limb)+2 && blue(limb)>220
                && Math.abs(red(limb)-blue(limb))<12,"Missing neutral disc or gradual limb darkening");
        check(green(limb)>green(outside)+8 && high-low<5,"Wrong disc extent or radial streaks");
        check(halo ? green(outside)>high+5 && low>175 : high<140,"Solar halo control");
    }
    static void pixels(int[] data,int index) {
        Shot shot=Shot.values()[index];
        if(shot==Shot.NOON || shot==Shot.BARE_NOON) {
            noon(data,shot==Shot.NOON);
            return;
        }
        int upper=data[(H-30)*W+W/4],horizon=data[(H/2+3)*W+W/4];
        int sun=450*W+W/2;
        int disc=red(data[sun]),ring=red(data[sun+20]),outer=red(data[sun+80]);
        int fog=green(data[H/2*W+W/2-20]),cave=green(data[H/2*W+W/2+20]);
        int card=green(data[(H/2-130)*W+W/2]);
        System.out.printf("Sky %s | upper %08x horizon %08x sun R %d/%d/%d fog G %d cave G %d card G %d%n",
                shot,upper,horizon,disc,ring,outer,fog,cave,card);
        if(shot==Shot.SHELTERED)check(cave<3 && fog>bankFog,"Fog leaked into a cave or vanished at its exit");
        else check(Math.abs(cave-fog)<=5,"Surface shadow punched a hole in outdoor fog");
        switch(shot) {
            case CLEAR -> {
                check(disc>ring && ring>outer+22,"Missing radial solar glow");
                check(fog<3,"Fog persisted with fog mode off");
                clearUpper=upper; clearRing=ring; clearOuter=outer; clearHorizon=horizon;
            }
            case THIN -> check(blue(upper)>blue(clearUpper)/2 && green(upper)<green(clearUpper)-18 && fog<3
                    && disc>ring && ring>outer+22,"Zero local haze must retain the solar disc and aureole");
            case DENSE -> check(green(upper)>green(clearUpper)+18 && green(horizon)<green(clearHorizon)-10,
                    "Atmospheric optical thickness ignored when light shafts are disabled");
            case SIMPLE, NO_HALO -> check(ring<clearRing-25 && disc>clearRing && (shot==Shot.SIMPLE || outer<clearOuter-4),
                    "Sky or halo switch removed the disc or retained its glow");
            case MONO -> check(Math.abs(red(upper)-blue(upper))<=2 && Math.abs(green(upper)-red(upper))<=2,
                    "Atmospheric saturation did not reach neutral");
            case BANKS -> {
                check(fog>20 && fog<green(horizon),"Fog banks missing on sky-lit geometry with shafts disabled");
                check(horizon!=clearHorizon,"Fog missed sky rays inside the layer");
                bankFog=fog;
            }
            case THICK_FOG -> {
                check(fog>bankFog+12,"Higher density did not increase extinction");
            }
            case SEA -> {
                check(fog>bankFog+12 && Math.abs(fog-green(horizon))<22,
                        "Sea of clouds did not obscure distant cards");
                double peak=0;
                for(int y=H/2-12;y<=H/2+12;y++) {
                    int curvature=0;
                    for(int x=W/2+160;x<W/2+200;x++) {
                        int i=y*W+x;
                        curvature+=2*green(data[i])-green(data[i-4*W])-green(data[i+4*W]);
                    }
                    peak=Math.max(peak,Math.abs(curvature)/80.);
                }
                System.out.printf("Near fog | peak row deviation %.3f%n",peak);
                check(peak<3 && green(data[H/2*W+W/2+180])>4,"Missing or banded foreground fog");
                daySea=fog;
            }
            case DUSK_SEA -> check(fog>0 && fog<daySea/2,"Fog missed diffuse twilight or retained direct sunlight");
            case NIGHT_SEA -> check(fog<3,"Fog remained luminous with night light off");
            case NO_FOG, NO_COVER -> check(fog<3 && upper==clearUpper && horizon==clearHorizon,
                    "An empty layer altered the terrain or sky");
            case BELOW_LAYER -> check(fog<3 && upper!=clearUpper,"Fog below its configured base or missing overhead");
            case ABOVE_LAYER -> check(fog<3 && upper==clearUpper && horizon==clearHorizon,
                    "Fog leaked above its configured ceiling");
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
            case AFTERGLOW -> {
                // The center is occupied by the paired haze cards.
                check(red(horizon)>green(horizon)+20 && green(horizon)>blue(horizon)+12,
                        "Late twilight lost the orange band at the horizon");
                check(green(upper)<32 && blue(upper)>red(upper),"Upper sky remained bright after sunset");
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
