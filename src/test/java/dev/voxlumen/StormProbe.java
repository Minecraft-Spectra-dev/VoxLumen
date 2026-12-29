package dev.voxlumen;

import net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.Vec3;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import static dev.voxlumen.Geometry.*;

/** Matched, unjittered captures isolate subpixel precipitation from camera and reconstruction noise. */
final class StormProbe {
    private enum Shot {
        DRY, RAIN, RAIN_LATER, SNOW, SNOW_LATER, BORDER, WALL, BLOCKED, PANE, WINDOW, WINDOW_LATER,
        ROOF, CLEAR_AGAIN, PAUSED, OVERCAST, THUNDER, METERED_RAIN, METERED_LATER,
        GROUND, SPLASH, FALLING, FROST, FROST_CONTROL,
        LAKE, WET_LAKE, RIPPLE, SNOW_LAKE, SNOW_CONTROL
    }
    private static final int AIR_FRAMES=Shot.values().length;
    static final int W=1280,H=720,FRAMES=AIR_FRAMES+PuddleProbe.FRAMES;
    private static final EnumMap<Shot,int[]> captures=new EnumMap<>(Shot.class);
    static boolean lake(int f) { return f==Shot.LAKE.ordinal() || f==Shot.WET_LAKE.ordinal(); }

