package dev.voxlumen;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.Locale;
import javax.imageio.ImageIO;

/** Dark diffuse bounce, a small emissive panel and a switchable point light on a neutral wall. */
final class DenoiseProbe {
    static final int W=640,H=360,STILL=64,SWITCH=96,DENSE=120,PERIOD=32;
    static final int OCCLUSION=DENSE+PERIOD*2,REVEAL=OCCLUSION+24,NOISY=REVEAL+24;
    static final int DARK=NOISY+40,RELIGHT=DARK+24,SHADOW=RELIGHT+16;
    static final int ENTITY=SHADOW+64,ENTITY_MOVE=ENTITY+36,NETHER=ENTITY_MOVE+36,CAVE=NETHER+49;
    static final int WATERFALL=CAVE+2*PERIOD,POOL=WATERFALL+2*PERIOD,INSIDE_WATER=POOL+2*PERIOD;
    static final int GRADIENT=INSIDE_WATER+2*PERIOD,FRAMES=GRADIENT+2;
    private static double edgeNoise,edgePeak,edgeMean;
    private static int edgeCount;
    private static double entSum,entEnergy,entSpatial,entTemporal,entPeak;
    private static int entSamples;
    private static double walkSum,walkEnergy,walkSpatial,walkTemporal,walkPeak;
    private static int walkSamples;
    private static final int[] reference=new int[W*H];
    private static final double[] last=new double[W*H],means=new double[FRAMES];
    private static double sum,spatial,temporal,energy,peak;
    private static double borderDelta,borderPeak;
    private static double lavaFirst,lavaMean,lavaSpatial,lavaTemporal;
    private static double gradientNoise,gradientBlue;
    private static final int CAVE_PASSES=(GRADIENT-CAVE)/PERIOD;
    private static final double[] caveFirst=new double[CAVE_PASSES],caveMean=new double[CAVE_PASSES],caveDelta=new double[CAVE_PASSES];
    private static int samples;
    private static void check(boolean ok,String problem) {
        if(!ok) throw new AssertionError(problem);
    }
    private static void wall(ByteBuffer b,float x0,float x1,float y0,float y1,float z,int color,int flags) {
        for(int v=0;v<4;v++) b.putFloat(v==0||v==3?x0:x1).putFloat(v<2?y0:y1).putFloat(z)
                .putFloat(0).putFloat(0).putInt(color).putInt(flags);
    }
    private static void angledWall(ByteBuffer b,float cx,float halfW,float y0,float y1,float z,float angle,int color,int flags) {
        float dx=(float)Math.cos(angle)*halfW, dz=(float)Math.sin(angle)*halfW;
        for(int v=0;v<4;v++) {
            float s=(v==0||v==3)?-1:1;
            b.putFloat(cx+s*dx).putFloat(v<2?y0:y1).putFloat(z+s*dz)
             .putFloat(0).putFloat(0).putInt(color).putInt(flags);
        }
    }
    static int mesh(Frame frame,int f) {
        var b=frame.sceneUpload.mapped;
        b.putFloat(96,0).putFloat(108,f==0 || f==STILL?0:1).putFloat(140,0);
        b.putFloat(128,.205f).putFloat(132,.205f).putFloat(136,.205f);
        var dst=frame.dynamicUpload.mapped.clear();
        if(f>=CAVE) {
            // Same closed room and same path sequence, with and without the
            // low-skylight filter. A black enclosure removes actual sky misses.
            boolean gradient=f>=GRADIENT;
            int phase=gradient?0:(f-CAVE)%PERIOD;
            b.putInt(160,phase).putFloat(108,phase==0?0:1).putFloat(124,0).putFloat(140,1);
            if(gradient?f==GRADIENT+1:((f-CAVE)/PERIOD&1)!=0) {
                frame.skyOcclusion=new SkyOcclusion();
                frame.skyOcclusion.locate(new net.minecraft.world.phys.Vec3(8,8,8));
                java.util.Arrays.fill(frame.skyOcclusion.lowest,64);
            }
            if(f>=POOL && f<INSIDE_WATER) {
                // Isolate the transmitted bounce. Use a flat surface so
                // water motion cannot contribute to the measured variance.
                for(int base:new int[]{0,48})
                    b.putFloat(base+20,0).putFloat(base+24,-1).putFloat(base+36,-1).putFloat(base+40,0);
                StormProbe.quad(dst,-1,Geometry.GLASS|Geometry.WATER,-6,-1,-6,6,-1,-6,6,-1,6,-6,-1,6);
                StormProbe.quad(dst,0xffacacac,Geometry.cornerMaterial(0,0,0xffff,0),
                        -6,-4,-6,6,-4,-6,6,-4,6,-6,-4,6);
                StormProbe.quad(dst,-1,Geometry.LAVA|15<<Geometry.EMISSION,
                        1.45f,-2.5f,-.5f,1.78f,-2.5f,-.5f,1.78f,-2.5f,.5f,1.45f,-2.5f,.5f);
                LightingProbe.selfBox(dst,14,0xff000000,0);
                return dst.position()/Geometry.QUAD;
            }
            wall(dst,-6,6,-4,4,-4,0xffacacac,0);
            if(gradient) {
                // Continuous blue light gives adjacent pixels on the same wall
                // different local codes. The rare red bounce is independent.
                var lights=new LightSet();
                lights.add(new Geometry.Light(0,0,-3.25f,.13f,0,0,1,0),0,0,0);
                lights.write(b);
                wall(dst,-.18f,.18f,-.99f,.99f,.6f,0xff0000ff,15<<Geometry.EMISSION);
            } else if(f>=WATERFALL) {
                // View the wall through a thin water curtain. Offset the
                // emitter so its mirror image stays outside the sampled area.
                if(f>=INSIDE_WATER) {
                    b.putInt(172,CameraMedium.WATER.ordinal());
                    wall(dst,-5,5,-4,4,-.25f,-1,Geometry.WATER|Geometry.GLASS);
                } else {
                    wall(dst,-5,5,-4,4,-1.5f,-1,Geometry.WATER|Geometry.GLASS);
                    wall(dst,-5,5,-4,4,-1.65f,-1,Geometry.WATER|Geometry.GLASS);
                }
                wall(dst,1.45f,1.78f,-.5f,.5f,-2.5f,-1,Geometry.LAVA|15<<Geometry.EMISSION);
            } else wall(dst,-.18f,.18f,-.99f,.99f,.6f,-1,Geometry.LAVA|15<<Geometry.EMISSION);
            LightingProbe.selfBox(dst,14,0xff000000,0);
            return dst.position()/Geometry.QUAD;
        }
        if(f>=NETHER) {
            // Skyless wall lit by a narrow strip of lava behind the camera.
            // Deliberately outside the explicit emitter list. Jump to a much
            // brighter dimension and return with the first frame's sequence.
            int phase=f-NETHER;
            b.putInt(160,phase==48?0:phase).putFloat(108,phase==0 || phase>=47?0:1);
            float fog=phase==47?.92f:.08f;
            b.putFloat(124,0).putFloat(128,fog).putFloat(132,fog).putFloat(136,fog);
            wall(dst,-6,6,-4,4,-3,0xffacacac,0);
            if(phase!=47)wall(dst,-.25f,.25f,-.95f,.95f,.4f,-1,Geometry.LAVA | 15<<Geometry.EMISSION);
            return dst.position()/Geometry.QUAD;
        }
        if(f>=ENTITY) {
            // Dark angled + layered entity with a soft local torch and rare indirect emitter,
            // under steady camera pan (2 px/frame) and then simultaneous entity motion (+1 px/frame).
            boolean walk=f>=ENTITY_MOVE;
            int step=f-(walk?ENTITY_MOVE:ENTITY);
            float camDx=.0225f;
            float camX=(step-18)*camDx;
            float entWorldX=walk ? (step-18)*.01125f : 0f;
            b.putFloat(96,step==0?0:camDx).putFloat(108,step==0?0:1).putFloat(140,0);
            b.putFloat(128,.09f).putFloat(132,.09f).putFloat(136,.105f);
            View.writeShadows(b.duplicate().order(b.order()).position(16*16),100,100);
            wall(dst,-6-camX,6-camX,-4,4,-4.5f,0xff3a3a3a,0);
            // Rare bright bounce source behind the camera.
            wall(dst,-.38f-camX,.38f-camX,-.38f,.38f,.4f,0xffb0d4ff,10<<8);
            // Blocker casting a soft torch penumbra across the entity.
            wall(dst,.55f-camX,.95f-camX,-1.0f,1.0f,-1.8f,0xff505050,0);
            // Rotated entity body + offset outer skin/armor layer (0.035 blocks in front).
            float ex=entWorldX-camX;
            float yaw=.28f;
            angledWall(dst,ex,.72f,-.72f,.72f,-3f,yaw,0xff969696,Geometry.DYNAMIC);
            angledWall(dst,ex,.72f,.05f,.72f,-2.965f,yaw,0xff969696,Geometry.DYNAMIC);
            var lights=new LightSet();
            lights.add(new Geometry.Light(1.1f-camX,.15f,-1.0f,.30f,1,.72f,.46f,0),0,0,0);
            lights.write(b);
            return dst.position()/Geometry.QUAD;
        }
        wall(dst,-6,6,-4,4,-3,0xffb0b0b0,0);
        if(f>=SHADOW) {
            b.putFloat(108,f==SHADOW?0:1);
            View.writeShadows(b.duplicate().order(b.order()).position(16*16),100,100);
            wall(dst,.6f,1.5f,-.8f,.8f,-2,0xff707070,0);
            var lights=new LightSet();
            lights.add(new Geometry.Light(1.2f,0,-1,.95f,1,.7f,.45f,0),0,0,0);
            lights.add(new Geometry.Light(-1.2f,0,-1,.05f,.5f,.65f,1,0),0,0,0);
            lights.write(b);
        } else if(f>=NOISY) {
            b.putFloat(108,f==NOISY?0:1);
            wall(dst,-.38f,.38f,-.38f,.38f,.4f,0xffb0d4ff,10<<8);
            var lights=new LightSet();
            if(f<DARK || f>=RELIGHT)
                lights.add(new Geometry.Light(0,0,-1,.26f,1,.65f,.35f,0),0,0,0);
            lights.write(b);
        } else if(f>=OCCLUSION) {
            b.putFloat(108,f==OCCLUSION?0:1).putInt(164,1);
            for(int v=0;v<4;v++) dst.putFloat(v==0||v==3?-5:5).putFloat(-.65f).putFloat(v<2?0:-4)
                    .putFloat(0).putFloat(0).putInt(0xffa0a0a0).putInt(0);
            float shift=f<REVEAL ? 0:2.5f;
            wall(dst,.36f+shift,.84f+shift,-.58f,.58f,-2,0xff707070,Geometry.DYNAMIC);
            var lights=new LightSet();
            lights.add(new Geometry.Light(1.2f,0,-1,.28f,1,.65f,.4f,0),0,0,0);
            lights.add(new Geometry.Light(-1.2f,0,-1,.1f,.5f,.65f,1,0),0,0,0);
            lights.write(b);
        } else if(f>=DENSE) {
            int phase=(f-DENSE)%PERIOD;
            b.putInt(160,phase).putInt(164,1).putFloat(108,phase==0?0:1);
            View.writeShadows(b.duplicate().order(b.order()).position(16*16),67,100);
            wall(dst,-.16f,.06f,-1.25f,.87f,-2.45f,0xffcdcdcd,0);
            wall(dst,.35f,.92f,-1.6f,-.95f,-2.75f,0xff8f8f8f,0);
            var lights=new LightSet();
            for(int i=0;i<7;i++) {
                lights.add(new Geometry.Light((i-3)*.85f,(i%2==0?.9f:-.9f),-1.95f,.53f,
                        i<=2?1:.12f,i==3?.9f:.22f,i>=4?1:.13f,0),0,0,0);
            }
            if(f>=DENSE+PERIOD) lights.add(new Geometry.Light(0,0,0,0,0,0,0,0),0,0,0);
            lights.write(b);
        } else if(f<STILL) {
            // A rare, bright secondary hit with a known solid angle. Albedo edges are
            // separate from indirect irradiance, so the black stripes must stay sharp.
            wall(dst,-.38f,.38f,-.38f,.38f,.4f,0xffb0d4ff,10<<8);
            for(int x=0;x<8;x++)
                wall(dst,-1.7f+x*.046f,-1.68f+x*.046f,-.5f,.5f,-2.98f,0xff161616,0);
            wall(dst,1.4f,1.46f,.55f,.61f,-2.94f,0xffd0f4ff,15<<8);
        } else {
            b.putInt(164,1);
            var lights=new LightSet();
            lights.add(new Geometry.Light(0,0,-1,.08f,1,1,1,0),0,0,0);
            if(f<SWITCH || f>=SWITCH+12)
                lights.add(new Geometry.Light(0,0,-1,.16f,1,.65f,.35f,0),0,0,0);
            lights.write(b);
        }
        return dst.position()/Geometry.QUAD;
    }
    private static double luma(int p) {
        return .2126*(p&255)+.7152*(p>>>8&255)+.0722*(p>>>16&255);
    }
    private static void save(ByteBuffer b,int f,boolean sr) {
        var image=new BufferedImage(W,H,BufferedImage.TYPE_INT_RGB);
        for(int y=0;y<H;y++) for(int x=0;x<W;x++) {
            int c=b.getInt(4*(y*W+x));
            image.setRGB(x,H-1-y,(c&255)<<16|(c&0xff00)|(c>>>16&255));
        }
        try {
            var dir=Files.createDirectories(Path.of("build/gpu-test"));
            ImageIO.write(image,"png",dir.resolve((sr?"dlss":"native")+"-denoise-"+f+".png").toFile());
        } catch(java.io.IOException e) {throw new java.io.UncheckedIOException(e);}
    }
    static void pixels(ByteBuffer b,int f,boolean sr) {
        if(f>=GRADIENT) {
            gradientPixels(b,f==GRADIENT);
            return;
        }
        double[] y=new double[W*H];
        for(int i=0;i<y.length;i++) y[i]=luma(b.getInt(i*4));
        if(f>=CAVE) {
            cavePixels(y,f-CAVE,sr);
            return;
        }
        if(f>=NETHER) {
            lavaPixels(b,y,f-NETHER,sr);
            return;
        }
        if(f>=32 && f<STILL) {
            for(int j=0;j<H;j++) for(int i=0;i<W;i+=(j==0 || j==H-1 ? 1:W-1)) {
                int k=j*W+i;
                borderDelta+=Math.abs(y[k]-last[k]);
                borderPeak=Math.max(borderPeak,y[k]);
            }
        }
        for(int j=H/2-60;j<H/2+60;j++) for(int i=W/2-72;i<W/2+72;i++) {
            int k=j*W+i;
            means[f]+=y[k]/(144*120);
            if(f>=32 && f<STILL) {
                sum+=y[k];
                energy+=y[k]*y[k];
                spatial+=Math.abs(y[k]-.25*(y[k+1]+y[k-1]+y[k+W]+y[k-W]));
                temporal+=Math.abs(y[k]-last[k]);
                peak=Math.max(peak,y[k]);
                samples++;
            }
        }
        if(f>=SHADOW+32 && f<ENTITY) {
            for(int j=130;j<230;j++) for(int i=310;i<330;i++) {
                int id=j*W+i;
                edgeNoise+=Math.abs(y[id]-last[id]);
                edgePeak=Math.max(edgePeak,Math.abs(y[id]-last[id]));
                edgeMean+=y[id];
                edgeCount++;
            }
            if(f==ENTITY-1) {
                System.out.printf(Locale.ROOT,"FILTER penumbra mean=%.3f delta=%.3f peak=%.3f%n",edgeMean/edgeCount,edgeNoise/edgeCount,edgePeak);
                if(Integer.getInteger("voxlumen.filter",2)==2)
                    check(edgeMean/edgeCount>34 && edgeMean/edgeCount<48 && edgeNoise/edgeCount<.5,
                            "Unstable or biased soft shadow");
                save(b,f,sr);
            }
        }
        if(f>=ENTITY) {
            boolean walk=f>=ENTITY_MOVE;
            int step=f-(walk?ENTITY_MOVE:ENTITY);
            // Track the entity center on screen (at z=-3, 0.0225 blocks = 2 px; 0.01125 = 1 px).
            int shift=walk ? 1 : 2;
            int cx=W/2-(step-18)*shift;
            if(step>=16 && step<32) {
                for(int j=H/2-40;j<H/2+40;j++) for(int i=cx-36;i<cx+36;i++) {
                    int k=j*W+i;
                    double sp=Math.abs(y[k]-.25*(y[k+1]+y[k-1]+y[k+W]+y[k-W]));
                    double dt=Math.abs(y[k]-last[k+shift]);
                    if(!walk) {
                        entSum+=y[k]; entEnergy+=y[k]*y[k];
                        entSpatial+=sp; entTemporal+=dt;
                        entPeak=Math.max(entPeak,y[k]); entSamples++;
                    } else {
                        walkSum+=y[k]; walkEnergy+=y[k]*y[k];
                        walkSpatial+=sp; walkTemporal+=dt;
                        walkPeak=Math.max(walkPeak,y[k]); walkSamples++;
                    }
                }
            }
            if(f==ENTITY_MOVE-1) {
                double m=entSum/entSamples;
                double sig=Math.sqrt(Math.max(0,entEnergy/entSamples-m*m));
                System.out.printf(Locale.ROOT,"ENTITY pan mean=%.3f sigma=%.3f highFreq=%.4f delta=%.4f peak=%.1f%n",
                        m,sig,entSpatial/entSamples,entTemporal/entSamples,entPeak);
                save(b,f,sr);
                int quality=Integer.getInteger("voxlumen.filter",2);
                if(quality==1) {
                    check(entSpatial/entSamples<.95,"High standard spatial noise on panning dark entity");
                    check(entTemporal/entSamples<1.15,"High standard temporal noise on panning dark entity");
                } else if(quality==2) {
                    check(entSpatial/entSamples<.65,"High spatial noise on panning dark entity");
                    check(entTemporal/entSamples<.70,"High temporal noise on panning dark entity");
                }
            }
            if(f==NETHER-1) {
                double m=walkSum/walkSamples;
                double sig=Math.sqrt(Math.max(0,walkEnergy/walkSamples-m*m));
                System.out.printf(Locale.ROOT,"ENTITY walk mean=%.3f sigma=%.3f highFreq=%.4f delta=%.4f peak=%.1f%n",
                        m,sig,walkSpatial/walkSamples,walkTemporal/walkSamples,walkPeak);
                save(b,f,sr);
                int quality=Integer.getInteger("voxlumen.filter",2);
                if(quality==1) {
                    check(walkSpatial/walkSamples<1.05,"High standard spatial noise on walking dark entity");
                    check(walkTemporal/walkSamples<1.45,"High standard temporal noise on walking dark entity");
                } else if(quality==2) {
                    check(walkSpatial/walkSamples<.65,"High spatial noise on walking dark entity");
                    check(walkTemporal/walkSamples<.95,"High temporal noise on walking dark entity");
                }
            }
        }
        System.arraycopy(y,0,last,0,y.length);
        if(f==7 || f==STILL-1 || f==SWITCH-1 || f==SWITCH || f==SWITCH+11) save(b,f,sr);
        if(f==STILL-1) {
            double stripes=0;
            for(int j=155;j<205;j++) {
                double min=255,max=0;
                for(int i=169;i<199;i++) {
                    min=Math.min(min,y[j*W+i]);
                    max=Math.max(max,y[j*W+i]);
                }
                stripes+=(max-min)/50;
            }
            double hot=y[(H/2+52)*W+W/2+130];
            double mean=sum/samples;
            double border=borderDelta/((STILL-32)*(2*W+2*H-4));
            System.out.printf(Locale.ROOT,"BORDER delta=%.4f peak=%.1f%n",border,borderPeak);
            System.out.printf(Locale.ROOT,"NOISE mean=%.4f sigma=%.4f highFreq=%.4f delta=%.4f peak=%.1f stripes=%.2f hot=%.1f%n",
                    mean,Math.sqrt(Math.max(0,energy/samples-mean*mean)),spatial/samples,temporal/samples,peak,stripes,hot);
            int quality=Integer.getInteger("voxlumen.filter",2);
            check(stripes>16 && hot>230,"Missing stripes or emitter detail");
            if(quality==0 && !sr && Integer.getInteger("voxlumen.paths",1)==1) {
                // A raw rare hit clips in the display transform before any averaging.
                check(mean>14 && mean<18 && peak>220 && temporal/samples>4,"Unfiltered radiance changed");
            } else if(quality!=0) check(mean>24 && mean<30,"Dark region brightness");
            if(quality==1) {
                check(temporal/samples<(sr?.60:1.05) && spatial/samples<1.4,"Excessive standard filter noise");
            } else if(quality==2) {
                check(border<.65 && borderPeak<65,"Unstable screen border on a static camera");
                check(temporal/samples<(sr?.21:.49),"High temporal noise on a dark wall");
                check(spatial/samples<(sr?.60:.75),"Too many isolated bright pixels");
            }
        }
        if(f==DENSE-1) {
            double lit=means[SWITCH-1],off=means[SWITCH+11];
            System.out.printf(Locale.ROOT,"LIGHTSTEP lit=%.3f off=%.3f after1=%.3f after3=%.3f after6=%.3f on1=%.3f on3=%.3f%n",
                    lit,off,means[SWITCH],means[SWITCH+2],means[SWITCH+5],means[SWITCH+12],means[SWITCH+14]);
            check(lit-off>10 && Math.abs(means[SWITCH]-off)<1 && Math.abs(means[SWITCH+12]-lit)<1,"Lingering light after switch");
        }
        if(f==DENSE+PERIOD-1) for(int i=0;i<reference.length;i++) reference[i]=b.getInt(4*i);
        if(f==OCCLUSION-1) {
            double abs=0,energy=0,bias=0;
            int worst=0;
            for(int i=0;i<reference.length;i++) for(int k=0;k<=16;k+=8) {
                int d=(b.getInt(4*i)>>>k&255)-(reference[i]>>>k&255);
                abs+=Math.abs(d);
                energy+=d*d;
                bias+=d;
                worst=Math.max(worst,Math.abs(d));
            }
            int count=W*H*3;
            System.out.printf(Locale.ROOT,"STRESS rgbMAE=%.4f rms=%.4f bias=%.4f worst=%d%n",
                    abs/count,Math.sqrt(energy/count),bias/count,worst);
            check(abs/count<.45 && Math.abs(bias/count)<.1 && Math.sqrt(energy/count)<1.25,"Dense lights disagree with full rate reference");
            save(b,f,sr);
        }
        if(f>=NOISY && f<SHADOW) {
            if(f==DARK-1 || f==DARK || f==DARK+5 || f==RELIGHT-1 || f==RELIGHT) save(b,f,sr);
            if(f==SHADOW-1) {
                System.out.printf(Locale.ROOT,"FILTER noisy switch lit=%.3f off1=%.3f off3=%.3f off6=%.3f off12=%.3f off24=%.3f on1=%.3f on3=%.3f on6=%.3f on16=%.3f%n",
                        means[DARK-1],means[DARK],means[DARK+2],means[DARK+5],means[DARK+11],means[RELIGHT-1],
                        means[RELIGHT],means[RELIGHT+2],means[RELIGHT+5],means[SHADOW-1]);
                if(Integer.getInteger("voxlumen.filter",2)==2) {
                    check(means[DARK-1]-means[RELIGHT-1]>12,"Missing light switch under diffuse noise");
                    check(Math.abs(means[DARK]-means[RELIGHT-1])<1.5 && Math.abs(means[RELIGHT]-means[DARK-1])<1.5,
                            "Indirect noise delayed a local light switch");
                }
            }
        } else if(f>=OCCLUSION && f<NOISY) {
            double light=0;
            for(int j=165;j<195;j++) for(int i=304;i<336;i++) light+=y[j*W+i]/960;
            means[f]=light;
            if(f==REVEAL-1 || f==REVEAL || f==NOISY-1) save(b,f,sr);
            if(f==REVEAL && !sr) for(int i=0;i<reference.length;i++) reference[i]=b.getInt(i*4);
            if(f==NOISY-1) {
                if(!sr) for(int i=0;i<reference.length;i++)
                    check(reference[i]==b.getInt(i*4),"Residual outline after removing a hard shadow");
                System.out.printf(Locale.ROOT,"FILTER reveal dark=%.3f first=%.3f second=%.3f stable=%.3f%n",
                        means[REVEAL-1],means[REVEAL],means[REVEAL+1],light);
                check(light-means[REVEAL-1]>12 && Math.abs(means[REVEAL]-light)<1,"Stale moving shadow");
            }
        }
    }
    private static void gradientPixels(ByteBuffer b,boolean reference) {
        double red=0,squared=0,inner=0,outer=0;
        int count=0;
        for(int y=-48;y<48;y++)for(int x=-64;x<64;x++) {
            int color=b.getInt(((H/2+y)*W+W/2+x)*4);
            double r=color&255,blue=color>>16&255;
            red+=r;
            squared+=r*r;
            if(x>=-8 && x<8)inner+=blue;
            if(x<-56 || x>=56)outer+=blue;
            count++;
        }
        double sigma=Math.sqrt(Math.max(0,squared/count-(red/count)*(red/count)));
        double contrast=(inner-outer)/(16*96);
        System.out.printf(Locale.ROOT,"CAVE GRADIENT reference=%s red sigma=%.3f blue contrast=%.3f%n",
                reference,sigma,contrast);
        if(reference) {
            gradientNoise=sigma;
            gradientBlue=contrast;
        } else if(Integer.getInteger("voxlumen.filter",2)==2) {
            check(sigma<gradientNoise*.50,"Local light codes blocked cave denoising");
            check(gradientBlue>5 && Math.abs(contrast-gradientBlue)<2,"Cave filter blurred a local light gradient");
        }
    }

