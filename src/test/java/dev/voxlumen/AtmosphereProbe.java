package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.util.Arrays;

final class AtmosphereProbe {
    private static final String[] ADJUSTMENTS={"baseline","temperature","tint","redGain","greenGain","blueGain",
            "hue","vibrance","shadows","highlights","monochrome"};
    private static final int EXTRA=ADJUSTMENTS.length*2+1;
    static final int W=960,H=540,GRADING_FRAMES=9+EXTRA;
    private static final int CONTROLS=GRADING_FRAMES+26;
    static final int FRAMES=CONTROLS+SkyProbe.FRAMES;
    private static final int[] mids=new int[GRADING_FRAMES];
    private static int[] night,clouds,layered,between,above;
    private static int afterglow,nightStars;
    private static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }

    private static Config.Grading adjustment(int i) {
        var props=ProbeSettings.baseline();
        String key=ADJUSTMENTS[i/2];
        int sign=i%2==0?-1:1;
        if(key.equals("monochrome")) {
            props.setProperty("temperature","100");
            props.setProperty("hue","145");
            props.setProperty("vibrance","100");
            props.setProperty("saturation","0");
            props.setProperty("toneMap",sign>0?"AGX":"ACES");
        } else if(!key.equals("baseline")) {
            int value=key.endsWith("Gain")?100+100*sign:key.equals("hue")?180*sign:100*sign;
            props.setProperty(key,Integer.toString(value));
        }
        return Config.parse(props).grading();
    }

    static int mesh(Frame frame,int f) {
        if(f>=CONTROLS) return SkyProbe.mesh(frame,f-CONTROLS);
        var scene=frame.sceneUpload.mapped;
        var dst=frame.dynamicUpload.mapped.clear();
        scene.putFloat(108,0).putInt(164,1);
        scene.position(13*16);
        if(f<GRADING_FRAMES) {
            var mode=f<4?Config.ToneMap.values()[f]:f==9?Config.ToneMap.NATURAL:Config.ToneMap.ACES;
            View.writeGrading(scene,f>=10?adjustment(f-10):new Config.Grading(mode,f==4?-10:f==5?10:0,f==7?150:f==8?50:100,f==6?0:100));
            scene.putFloat(140,0).position(Frame.HEADER);
            for(int column=0;column<8;column++) {
                int level=new int[]{0,1,2,3,5,8,15,4}[column];
                for(int i=0;i<4;i++) {
                    float x=(column+(i==0 || i==3?0:1)-4)*.9f;
                    dst.putFloat(x).putFloat(i<2?-3:3).putFloat(-3).putFloat(0).putFloat(0)
                        .putInt(column==7?(f>=10?0xffa0b8d0:0xff4080ff):-1).putInt(level<<Geometry.EMISSION);
                }
            }
            return 8;
        }
        f-=EXTRA;
        float height=switch(f) {
            case 9,19,20,21,22 -> .65f;
            case 23,24,25,26,27,28,29,30,31,32,33 -> .42f;
            case 34 -> .052f;
            case 10 -> .057f;
            case 11,12 -> -.081f;
            case 13 -> -.217f;
            default -> -.91f;
        };
        scene.putFloat(112,0).putFloat(116,height).putFloat(120,(float)Math.sqrt(1-height*height)*(f==12?1:-1))
            .putFloat(124,f==16?0:1).putFloat(140,f==17?0:1);
        var props=ProbeSettings.baseline();
        if(f==18) props.setProperty("cloudCoverage","100");
        if(f>=19 && f<=22) {
            props.setProperty("cloudCoverage","33");
            props.setProperty("cloudDensity","153");
            props.setProperty("cloudNoiseDensity","85");
            props.setProperty("cloudHeight","316");
            props.setProperty("cloudThickness","480");
            props.setProperty("cloudDetail","5");
            props.setProperty("cloudQuality","2");
            props.setProperty("cloudShadows","0");
        }
        if(f>=23 && f<=28) {
            props.setProperty("cloudCoverage","30");
            props.setProperty("cloudDensity","59");
            props.setProperty("cloudNoiseDensity","64");
            props.setProperty("cloudHeight","1032");
            props.setProperty("cloudQuality","2");
            if(f==25) props.setProperty("highClouds","false");
            if(f==26) props.setProperty("cloudType","1");
            if(f==27) props.setProperty("cloudType","2");
            if(f==28) props.setProperty("highCloudType","1");
        }
        if(f==31) props.setProperty("highClouds","false");
        if(f==33) props.setProperty("volumetricClouds","false");
        if(f>=19 && (f<30 || f>=34)) {
            float c=(float)Math.cos(Math.toRadians(14)),s=(float)Math.sin(Math.toRadians(14));
            scene.putFloat(12,.84f).putFloat(20,c).putFloat(24,s).putFloat(28,.42f)
                .putFloat(36,s).putFloat(40,-c);
        }
        int y=switch(f) { case 30,31 -> 1520; case 32,33 -> 3100; default -> 70; };
        if(f>=23) scene.putFloat(112,.74f).putFloat(120,-(float)Math.sqrt(1-height*height-.74f*.74f));
        View.writeAtmosphere(scene,new Vec3(.5,y,.5),f==21 || f==22?191:3,Config.parse(props),f>=18);
        if(f==20 || f==22 || f==24) scene.putFloat(Frame.VIEW_BYTES-20,192);
        scene.position(Frame.HEADER);
        // Keep a valid acceleration structure out of the primary view.
        for(int i=0;i<4;i++) dst.putFloat(i==0||i==3?-1:1).putFloat(i<2?-1:1).putFloat(3)
                .putFloat(0).putFloat(0).putInt(-1).putInt(0);
        return 1;
    }
    private static int red(int p) { return p&255; }
    private static int green(int p) { return (p>>>8)&255; }
    private static int blue(int p) { return (p>>>16)&255; }
    private static int baseDark,baseLight,baseChroma;
    private static void checkAdjustment(int[] data,int i) {
        String key=ADJUSTMENTS[i/2];
        int sign=i%2==0?-1:1;
        int row=W*(H/2);
        int dark=red(data[row+5*W/16]),light=red(data[row+9*W/16]);
        int gray=data[row+7*W/16],color=data[row+15*W/16];
        int r=red(gray),g=green(gray),b=blue(gray),chroma=red(color)-blue(color);
        System.out.printf("Adjust %s %d | gray %08x color %08x dark %d light %d%n",key,sign,gray,color,dark,light);
        int ref=mids[0];
        switch(key) {
            case "baseline" -> {
                check(Math.abs(ref-r)<=2 && chroma>10,"Neutral defaults");
                baseDark=dark; baseLight=light; baseChroma=chroma;
            }
            case "temperature" -> check((r-b)*sign>35,"Temperature direction");
            case "tint" -> check((r-g)*sign>15 && (b-g)*sign>15,"Tint direction");
            case "redGain","greenGain","blueGain" -> {
                int channel=key.equals("redGain")?0:key.equals("greenGain")?1:2;
                for(int c=0;c<3;c++) {
                    int delta=((gray>>>(8*c))&255)-ref;
                    check(c==channel?sign*delta>20:Math.abs(delta)<=2,"Channel isolation "+key);
                }
            }
            case "hue" -> check(chroma<-10 && Math.abs(r-b)<=1 && Math.abs(g-b)<=1,"Complementary hue on neutral axis");
            case "vibrance" -> check((chroma-baseChroma)*sign>5 && Math.abs(r-b)<=1,"Muted colors");
            case "shadows" -> check((dark-baseDark)*sign>10 && Math.abs(light-baseLight)<=2,"Shadow range");
            case "highlights" -> check((light-baseLight)*sign>3 && Math.abs(dark-baseDark)<=2,"Highlight range");
            case "monochrome" -> check(Math.abs(chroma)<=1 && Math.abs(green(color)-blue(color))<=1
                    && light>dark && dark>0,"Combined adjustments at zero saturation");
            default -> throw new AssertionError(key);
        }
    }
    private static void grading(int[] data,int f) {
        int[] ramp=new int[7];
        for(int i=0;i<7;i++) {
            int pixel=data[W*(H/2)+(i*2+1)*W/16];
            ramp[i]=red(pixel);
            check(Math.abs(ramp[i]-blue(pixel))<3 && Math.abs(ramp[i]-green(pixel))<3,"Neutral axis");
            if(i>0) check(ramp[i]>=ramp[i-1],"Non-monotonic response");
        }
        int color=data[W*(H/2)+15*W/16];
        System.out.printf("Grading %d | %s color %08x%n",f,Arrays.toString(ramp),color);
        check(ramp[0]<=2 && ramp[6]>200,"Black or white point");
        mids[f]=ramp[3];
        if(f==3) check(Arrays.stream(mids,0,4).distinct().count()==4,"Duplicated tone mapper");
        if(f==4) check(mids[f]+20<mids[0],"Exposure reduction");
        if(f==5) check(mids[f]>mids[0]+20,"Exposure increase");
        if(f==6) check(Math.abs(red(color)-blue(color))<=1 && Math.abs(green(color)-red(color))<=1,"Desaturation");
        else check(red(color)>blue(color)+18,"Lost color");
        if(f==7) check(mids[f]>mids[0]+4,"Contrast increase");
        if(f==8) check(mids[f]<mids[0]-4,"Contrast decrease");
        if(f==9) check(ramp[1]>0 && ramp[5]<ramp[6] && mids[f]!=mids[0],"Natural toe and shoulder");
    }
    static void pixels(ByteBuffer src,int f) {
        var data=new int[W*H];
        src.asIntBuffer().get(data);
        if(f>=CONTROLS) {
            save(f-EXTRA,data);
            SkyProbe.pixels(data,f-CONTROLS);
            return;
        }
        if(f<10) { grading(data,f); return; }
        if(f<GRADING_FRAMES) { checkAdjustment(data,f-10); return; }
        f-=EXTRA;
        if(f!=20 && f!=22)save(f,data);
        int horizon=data[(H/2+3)*W+W/2], upper=data[(H-5)*W+W/4];
        int stars=0;
        for(int i=(H*2/3)*W+1;i<(H-1)*W-1;i++) {
            if(red(data[i])>90 && red(data[i])>red(data[i-W])+24 && red(data[i])>red(data[i+W])+24) stars++;
        }
        System.out.printf("Atmosphere %d | horizon %08x upper %08x peaks %d%n",f,horizon,upper,stars);
        switch(f) {
            case 9 -> {
                int above=blue(upper)-red(upper),below=blue(horizon)-red(horizon);
                check(above>35 && above<100 && stars==0 && below>12 && below<above
                        && red(horizon)>red(upper)+25,"Expected a softer blue sky with a lighter, less saturated horizon");
            }
            case 10 -> check(red(horizon)>blue(horizon)+55 && red(horizon)>205 &&
                    red(horizon)>green(horizon) && green(horizon)>blue(horizon)+30,"Golden sunset without pink cast");
            case 11 -> {
                afterglow=red(horizon);
                check(afterglow>blue(horizon)+65 && green(horizon)>blue(horizon)+18 && stars<10,"Afterglow or premature stars");
            }
            case 12 -> check(red(horizon)+45<afterglow,"Opposite horizon equally bright");
            case 13 -> check(red(horizon)<afterglow-40 && red(horizon)>60,"Twilight fading");
            case 14 -> {
                night=data;
                nightStars=stars;
                check(stars>60 && blue(horizon)<140 && blue(horizon)>red(horizon),"Missing stars or night");
            }
            case 15 -> check(Arrays.equals(data,night),"Star field changed at fixed view");
            case 16 -> check(stars==0,"Stars visible in rain");
            case 17 -> check(stars==0 && Math.abs(red(upper)-red(horizon))<2,"Celestials in skyless dimension");
            case 18 -> check(stars<nightStars/2,"Dense clouds did not obscure stars");
            case 19,21 -> clouds=data;
            case 20,22 -> banding(clouds,data);
            case 23 -> layered=data;
            case 24 -> banding(layered,data);
            case 25,26,27,28 -> check(difference(layered,data,H/2,H)>5000,"Missing cloud type "+f);
            case 30 -> between=data;
            case 31 -> check(difference(between,data,H/2,H)>5000 && difference(between,data,0,H/2)==0,
                    "High clouds occupy the wrong hemisphere between layers");
            case 32 -> above=data;
            case 33 -> check(difference(above,data,H/2,H)==0 && difference(above,data,0,H/2)>5000,
                    "Clouds missing below the upper ceiling");
        }
    }
    private static int difference(int[] a,int[] b,int lo,int hi) {
        int changed=0;
        for(int i=lo*W;i<hi*W;i++) if(Math.abs(red(a[i])-red(b[i]))>3) changed++;
        return changed;
    }
    private static void save(int f,int[] data) {
        save("sky-"+f,data);
    }
    static void save(String name,int[] data) {
        save("atmosphere",name,data);
    }
    static void save(String directory,String name,int[] data) {
        var image=new java.awt.image.BufferedImage(W,H,java.awt.image.BufferedImage.TYPE_INT_RGB);
        for(int y=0;y<H;y++)for(int x=0;x<W;x++){
            int c=data[y*W+x];
            image.setRGB(x,H-y-1,(red(c)<<16)|(green(c)<<8)|blue(c));
        }
        try {
            var dir=java.nio.file.Files.createDirectories(java.nio.file.Path.of("build/gpu-test",directory));
            javax.imageio.ImageIO.write(image,"png",dir.resolve(name+".png").toFile());
        } catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}
    }
    private static void banding(int[] actual,int[] reference) {
        double sum=0,energy=0,coherent=0;
        int count=0;
        for(int y=H/3;y<H-4;y++) for(int x=0;x<W;x++) {
            int i=y*W+x;
            int e=red(actual[i])-red(reference[i]);
            int residual=e-(red(actual[i+4*W])-red(reference[i+4*W]));
            sum+=e*e;
            energy+=residual*residual;
            if(x%32==0) {
                // A sheet appears as a coherent change along a row, while genuine
                // high-frequency wisps diverge on neighboring sight lines.
                int band=0;
                for(int j=i;j<i+32;j++)
                    band+=red(actual[j])-red(reference[j])-red(actual[j+4*W])+red(reference[j+4*W]);
                coherent+=band*(double)band/32;
            }
            count++;
        }
        double rms=Math.sqrt(sum/count), ripple=Math.sqrt(energy/count);
        double band=Math.sqrt(coherent/count);
        System.out.printf("Cloud 192-step reference | RMS %.3f vertical residual %.3f row %.3f%n",rms,ripple,band);
        // Fixed 22-step march scored 12.0 / 14.3 / 8.2 and 10.4 / 13.8 / 7.1 on these views.
        check(rms<7 && ripple<6 && band<3,"Visible cloud layers");
    }
}