    static void reflections(ByteBuffer guides,ByteBuffer samples) {
        int count=0, near=0;
        check(samples.capacity()==guides.capacity(),"Incomplete RR lake samples");
        for(int i=0;i<samples.capacity()/16;i++) {
            if((guides.getInt(16*i+12)&0xc0000000)!=0xc0000000)continue;
            // rr_prepare reprojects reflections from abs(sample.age). The sign marks a transmitted bed hit.
            float t=Math.abs(Float.float16ToFloat(samples.getShort(16*i+6)));
            check(Float.isFinite(t) && t>0,"RR lost water reflection distance");
            if(t<32)near++;
            count++;
        }
        System.out.printf("RR lake hits %d, reflected posts %d%n",count,near);
        check(near>100 && count>near,"RR failed to distinguish reflected posts from sky");
    }
    static void quad(ByteBuffer b,int color,int flags,float... xyz) {
        for(int i=0;i<4;i++) b.putFloat(xyz[3*i]).putFloat(xyz[3*i+1]).putFloat(xyz[3*i+2])
                .putFloat(0).putFloat(0).putInt(color).putInt(flags);
    }
    static void wall(ByteBuffer b,float z,int color,int flags) {
        quad(b,color,flags,-40,-30,z,40,-30,z,40,30,z,-40,30,z);
    }
    static int mesh(Frame frame,int f,WaterPass water,RenderSize size) {
        if(f>=AIR_FRAMES)return PuddleProbe.mesh(frame,f-AIR_FRAMES);
        Shot shot=Shot.values()[f];
        boolean lake=shot.ordinal()>=Shot.LAKE.ordinal();
        boolean ground=shot.ordinal()>=Shot.GROUND.ordinal() && !lake;
        boolean sky=shot==Shot.OVERCAST || shot==Shot.THUNDER;
        boolean rain=switch(shot) {
            case DRY, WALL, PANE, CLEAR_AGAIN, LAKE -> false;
            default -> true;
        };
        boolean snow=shot==Shot.SNOW || shot==Shot.SNOW_LATER || shot==Shot.SNOW_LAKE || shot==Shot.SNOW_CONTROL
                || shot==Shot.FROST || shot==Shot.FROST_CONTROL;
        boolean window=shot==Shot.WINDOW || shot==Shot.WINDOW_LATER;
        boolean later=shot==Shot.RAIN_LATER || shot==Shot.SNOW_LATER || shot==Shot.WINDOW_LATER
                || shot==Shot.METERED_LATER;
        var weather=new WeatherRenderState();
        weather.radius=10;
        weather.intensity=1;
        for(int x=-10;rain && x<=10;x++)for(int z=-10;z<=10;z++) {
            if(shot==Shot.BORDER && Math.abs(x)<=1)continue;
            if((shot==Shot.BLOCKED || window) && z>=-2)continue;
            int lo=lake || ground ? 64 : shot==Shot.ROOF ? 73 : 55;
            var c=new ColumnInstance(x,z,lo,75,0,0,0xf00000);
            (snow || shot==Shot.BORDER && x>0 ? weather.snowColumns : weather.rainColumns).add(c);
        }
        var settings=ProbeSettings.baseline();
        settings.setProperty("volumetricClouds",Boolean.toString(sky || lake));
        settings.setProperty("cloudSpeed","0");
        settings.setProperty("denoise","0");
        if(shot==Shot.METERED_RAIN || shot==Shot.METERED_LATER)settings.setProperty("autoExposure","HISTOGRAM");
        var cfg=Config.parse(settings);
        var view=frame.sceneUpload.mapped;
        view.putFloat(96,0).putFloat(108,0).putFloat(124,0).putInt(164,1).putInt(Frame.FLAGS_OFFSET,View.flags(cfg));
        view.putLong(176,0).putLong(184,0);
        var eye=new Vec3(.5,65.625,.5);
        long tick=later?68:65;
        view.position(13*16);
        View.writeAtmosphere(view,eye,tick/20.,cfg,true);
        Weather.writeColumns(view,weather,eye,tick,0,shot==Shot.THUNDER ? 1:0,true);
        if(shot==Shot.SPLASH || shot==Shot.FALLING || shot==Shot.FROST_CONTROL) {
            var drops=new RainImpacts();
            for(int x=-7;x<=7;x++)for(int z=-8;z<0;z++)
                drops.drop(x+.38,64,z+.24);
            if(shot==Shot.FALLING)drops.advance();
            int[] hits=new int[441];
            drops.capture(hits,eye);
            Weather.writeImpacts(view,hits,.84f);
        }
        water.prepare(frame,eye,size,tick/20.,cfg.water(),false,lake,false,null);
        // Change only the droplet-ring clock. Camera, wind spectrum, sky and airborne drops stay fixed.
        if(shot==Shot.RIPPLE || shot==Shot.SNOW_CONTROL)view.putFloat(Weather.WATER_CLOCK,12.8f);
        view.position(Frame.HEADER);
        var b=frame.dynamicUpload.mapped.clear();
        if(lake) {
            quad(b,0xffce8742,GLASS|WATER,-90,-1.75f,0,90,-1.75f,0,90,-1.75f,-88,-90,-1.75f,-88);
            for(int i=-6;i<=6;i++) {
                float x=3*i;
                quad(b,0xff447aff,5<<8,x,-2,-18,x+1,-2,-18,x+1,1,-18,x,1,-18);
            }
        } else if(sky)wall(b,5,-1,0);
        else {
            wall(b,-24,0xff857771,2<<8);
            if(ground)quad(b,0xff948479,2<<8,-20,-1.625f,0,20,-1.625f,0,20,-1.625f,-20,-20,-1.625f,-20);
            if(shot==Shot.BLOCKED || shot==Shot.WALL)wall(b,-1.5f,0xff416384,2<<8);
            if(window || shot==Shot.PANE) {
                wall(b,-1.3f,0x10ffffff,GLASS|FULL_GLASS);
                wall(b,-1.4f,0x10ffffff,GLASS|FULL_GLASS);
            }
        }
        return b.position()/QUAD;
    }
    private static int change(Shot a,Shot b,int x0,int x1,int y0,int y1,int cutoff) {
        int total=0;
        for(int y=y0;y<y1;y++)for(int x=x0;x<x1;x++) {
            int i=y*W+x;
            int d=Math.abs((captures.get(a)[i]&255)-(captures.get(b)[i]&255));
            if(d>cutoff)total++;
        }
        return total;
    }
    private static int delta(Shot a,Shot b) {return change(a,b,0,W,0,H,4);}
    static void save(Enum<?> shot,int[] data,Reconstruction mode) {
        save("storm",shot,data,mode);
    }
    static void save(String folder,Enum<?> shot,int[] data,Reconstruction mode) {
        var image=new BufferedImage(W,H,BufferedImage.TYPE_INT_RGB);
        for(int y=0;y<H;y++)for(int x=0;x<W;x++) {
            int c=data[y*W+x];
            image.setRGB(x,H-1-y,((c&255)<<16)|(c&0xff00)|((c>>>16)&255));
        }
        try {
            var dir=Files.createDirectories(Path.of("build/gpu-test",folder,mode.name()));
            ImageIO.write(image,"png",dir.resolve(shot.name()+".png").toFile());
        } catch(IOException e) { throw new UncheckedIOException(e); }
    }
    private static void check(boolean ok,String message) { if(!ok)throw new AssertionError(message); }
    // In the fixed snow shot all backdrop red values are below 105. Measure
    // connected silhouettes rather than accepting a field of moving pinpoints
    // or enlarged, solid discs. Edge-on slivers don't count as open crystals.
    private static void checkCrystals(int[] data) {
        var seen=new java.util.BitSet(data.length);
        var queue=new java.util.ArrayDeque<Integer>();
        int open=0,total=0,large=0,covered=0;
        for(int start=0;start<data.length;start++) {
            if((data[start]&255)<110 || seen.get(start))continue;
            seen.set(start);
            queue.add(start);
            int left=W,right=0,low=H,high=0,area=0;
            while(!queue.isEmpty()) {
                int p=queue.removeFirst(),x=p%W,y=p/W;
                left=Math.min(left,x);right=Math.max(right,x);
                low=Math.min(low,y);high=Math.max(high,y);
                area++;
                for(int v=Math.max(0,y-1);v<=Math.min(H-1,y+1);v++)
                for(int u=Math.max(0,x-1);u<=Math.min(W-1,x+1);u++) {
                    int q=v*W+u;
                    if((data[q]&255)<110 || seen.get(q))continue;
                    seen.set(q);
                    queue.add(q);
                }
            }
            total++;
            covered+=area;
            int w=right-left+1,h=high-low+1;
            if(Math.max(w,h)>=10 && Math.min(w,h)>=6) {
                large++;
                if(area<.60*w*h)open++;
            }
        }
        System.out.printf("Snow | %d silhouettes, %d large, %d open, %d covered pixels%n",total,large,open,covered);
        check(open>=24 && open*2>large && large*10>total,"Lost snowflake size or branching");
        check(covered>W*H/300 && covered<W*H/30,"Snow is too sparse or obscures the scene");
    }
    private static long[] before;
    // DLSS exposure adaptation and reconstruction may vary even after a reset.
    // Read the actual HDR direct term to isolate just the rain-induced change.
    private static void checkRings(Shot shot,ByteBuffer guides) {
        if(shot!=Shot.WET_LAKE && shot!=Shot.SNOW_LAKE && shot!=Shot.RIPPLE && shot!=Shot.SNOW_CONTROL)return;
        int n=guides.capacity()/16;
        if(shot==Shot.WET_LAKE || shot==Shot.SNOW_LAKE) {
            before=new long[n];
            for(int i=0;i<n;i++)before[i]=guides.getLong(16*i);
            return;
        }
        int moved=0;
        for(int i=0;i<n;i++)if(before[i]!=guides.getLong(16*i)) {
            check(i<n/2,"Ripple above horizon");
            moved++;
        }
        System.out.printf("Ripple HDR %s | %d / %d pixels%n",shot,moved,n);
        if(shot==Shot.RIPPLE)check(moved>n/1000,"Missing rain rings");
        else check(moved==0,"Rain rings in snow");
    }
    static void pixels(ByteBuffer src,ByteBuffer guides,int f,Reconstruction mode) {
        if(f>=AIR_FRAMES) {
            PuddleProbe.pixels(src,guides,f-AIR_FRAMES,mode);
            return;
        }
        var shot=Shot.values()[f];
        var data=new int[W*H];
        src.asIntBuffer().get(data);
        captures.put(shot,data);
        for(int c:data)check((c>>>24)==255,"Storm alpha");
        save(shot,data,mode);
        if(shot==Shot.SNOW || shot==Shot.SNOW_LATER)checkCrystals(data);
        checkRings(shot,guides);
        System.out.printf("Storm %s | center %08x | changed %d%n",shot,data[H/2*W+W/2],delta(Shot.DRY,shot));
        if(f!=AIR_FRAMES-1)return;
        int rain=delta(Shot.RAIN,Shot.RAIN_LATER),snow=delta(Shot.SNOW,Shot.SNOW_LATER);
        int window=delta(Shot.WINDOW,Shot.WINDOW_LATER),wall=delta(Shot.WALL,Shot.BLOCKED);
        System.out.printf("Storm | rain %d snow %d window %d wall %d%n",rain,snow,window,wall);
        check(rain>3000 && rain<W*H/3 && snow>1000 && snow<W*H/3,"Missing or excessive motion");
        check(delta(Shot.DRY,Shot.CLEAR_AGAIN)==0 && delta(Shot.RAIN,Shot.PAUSED)==0,"History leaked into weather");
        check(window>2000 && wall==0 && delta(Shot.DRY,Shot.ROOF)==0,"Window, roof or solid occlusion");
        check(change(Shot.BORDER,Shot.DRY,W/2-60,W/2+60,0,H,4)==0,"Precipitation in a dry strip");
        check(change(Shot.BORDER,Shot.SNOW,0,W/4,0,H,16)>1000 &&
              change(Shot.BORDER,Shot.RAIN,3*W/4,W,0,H,16)>1000,"Mixed biome populations");
        // The meter must lift the dark backdrop while the weather scratch
        // buffer keeps moving drops visible on every reconstruction path.
        int moving=delta(Shot.METERED_RAIN,Shot.METERED_LATER);
        int center=H/2*W+W/2;
        check((captures.get(Shot.METERED_RAIN)[center]&255)>(captures.get(Shot.RAIN)[center]&255)+15 &&
                moving>3000 && moving<W*H/3,"Auto exposure and precipitation did not compose");
        check(delta(Shot.THUNDER,Shot.OVERCAST)>W*H/2,"Thunder did not change sky");
        int spray=change(Shot.GROUND,Shot.SPLASH,0,W,0,H/2,15);
        System.out.printf("Ground spray | %d pixels%n",spray);
        check(spray>200 && delta(Shot.SPLASH,Shot.FALLING)>200,"Missing or stationary splashes");
        check(change(Shot.GROUND,Shot.SPLASH,0,W,H/2,H,15)==0 &&
                change(Shot.FROST,Shot.FROST_CONTROL,0,W,0,H,15)==0,"Splashes in sky or snow");
        if(mode==Reconstruction.NATIVE) {
            check(change(Shot.WET_LAKE,Shot.RIPPLE,0,W,0,H/2,2)>100 &&
                    change(Shot.WET_LAKE,Shot.RIPPLE,0,W,H/2,H,4)==0,"Missing or misplaced rain rings");
            check(delta(Shot.SNOW_LAKE,Shot.SNOW_CONTROL)==0,"Rain rings in snow");
        }
        captures.clear();
        before=null;
    }
}
