package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Objects;
import javax.imageio.ImageIO;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;
import static dev.voxlumen.AtmosphereProbe.W;
import static dev.voxlumen.AtmosphereProbe.H;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.WaterChecks.require;

/** Same water plane and wind phase, with two frames from the local animated atlas. */
final class VanillaWaterProbe {
    private enum Shot { ORIGINAL, DAY, SHORE, NEXT, FLAT, DARK, RESTORED }
    static final int ATLAS=80, FRAMES=Shot.values().length;
    private static final Vec3 EYE=new Vec3(0,1.25,0);
    private static int[] original,day;

    static void atlas(Gpu gpu,VkCommandBuffer cmd,StorageImage image) throws java.io.IOException {
        var upload=gpu.upload(ATLAS*16*4,Gpu.UPLOAD);
        gpu.later(upload::close);
        String[] names={"water_still","water_still","gravel","magma"};
        for(int tile=0;tile<names.length;tile++) {
            String path="/assets/minecraft/textures/block/"+names[tile]+".png";
            try(var stream=VanillaWaterProbe.class.getResourceAsStream(path)) {
                var sprite=ImageIO.read(Objects.requireNonNull(stream,path));
                for(int y=0;y<16;y++)for(int x=0;x<16;x++) {
                    int argb=sprite.getRGB(x,y+(tile==1?128:0));
                    upload.mapped.putInt((y*ATLAS+(tile+1)*16+x)*4,Integer.reverseBytes(argb<<8)|(argb&0xff000000));
                    upload.mapped.putInt((y*ATLAS+x)*4,-1);
                }
            }
        }
        try(var s=MemoryStack.stackPush()) {
            var copy=VkBufferImageCopy.calloc(1,s);
            copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.imageExtent().set(ATLAS,16,1);
            vkCmdCopyBufferToImage(cmd,upload.handle,image.image,VK_IMAGE_LAYOUT_GENERAL,copy);
        }
    }

    private static void tile(ByteBuffer out,int id,int color,int flags,float... xyz) {
        for(int i=0;i<4;i++) {
            float u=(id+(i<2?.001f:.999f))/5f, v=i==0 || i==3?.001f:.999f;
            out.putFloat(xyz[3*i]).putFloat(xyz[3*i+1]).putFloat(xyz[3*i+2])
                    .putFloat(u).putFloat(v).putInt(color).putInt(flags);
        }
    }

    static int mesh(Frame frame,int index,WaterPass water,RenderSize size) {
        Shot shot=Shot.values()[index];
        boolean vanilla=shot!=Shot.ORIGINAL && shot!=Shot.RESTORED;
        var props=ProbeSettings.baseline();
        props.setProperty("vanillaWater",Boolean.toString(vanilla));
        props.setProperty("waterWaves",Boolean.toString(shot!=Shot.FLAT));
        props.setProperty("volumetricClouds","false");
        props.setProperty("volumetricLighting","false");
        var cfg=Config.parse(props);
        var out=frame.dynamicUpload.mapped.clear();
        int sky=shot==Shot.DARK?0:240<<12;
        for(int x=-12;x<12;x++)for(int z=-14;z<0;z++) {
            float y=-1.25f;
            tile(out,shot==Shot.NEXT?2:1,0xffe4763f,GLASS|WATER|sky,
                    x,y,z,x,y,z+1,x+1,y,z+1,x+1,y,z);
            y-=2;
            int gravel=((x+z)&1)==0?0xff978d79:0xff786f5f;
            tile(out,3,gravel,sky,x,y,z,x,y,z+1,x+1,y,z+1,x+1,y,z);
        }
        for(int x=-12;x<12;x++) {
            int z=-10;
            int top=(x&3)==2?4:1;
            for(int y=-3;y<top;y++)
                tile(out,3,0xff504e42,sky,x,y,z,x,y+1,z,x+1,y+1,z,x+1,y,z);
        }
        if(shot!=Shot.DARK) {
            tile(out,4,-1,12<<EMISSION,-1,-1.25f,-7,-1,-.25f,-7,0,-.25f,-7,0,-1.25f,-7);
            tile(out,4,-1,12<<EMISSION,-1,-.25f,-8,-1,-.25f,-7,0,-.25f,-7,0,-.25f,-8);
        }
        var view=frame.sceneUpload.mapped;
        float s=-.39f,c=(float)Math.sqrt(1-s*s);
        float u=-.28f,v=.96f;
        view.putFloat(0,v).putFloat(8,u).putFloat(12,.86f)
                .putFloat(16,-s*u).putFloat(20,c).putFloat(24,s*v).putFloat(28,.48375f)
                .putFloat(32,c*u).putFloat(36,s).putFloat(40,-c*v).putFloat(96,0).putFloat(108,0)
                .putInt(160,17).putInt(Frame.FLAGS_OFFSET,View.flags(cfg)).putLong(176,0).putLong(184,0);
        view.putFloat(112,.36f).putFloat(116,.8f).putFloat(120,.48f);
        if(shot==Shot.DARK) view.putLong(128,0).putLong(136,0).putFloat(124,0);
        View.writeAtmosphere(view.position(13*16),EYE,8,cfg,shot!=Shot.DARK);
        view.position(Frame.HEADER);
        boolean changed=water.map.begin(EYE.x,EYE.y,EYE.z);
        if(changed)WaterChecks.patch(water.map,false,false);
        water.prepare(frame,EYE,size,8,cfg.water(),changed,true,false,null);
        if(shot==Shot.SHORE) {
            new NativeTiles().plan(view,frame.gpu.maxStorage);
            require((view.getInt(Frame.FLAGS_OFFSET)&NativeTiles.SHORE)!=0,"Water did not enter fast path");
        }
        return out.position()/QUAD;
    }

    static void pixels(ByteBuffer buffer,int index) {
        Shot shot=Shot.values()[index];
        int[] data=new int[W*H];
        buffer.asIntBuffer().get(data);
        AtmosphereProbe.save("water","vanilla-"+shot,data);
        if(shot==Shot.ORIGINAL) {original=data;return;}
        int changed=0, bright=0, peak=0;
        int[] reference=shot==Shot.DAY || shot==Shot.RESTORED?original:day;
        for(int i=0;i<data.length;i++) {
            int rgb=data[i],r=rgb&255,g=rgb>>8&255,b=rgb>>16&255;
            int delta=0;
            for(int shift=0;shift<24;shift+=8)
                delta=Math.max(delta,Math.abs(((rgb>>shift)&255)-((reference[i]>>shift)&255)));
            peak=Math.max(peak,delta);
            if(i<W*H/2 && delta>8)changed++;
            if(i<W*H/2 && g>r+38 && b>r+38 && g>105)bright++;
        }
        System.out.printf("Vanilla water %s | delta %d peak %d cyan %d%n",shot,changed,peak,bright);
        switch(shot) {
            case DAY -> {
                require(changed>W*H/12 && bright>W*H/200,"Missing cyan sprite detail");
                day=data;
            }
            case NEXT -> require(changed>W*H/100,"Animated atlas did not reach the water");
            case SHORE, RESTORED -> require(peak<=1,"Water path mismatch "+shot);
            case FLAT -> require(bright>W*H/200 && changed>W*H/100,"Texture coupled to waves");
            case DARK -> require(bright==0,"Water lit itself in a sealed pool");
        }
    }
}
