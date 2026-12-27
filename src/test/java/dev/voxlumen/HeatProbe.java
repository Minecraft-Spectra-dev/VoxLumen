package dev.voxlumen;

import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import javax.imageio.ImageIO;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.W;
import static org.lwjgl.vulkan.VK12.*;

/** Use the installed client sprites. Freeze the atlas, camera and jitter to isolate material motion. */
final class HeatProbe {
    private enum Shot { LAKE, LATER, WRAP, PAUSED, FIRE, RISING, STILL, SMOKY, TRACKED,
                        FRONT, SIDE, ABOVE, SLICE, BLOCKED, MIRROR,
                        BOTH_ON, FIRE_OFF, BOTH_OFF, LAVA_OFF, RESTORED }
    private static final String[] SPRITES={"block/lava_still","block/lava_flow","block/fire_0","block/soul_fire_1",
            "block/campfire_fire","block/torch","block/soul_torch","block/copper_torch","particle/flame",
            "particle/big_smoke_0"};
    static final int FRAMES=Shot.values().length, ATLAS=SPRITES.length*32;
    static int opaque;
    private static int[] first;
    private static int[] previous;
    private static ByteBuffer previousGuides,firstGuides;
    static boolean switching(int f) { return f>=Shot.BOTH_ON.ordinal(); }

    static void atlas(Gpu gpu,VkCommandBuffer cmd,StorageImage image) {
        var transfer=gpu.upload(ATLAS*32*4,Gpu.UPLOAD);
        gpu.later(transfer::close);
        for(int i=0;i<SPRITES.length;i++) {
            String path="/assets/minecraft/textures/"+SPRITES[i]+".png";
            try(var stream=HeatProbe.class.getResourceAsStream(path)) {
                var img=ImageIO.read(Objects.requireNonNull(stream,path));
                for(int y=0;y<32;y++)for(int x=0;x<32;x++) {
                    int c=img.getRGB(x*img.getWidth()/32,y*img.getWidth()/32);
                    transfer.mapped.putInt((y*ATLAS+i*32+x)*4,(c&0xff00ff00)|((c&255)<<16)|((c>>>16)&255));
                }
            } catch(IOException e) { throw new UncheckedIOException(e); }
        }
        try(var s=MemoryStack.stackPush()) {
            var region=VkBufferImageCopy.calloc(1,s);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(ATLAS,32,1);
            vkCmdCopyBufferToImage(cmd,transfer.handle,image.image,VK_IMAGE_LAYOUT_GENERAL,region);
        }
    }

    private static void quad(ByteBuffer b,int slot,int flags,float... xyz) {
        for(int i=0;i<4;i++) {
            float u=i==0 || i==3?.001f:.999f,v=i<2?.999f:.001f;
            b.putFloat(xyz[i*3]).putFloat(xyz[i*3+1]).putFloat(xyz[i*3+2])
             .putFloat((slot+u)/SPRITES.length).putFloat(v).putInt(-1).putInt(flags);
        }
    }

    static int mesh(Frame frame,int f) {
        var shot=Shot.values()[f];
        var v=frame.sceneUpload.mapped;
        v.putFloat(20,.8772685f).putFloat(24,-.48f).putFloat(36,-.48f).putFloat(40,-.8772685f);
        v.putFloat(96,0).putFloat(108,0).putFloat(124,0);
        v.putFloat(128,.23f).putFloat(132,.06f).putFloat(136,.035f).putFloat(140,0);
        v.putLong(176,0).putLong(184,0);
        var eye=new Vec3(0,33.5,0);
        v.position(13*16);
        View.writeAtmosphere(v,eye,0,Config.parse(ProbeSettings.baseline()),false);
        Weather.writeColumns(v,new WeatherRenderState(),eye,shot==Shot.LATER?16:0,0,0,false);
        if(shot==Shot.WRAP)v.putFloat(Frame.WEATHER_OFFSET+8,1024);
        v.position(Frame.HEADER);
        var b=frame.dynamicUpload.mapped.clear();
        if(shot.ordinal()>=Shot.BOTH_ON.ordinal())return switches(b,v,shot);
        if(shot.ordinal()>=Shot.FRONT.ordinal())return volume(b,v,shot);
        if(shot.ordinal()>=Shot.FIRE.ordinal())return fires(b,v,shot);
        int lava=material(0,SPRITES[0],0),flow=material(0,SPRITES[1],0);
        for(int x=-18;x<18;x++)for(int z=0;z>=-22;z--) {
            if(x==-1 && z==-3)continue;
            quad(b,0,lava,x,-1.5f,z,x+1,-1.5f,z,x+1,-1.5f,z-1,x,-1.5f,z-1);
        }
        for(int y=-2;y<3;y++)
            quad(b,1,flow,2,y,-5,3,y,-5,3,y+1,-5,2,y+1,-5);
        opaque=b.position()/QUAD;
        return opaque;
    }

