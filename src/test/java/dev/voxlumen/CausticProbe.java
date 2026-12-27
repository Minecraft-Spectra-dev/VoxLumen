package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.*;
import static dev.voxlumen.WaterChecks.require;

/** An untextured, stepped pool plus a uniform receiver viewed from below the surface. */
final class CausticProbe {
    private enum Shot { SHORE, MONO, OFF, LATER, PAUSED, LONG_WAVES, BELOW, SCROLL, REPEAT, STILL, FROZEN, SHADE, LOW_SUN, NIGHT }
    static final int FRAMES=Shot.values().length;
    private static final int SAND=0xff9cc5da;
    private static long[] lit,moving;
    private static float[] submerged;

    private static void floor(ByteBuffer b,float x,float u,float z,float v,float y,int color,int flags) {
        quad(b,color,flags,x,y,z,x,y,v,u,y,v,u,y,z);
    }
    private static void wall(ByteBuffer b,float x,float z,float u,float v,float bottom,float top) {
        quad(b,SAND,0,x,bottom,z,u,bottom,v,u,top,v,x,top,z);
    }
    private static void patch(WaterMap map,boolean ice,int offset) {
        float[] columns=new float[6*7*3];
        int i=0;
        for(int z=0;z<7;z++)for(int x=0;x<6;x++) {
            columns[i++]=x+.5f;columns[i++]=0;columns[i++]=z+.5f;
        }
        var covers=new BitSet();
        if(ice)covers.set(0,columns.length/3);
        map.add(new WaterMap.Tile(columns,covers),offset-3,0,-4);
        map.finish();
    }
    static Vec3 mesh(Frame frame,int index,WaterPass water,RenderSize size) {
        Shot shot=Shot.values()[index];
        boolean below=index>=Shot.BELOW.ordinal();
        // Translate by an exact number of pixels across a four-block cache recenter.
        double eyeX=switch(shot){
            case BELOW -> 1.86;
            case REPEAT -> 1.86+23.97/4;
            case SCROLL -> 1.86+2*.96*.74*(size.width()/5)/size.width();
            default -> 0;
        };
        var eye=below?new Vec3(eyeX,-.15,0):new Vec3(0,2.35,3.4);
        var b=frame.dynamicUpload.mapped.clear();
        if(below) {
            int offset=shot==Shot.REPEAT?6:0;
            floor(b,offset-3,offset+3,-4,3,-.89f,-1,0);
            if(shot==Shot.SHADE)floor(b,-8,8,-8,8,1,-1,0);
        } else {
            floor(b,-3,3,-4,3,-1.89f,SAND,0);
            floor(b,-3,3,0,3,-.89f,SAND,0);
            wall(b,-3,0,3,0,-1.89f,-.89f);
            for(float x:new float[]{-3,3})wall(b,x,-4,x,3,-1.89f,.11f);
            for(float z:new float[]{-4,3})wall(b,-3,z,3,z,-1.89f,.11f);
            floor(b,-20,-3,-20,20,.11f,SAND,0);
            floor(b,3,20,-20,20,.11f,SAND,0);
            floor(b,-3,3,-20,-4,.11f,SAND,0);
            floor(b,-3,3,3,20,.11f,SAND,0);
        }
        int waterX=shot==Shot.REPEAT?6:0;
        floor(b,waterX-3,waterX+3,-4,3,0,0xffe4763f,GLASS|WATER);
        var view=frame.sceneUpload.mapped;
        float s=below?1:.68f,c=(float)Math.sqrt(1-s*s);
        float sunY=shot==Shot.LOW_SUN?.16f:shot==Shot.NIGHT?-.8f:.8f;
        view.putFloat(12,.96f).putFloat(20,c).putFloat(24,-s).putFloat(28,.54f)
                .putFloat(36,-s).putFloat(40,-c).putFloat(96,0).putFloat(108,0)
                .putFloat(112,(float)Math.sqrt(1-sunY*sunY)).putFloat(116,sunY).putFloat(120,0)
                .putInt(164,1).putInt(172,below?1:0).putLong(176,0).putLong(184,0);
        View.writeShadows(view.position(Frame.SHADOW_OFFSET),67,100);
        view.position(Frame.HEADER);
        if(index==0 || below)water.map.invalidate();
        boolean changed=water.map.begin(eye.x,eye.y,eye.z);
        if(changed)patch(water.map,shot==Shot.FROZEN,shot==Shot.REPEAT?6:0);
        if(shot==Shot.SCROLL)require(water.map.moveX==4,"Missing cache recenter");
        var cfg=switch(shot){
            case LONG_WAVES -> Config.defaults().water();
            case PAUSED,SCROLL,REPEAT -> new Config.Water(true,100,100,0,1,100);
            case STILL -> new Config.Water(false,100,100,100,1,100);
            case MONO -> new Config.Water(true,100,100,100,1,100,85,0);
            case OFF -> new Config.Water(true,100,100,100,1,100,0,100);
            case LOW_SUN -> new Config.Water(true,200,25,100,2,100,100,200);
            default -> new Config.Water(true,100,100,100,1,100);
        };
        double seconds=8.+Math.max(0,index-Shot.OFF.ordinal())*.17;
        water.prepare(frame,eye,size,seconds,cfg,changed,true,below,null);
        return eye;
    }
    private static float channel(long rgb,int shift){
        return Float.float16ToFloat((short)(rgb>>>shift));
    }
    // On the uniform white floor the guide's material response is the actual
    // camera-path transmittance. Remove it before comparing different view rays.
    private static float floorLight(ByteBuffer guides,int i) {
        float transmission=Float.float16ToFloat(guides.getShort(16*i+8));
        require(transmission>.8f && transmission<1,"Missing water path on white receiver");
        return Float.float16ToFloat(guides.getShort(16*i+2))/transmission;
    }
    // Inspect the linear lighting before tone mapping and NGX. A colored albedo or
    // the water's own absorption must not count as evidence of dispersion.
    static void pixels(ByteBuffer src,ByteBuffer guides,RenderSize size,int f,Reconstruction mode) {
        Shot shot=Shot.values()[f];
        if(shot.ordinal()<=Shot.LATER.ordinal() || shot==Shot.BELOW || shot==Shot.LONG_WAVES) {
            int[] data=new int[W*H];
            src.asIntBuffer().get(data);
            save("caustics",shot,data,mode);
        }
        int w=size.width(),h=size.height();
        long[] light=new long[w*h];
        int warm=0,cool=0,ridges=0,shade=0,changed=0;
        double sum=0,square=0,peak=0;
        for(int i=0;i<light.length;i++){
            long rgb=light[i]=guides.getLong(16*i);
            float r=channel(rgb,0),g=channel(rgb,16),b=channel(rgb,32);
            require(Float.isFinite(r+g+b) && Math.min(r,Math.min(g,b))>=0,"Invalid water lighting");
            sum+=g;square+=g*g;peak=Math.max(peak,g);
            if(shot==Shot.MONO){
                require(g==channel(lit[i],16),"Dispersion changed the reference wavelength");
                float dr=channel(lit[i],0)-r,db=channel(lit[i],32)-b;
                if(dr>.02 && db<-.02)warm++;
                if(dr<-.02 && db>.02)cool++;
            } else if(shot==Shot.OFF){
                float on=channel(lit[i],16);
                if(i/w<h/3 && on>g+.35)ridges++;
                if(g<.06 && i%w>w*3/4 && i/w>h/2){
                    require(on<.07,"Caustics lit a cast shadow");
                    shade++;
                }
            } else if(shot==Shot.LATER && Math.abs(channel(lit[i],16)-g)>.15)changed++;
        }
        int count=light.length;
        double mean=sum/count,sd=Math.sqrt(Math.max(0,square/count-mean*mean));
        System.out.printf("Caustics %s | green mean %.3f deviation %.3f peak %.3f%n",shot,mean,sd,peak);
        switch(shot){
            case SHORE -> lit=light;
            case MONO -> {
                System.out.printf("  Opposed red and blue fringes: %d warm, %d cool%n",warm,cool);
                require(Math.min(warm,cool)>count/30,"Missing spectral split");
                require(warm+cool<count/5,"Dispersion spread across the quiet water");
            }
            case OFF -> {
                System.out.printf("  Focused shallows: %d pixels, shadow: %d pixels%n",ridges,shade);
                require(ridges>count/80 && shade>count/80,"Shallow focus or shadow missing");
            }
            case LATER -> {
                require(changed>count/5,"Stationary caustics on moving water");
                moving=light;
            }
            case PAUSED -> require(Arrays.equals(light,moving),"Water pause changed focused light");
            case BELOW -> {
                require(sd>.3 && mean>.7 && mean<2.,"No underwater focus or unstable energy");
                submerged=new float[count];
                for(int i=0;i<count;i++)submerged[i]=floorLight(guides,i);
            }
            case SCROLL -> {
                double error=0;
                for(int y=0;y<h;y++)for(int x=0;x<w/2;x++){
                    int i=y*w+x;
                    error+=Math.abs(submerged[i+w/5]-floorLight(guides,i));
                }
                error/=h*(w/2);
                System.out.printf("  Cache recenter | mean absolute HDR error %.6f%n",error);
                require(error<.005,"Caustic pattern moved with camera");
            }
            case REPEAT -> {
                // Compare two fully lit patches one old projection tile apart.
                double x=0,y=0,xx=0,yy=0,xy=0;
                int n=0;
                for(int j=0;j<h;j++)for(int i=0;i<w/2;i++){
                    int k=j*w+i;
                    double a=submerged[k],b=floorLight(guides,k);
                    x+=a;y+=b;xx+=a*a;yy+=b*b;xy+=a*b;n++;
                }
                double corr=(n*xy-x*y)/Math.sqrt((n*xx-x*x)*(n*yy-y*y));
                System.out.printf("  Adjacent patches | correlation %.5f%n",corr);
                require(Math.abs(corr)<.55,"Caustics repeat across neighboring tiles");
            }
            case LONG_WAVES -> require(sd>.24 && peak<6 && peak>1.20,"Poor long-wave focus");
            case STILL,FROZEN,NIGHT -> require(sd<.05,"Wave pattern on still water, under ice or at night");
            case SHADE -> require(peak<.0001,"Light leaked under a roof");
            case LOW_SUN -> require(mean>.1 && peak<32,"Invalid low-angle caustics");
        }
    }
}
