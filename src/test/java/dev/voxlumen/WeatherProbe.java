package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.world.phys.Vec3;
import static dev.voxlumen.Geometry.*;

/** Real Vulkan output. The lower half sees water reflecting a row of emissive pillars. */
final class WeatherProbe {
    static final int FRAMES=40;
    private static final int W=384,H=216;
    private static final int[][] output=new int[FRAMES][W*H];

    static int mesh(Frame frame,int f,WaterPass water,RenderSize size) {
        boolean aboveClear=f==37, scaled=f==38;
        if(aboveClear)f=16;
        if(scaled || f==39)f=14; // Same view and march quality, change map size only.
        var properties=ProbeSettings.baseline();
        properties.setProperty("waterWaves",Boolean.toString(f>=1 && f<=5 || f>=28));
        properties.setProperty("volumetricClouds",Boolean.toString(!aboveClear && f>=6 && f<28));
        if(f==28 || f==29)properties.setProperty("waveDetail",f==28?"0":"2");
        if(f==30 || f==31)properties.setProperty("waveScale",f==30?"35":"275");
        if(f==32)properties.setProperty("waveStrength","175");
        properties.setProperty("waveSpeed",f==3 || f==4?"0":"100");
        if(f==5 || f==34) properties.setProperty("waveStrength","0");
        if(f==7) properties.setProperty("cloudNoiseDensity","220");
        if(f==8) properties.setProperty("cloudDensity","0");
        if(f==9) properties.setProperty("cloudCoverage","0");
        if(f==10 || f==11) properties.setProperty("cloudSpeed","0");
        if(f==13) properties.setProperty("cloudQuality","0");
        if(f==14) {
            properties.setProperty("cloudQuality","2");
            properties.setProperty("cloudResolution",scaled?"150":"100");
        }
        if(f==15 || f==16) properties.setProperty("cloudCoverage","95");
        var cfg=Config.parse(properties);
        var scene=frame.sceneUpload.mapped;
        scene.putFloat(108,0).putInt(164,1).putInt(168,1<<8);
        scene.position(13*16);
        double time=f==36?3.35:f>=28?3:f>=18 ? 3+Math.min(f-18,4)/60.0 : f==2 || f==4 || f==11 || f==12 ? 26:3;
        var eye=new Vec3(.5,f==15?850:f==16?3000:64,.5);
        View.writeAtmosphere(scene,eye,time,cfg,f!=17 && f!=26);
        water.prepare(frame,eye,size,time,cfg.water(),false,true,false,null);
        scene.position(Frame.HEADER);
        var dst=frame.dynamicUpload.mapped.clear();
        float waterY=f>=34?-7.4f:-1.2f;
        for(int i=0;i<4;i++) dst.putFloat(i==0||i==3?-80:80).putFloat(waterY).putFloat(i<2?0:-70)
                .putFloat(0).putFloat(0).putInt(-1).putInt(WATER|GLASS);
        int extent=f>=34?52:12;
        for(int x=-extent;x<=extent;x+=4) for(int i=0;i<4;i++)
            dst.putFloat(x+(i==0||i==3?0:1)).putFloat(i<2?waterY:2).putFloat(f>=34?-57:-17)
               .putFloat(0).putFloat(0).putInt(0xff1030ff).putInt(12<<EMISSION);
        return dst.position()/QUAD;
    }
    private static int changed(int a,int b,int y0,int y1) {
        int total=0;
        for(int i=y0*W;i<y1*W;i++) {
            int x=output[a][i],y=output[b][i];
            for(int bits=0;bits<=16;bits+=8)
                if(Math.abs(((x>>bits)&255)-((y>>bits)&255))>3) {total++;break;}
        }
        return total;
    }
    private static void check(boolean ok,String msg) {if(!ok)throw new AssertionError(msg);}
    static void pixels(ByteBuffer src,int f) {
        src.asIntBuffer().get(output[f]);
        for(int pixel:output[f]) check((pixel>>>24)==255,"Alpha");
        System.out.printf("Weather %d | changed vs flat: water %d, sky %d%n",f,changed(0,f,0,108),changed(0,f,108,H));
        switch(f) {
            case 1 -> check(changed(0,1,0,108)>400 && changed(0,1,108,H)==0,"Wave placement");
            case 2 -> check(changed(1,2,0,108)>400,"Wave animation");
            case 4 -> check(Arrays.equals(output[3],output[4]),"Zero-speed waves changed");
            case 5,8,9,17 -> check(Arrays.equals(output[0],output[f]),"Disabled effect leaked into output "+f);
            case 6 -> check(changed(0,6,108,H)>1000 && changed(0,6,0,108)>250,"Clouds and reflections");
            case 7 -> check(changed(6,7,108,H)>1000,"Noise frequency");
            case 11 -> check(Arrays.equals(output[10],output[11]),"Zero wind changed clouds");
            case 12 -> check(changed(6,12,108,H)>1000,"Wind did not advect clouds");
            case 13,14 -> check(changed(0,f,108,H)>1000,"Cloud quality "+f);
            case 15 -> check(changed(0,f,108,H)>1000,"Inside cloud layer");
            // Keep the altitude-dependent atmospheric path identical.
            case 37 -> check(changed(16,f,108,H)==0,"Clouds above upper boundary");
            case 38 -> check(changed(14,f,108,H)>0 && changed(0,f,108,H)>1000,"Cloud resolution did not affect the sky");
            case 39 -> check(changed(14,f,108,H)==0,"Stale sky after restoring the cloud resolution");
            case 18 -> check(Arrays.equals(output[6],output[f]),"Cloud restart");
            case 29 -> check(changed(28,29,0,108)>400 && changed(28,29,108,H)==0,"Spectrum detail");
            case 31 -> check(changed(30,31,0,108)>400 && changed(30,31,108,H)==0,"Wavelength control");
            case 33 -> check(changed(32,33,0,108)>400 && changed(32,33,108,H)==0,"Wave strength");
            case 36 -> {
                // At this shallow angle the reflected pillars cover just a few pixels.
                int detail=changed(34,35,60,88),motion=changed(35,36,60,88);
                System.out.printf("Distant water | perturbed pixels %d, moving pixels %d%n",detail,motion);
                check(detail>150 && motion>150 && changed(35,36,108,H)==0,"Lost distant water detail");
            }
            case 27 -> {
                int peak=0;
                long sum=0;
                for(int i=0;i<W*H;i++) for(int shift=0;shift<=16;shift+=8) {
                    int delta=Math.abs(((output[22][i]>>>shift)&255)-((output[f][i]>>>shift)&255));
                    peak=Math.max(peak,delta);
                    sum+=delta;
                }
                double mean=sum/(double)(3*W*H);
                System.out.printf("Cloud update vs full | mean %.4f peak %d%n",mean,peak);
                check(!Arrays.equals(output[18],output[22]),"Wind update missing");
                check(mean<.15 && peak<12,"Excessive cloud lag");
                check(Arrays.equals(output[25],output[f]),"Stale clouds after wind stopped");
            }
        }
    }
}