    private static int switches(ByteBuffer b,ByteBuffer v,Shot shot) {
        var p=ProbeSettings.baseline();
        p.setProperty("volumetricFire",String.valueOf(shot!=Shot.FIRE_OFF && shot!=Shot.BOTH_OFF));
        p.setProperty("enhancedLava",String.valueOf(shot!=Shot.LAVA_OFF && shot!=Shot.BOTH_OFF));
        var config=Config.parse(p);
        v.putInt(Frame.FLAGS_OFFSET,View.flags(config)).putInt(164,1);
        v.putFloat(20,1).putFloat(24,0).putFloat(36,0).putFloat(40,-1);
        // The left and right halves are independent. Keep the same atlas,
        // camera and time across a complete toggle cycle.
        quad(b,0,material(0,SPRITES[0],0),-2,-1,-2,-.25f,-1,-2,-.25f,1,-2,-2,1,-2);
        opaque=1;
        int flags=material(CUTOUT,SPRITES[2],0);
        if(config.volumetricFire())new FireVolume(1,0,-2,.55f,.72f,.46f,flags).write(b);
        else quad(b,2,flags,.45f,-.72f,-2,1.55f,-.72f,-2,1.55f,.72f,-2,.45f,.72f,-2);
        return b.position()/QUAD;
    }

    private static int volume(ByteBuffer b,ByteBuffer v,Shot shot) {
        // Orbit a fixed point in world space. The same volume must be visible
        // from directly overhead, and a wall halfway through it must truncate it.
        boolean side=shot==Shot.SIDE,top=shot==Shot.ABOVE;
        float x=side?2:0,y=top?2:0,z=side||top?0:2;
        v.putFloat(0,side?0:1).putFloat(8,side?-1:0);
        v.putFloat(20,top?0:1).putFloat(24,top?-1:0);
        v.putFloat(32,-x/2).putFloat(36,-y/2).putFloat(40,-z/2);
        v.putInt(164,1).putFloat(128,0).putFloat(132,0).putFloat(136,0);
        v.position(13*16);
        View.writeAtmosphere(v,new Vec3(x,y,z),0,Config.parse(ProbeSettings.baseline()),false);
        Weather.writeColumns(v,new WeatherRenderState(),new Vec3(x,y,z),0,0,0,false);
        v.position(Frame.HEADER);
        opaque=0;
        if(shot==Shot.MIRROR) {
            StormProbe.wall(b,-.75f,0xff000000,METAL);
            z=-.5f; // Behind the camera, two blocks from the reflected eye.
            opaque=1;
        } else if(shot==Shot.SLICE || shot==Shot.BLOCKED) {
            StormProbe.wall(b,shot==Shot.BLOCKED?-1:-1.77f,0xff000000,0);
            opaque=1;
        }
        new FireVolume(-x,-y,-z,.49f,.68f,.49f,FLAME|15<<EMISSION).write(b);
        return opaque+FireVolume.FACES;
    }