    private static void cavePixels(double[] pixels,int f,boolean sr) {
        int pass=f/PERIOD,phase=f%PERIOD;
        double sum=0,squared=0,delta=0;
        int samples=0;
        for(int j=H/2-48;j<H/2+48;j++)for(int i=W/2-64;i<W/2+64;i++) {
            int k=j*W+i;
            double value=pixels[k];
            sum+=value;
            squared+=value*value;
            delta+=Math.abs(value-last[k]);
            last[k]=value;
            samples++;
        }
        double mean=sum/samples;
        if(phase==0)caveFirst[pass]=Math.sqrt(Math.max(0,squared/samples-mean*mean));
        if(phase>=PERIOD/2) {
            caveMean[pass]+=mean*2/PERIOD;
            caveDelta[pass]+=delta/samples*2/PERIOD;
        }
        if(phase==PERIOD-1) {
            System.out.printf(Locale.ROOT,"CAVE GI pass=%d first sigma=%.3f mean=%.3f delta=%.3f%n",
                    pass,caveFirst[pass],caveMean[pass],caveDelta[pass]);
            if((pass&1)!=0 && Integer.getInteger("voxlumen.filter",2)==2) {
                int base=pass-1;
                String surface=pass==1?"Cave wall":pass==3?"Waterfall":pass==5?"Pool bed":"Submerged camera";
                check(caveFirst[pass]<.7*caveFirst[base],surface+" noise on the first visible frame");
                // Reconstruction already damps sub-code-value changes.
                check(caveDelta[pass]<.8*caveDelta[base]+(sr?.02:0.),surface+" noise after settling");
                check(caveMean[base]>2 && caveMean[pass]>=.85*caveMean[base],surface+" lost lava illumination");
            }
        }
    }