    private static int fires(ByteBuffer b,ByteBuffer view,Shot shot) {
        view.putFloat(20,1).putFloat(24,0).putFloat(36,0).putFloat(40,-1);
        view.putFloat(Frame.WEATHER_OFFSET+8,shot==Shot.RISING?.23f:0);
        if(shot==Shot.TRACKED)view.putInt(Frame.WEATHER_OFFSET+16,9);
        view.putFloat(128,.24f).putFloat(132,.24f).putFloat(136,.26f);
        view.putInt(164,1);
        // A thin opaque blocker in front of the first flame.
        StormProbe.quad(b,0xff202020,0,-1.28f,.03f,-1.5f,-1.22f,.03f,-1.5f,
                -1.22f,.4f,-1.5f,-1.28f,.4f,-1.5f);
        opaque=1;
        for(int i=0;i<4;i++) {
            int slot=i==3?2:i+2;
            int flags=i==3?DYNAMIC|PARTICLE|CUTOUT|FLAME|15<<EMISSION:material(CUTOUT,SPRITES[slot],0);
            float x=-1.65f+i*1.10f;
            new FireVolume(x,.62f,-1.9f,.47f,.57f,.35f,flags).write(b);
        }
        for(int i=0;i<3;i++) {
            float x=-1.5f+i*.6f;
            int slot=5+i;
            int flags=material(CUTOUT,SPRITES[slot],0);
            // Use the same narrow UVs as the standing torch shaft.
            int start=b.position();
            quad(b,slot,flags,x-.0625f,-1,-1.6f,x+.0625f,-1,-1.6f,x+.0625f,-.375f,-1.6f,x-.0625f,-.375f,-1.6f);
            for(int k=0;k<4;k++) {
                b.putFloat(start+k*STRIDE+12,(slot+(k==1||k==2?9:7)/16f)/SPRITES.length);
                b.putFloat(start+k*STRIDE+16,k<2?.999f:.375f);
            }
            new FireVolume(x,-.207f,-1.6f,.112f,.18f,.112f,(flags&~FIRE_KIND)|WICK).write(b);
        }
        new FireVolume(.3f,-.418f,-1.6f,.055f,.082f,.055f,CUTOUT|WICK|3<<EMISSION).write(b);
        quad(b,8,CUTOUT|DYNAMIC|PARTICLE|WICK|15<<EMISSION,.70f,-.6f,-1.6f,1.1f,-.6f,-1.6f,
                1.1f,-.2f,-1.6f,.70f,-.2f,-1.6f);
        quad(b,5,CUTOUT|DYNAMIC|TORCH|14<<EMISSION,1,-1,-1.6f,2,-1,-1.6f,2,0,-1.6f,1,0,-1.6f);
        new FireVolume(1.5f,-.22f,-1.6f,0,.155f,0,DYNAMIC|ITEM_TORCH|14<<EMISSION).write(b);
        if(shot==Shot.SMOKY) {
            for(int i=0;i<6;i++) {
                float z=-1.65f-i*.025f;
                quad(b,9,DYNAMIC|PARTICLE|CUTOUT|SMOKE,-1.85f,0,z,-1.25f,0,z,-1.25f,.6f,z,-1.85f,.6f,z);
            }
        }
        return b.position()/QUAD;
    }

    private static void require(boolean ok,String message) {
        if(!ok)throw new AssertionError(message);
    }
    static void pixels(ByteBuffer src,ByteBuffer guides,RenderSize size,int f,Reconstruction mode) {
        var shot=Shot.values()[f];
        var data=new int[src.remaining()/4];
        src.asIntBuffer().get(data);
        StormProbe.save("heat",shot,data,mode);
        if(switching(f)) {
            var raw=guides.slice(0,size.width()*size.height()*16);
            if(shot==Shot.BOTH_ON) {
                first=data;
                firstGuides=ByteBuffer.allocate(raw.remaining()).put(raw.duplicate()).flip();
                previousGuides=ByteBuffer.allocate(raw.remaining());
            } else {
                int left=0,right=0,drift=0;
                for(int i=0;i<data.length;i++) {
                    if(Math.abs((data[i]>>>8&255)-(previous[i]>>>8&255))>10) {
                        if(i%W<W/2)left++;else right++;
                    }
                    if(Math.abs((data[i]>>>8&255)-(first[i]>>>8&255))>10)drift++;
                }
                boolean lava=shot==Shot.BOTH_OFF || shot==Shot.RESTORED;
                // DLSS can change pixels on either side when scene luminance changes.
                // Compare all 16 bytes per pixel before reconstruction for isolation.
                int pitch=size.width()*16,split=(size.width()/2)*16;
                for(int y=0;y<size.height();y++) {
                    int begin=y*pitch+(lava?split:0),bytes=lava?pitch-split:split;
                    require(raw.slice(begin,bytes).equals(previousGuides.slice(begin,bytes)),
                            "Other material changed before reconstruction: "+shot+" row "+y);
                }
                System.out.printf("Switch %s | other HDR half identical, output changes lava %d, fire %d%n",shot,left,right);
                require(lava?left>100000:right>12000,"No change to selected material");
                if(mode==Reconstruction.NATIVE)require((lava?right:left)==0,"Native cross-talk");
                if(shot==Shot.RESTORED) {
                    require(raw.equals(firstGuides),"Failed to restore both materials");
                    if(mode==Reconstruction.NATIVE)require(drift==0,"Failed to restore native output");
                }
            }
            previousGuides.clear().put(raw).flip();
            previous=data;
            return;
        }
        if(shot.ordinal()>=Shot.FRONT.ordinal()) {
            if(shot==Shot.FRONT)first=data;
            long red=0,full=0;
            int different=0;
            for(int i=0;i<data.length;i++) {
                red+=data[i]&255;
                full+=first[i]&255;
                if(Math.abs((data[i]&255)-(first[i]&255))>12)different++;
            }
            System.out.printf("Volume %s | red %d, difference %d%n",shot,red,different);
            switch(shot) {
                case BLOCKED -> require(red<full/100,"Fire leaked through a wall");
                case MIRROR -> require(red>full/4 && red<full,"Lost fire reflection");
                case SLICE -> require(red>full/20 && red<full*3/4,"No depth clipping inside fire");
                case ABOVE -> require(red>full/5 && (data[360*W+640]&255)>180 &&
                        (data[480*W+760]&255)<60,"Paper-thin flame or box outline");
                case SIDE -> require(red>full/2 && different>4000,"Flat camera-facing flame");
                default -> require(red>2_000_000,"Missing fire");
            }
            return;
        }
        if(shot.ordinal()>=Shot.FIRE.ordinal()) {
            if(shot==Shot.FIRE)first=data;
            int changed=0;
            for(int i=0;i<data.length;i++)if(Math.abs((data[i]&255)-(first[i]&255))>10)changed++;
            System.out.printf("Flames %s | motion %d%n",shot,changed);
            if(shot==Shot.TRACKED) {
                int moved=0;
                for(int y=390;y<650;y++)for(int x=1040;x<1210;x++) {
                    int i=y*W+x;
                    if(Math.abs((data[i]&255)-(first[i]&255))>10)moved++;
                }
                require(changed>10000 && moved<100,"Entity carried through a stationary noise field");
                return;
            }
            if(shot==Shot.SMOKY) {
                int softened=0;
                for(int y=410;y<490;y++)for(int x=125;x<175;x++) {
                    int i=y*W+x,r=data[i]&255;
                    if((first[i]&255)-r>3 && r>150)softened++;
                }
                require(softened>400,"Smoke absent or opaque");
            } else require(shot==Shot.RISING?changed>18000:changed<1000,"Flame motion/pause");
            int torch=data[255*W+140],soul=data[255*W+340],copper=data[255*W+540];
            require((torch&255)>195 && (torch>>>16&255)<190,"Warm wick");
            require((soul>>>16&255)>195 && (soul&255)<190,"Blue wick");
            int green=copper>>>8&255;
            require(green>195 && green>(copper&255)+12 && green>(copper>>>16&255)+8,"Copper wick");
            require((data[130*W+140]&255)<75,"Luminous torch handle");
            require((data[228*W+740]&255)>155 && (data[220*W+940]&255)>155 &&
                    (data[250*W+1140]&255)>155,"Candle, particle or held flame");
            require((data[435*W+195]&255)<45,"Flame leaked through solid");
            for(int k=0;k<4;k++) {
                int hot=0,white=0;
                for(int y=380;y<680;y++)for(int x=45+k*309;x<305+k*309;x++) {
                    int c=data[y*W+x];
                    int r=c&255,g=c>>>8&255,b=c>>>16&255;
                    if(k==1?b>180 && g>r:r>180 && g>b)hot++;
                    if(Math.min(r,Math.min(g,b))>226)white++;
                }
                require(hot>9000 && hot<59000 && white<600,"Flame contour or clipping "+k);
            }
            return;
        }
        if(f==0)first=data;
        long green=0;
        int n=0,bright=0,changed=0;
        for(int y=10;y<350;y++)for(int x=20;x<W-20;x++) {
            int i=y*W+x,g=(data[i]>>>8)&255;
            green+=g;
            n++;
            if(g>193)bright++;
            if(Math.abs(g-((first[i]>>>8)&255))>8)changed++;
        }
        System.out.printf("Lava %s | mean green %.1f, highlights %.2f%%, motion %.2f%%%n",
                shot,(double)green/n,100.*bright/n,100.*changed/n);
        require(green>55L*n && green<137L*n && bright<n/25,"Missing or overbright lava");
        for(int y=392;y<424;y++) {
            require((data[y*W+636]&255)<100 && (data[y*W+644]&255)>120,"Lost block edge");
        }
        if(shot==Shot.LATER)require(changed>n/8,"Frozen lake");
        else require(changed<n/100,"Time wrap or pause changed lake");
    }
}