    private static void lavaPixels(ByteBuffer b,double[] y,int phase,boolean sr) {
        double mean=0,high=0,delta=0;
        for(int j=H/2-48;j<H/2+48;j++)for(int i=W/2-64;i<W/2+64;i++) {
            int k=j*W+i;
            mean+=y[k];
            high+=Math.abs(y[k]-.25*(y[k-1]+y[k+1]+y[k-W]+y[k+W]));
            delta+=Math.abs(y[k]-last[k]);
            if(!sr && phase==0)reference[k]=b.getInt(4*k);
            if(!sr && phase==48)check(reference[k]==b.getInt(4*k),"Old dimension leaked into fresh lava frame");
        }
        System.arraycopy(y,0,last,0,y.length);
        int area=96*128;
        if(phase==0)lavaFirst=high/area;
        if(phase>=31 && phase<47) {
            lavaMean+=mean/(16*area);
            lavaSpatial+=high/(16*area);
            lavaTemporal+=delta/(16*area);
        }
        if(phase==47)check(mean/area>lavaMean+40,"Dimension switch did not replace dark history");
        if(phase==48) {
            System.out.printf(Locale.ROOT,"LAVA GI firstHF=%.3f mean=%.3f stableHF=%.3f delta=%.3f%n",
                    lavaFirst,lavaMean,lavaSpatial,lavaTemporal);
            if(!sr && Integer.getInteger("voxlumen.filter",2)==2) {
                check(lavaMean>3 && lavaMean<40,"Missing or clipped indirect lava light");
                check(lavaFirst<4 && lavaSpatial<1 && lavaTemporal<1,"Unstable skyless lava irradiance");
            }
        }
    }
}
