package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import javax.imageio.ImageIO;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;
import static dev.voxlumen.Geometry.*;
import static org.lwjgl.vulkan.VK12.*;

/** Sample the installed game's two projected textures and one frame of the Nether atlas. */
final class PortalProbe implements AutoCloseable {
    private enum Shot { END, LATER, WRAP, TURN, WINDOW, MIRROR, FALLBACK, OFF,
                        NETHER_FRONT, NETHER, END_CAST, NETHER_CAST, INDIRECT }
    static final int FRAMES=Shot.values().length;
    private final StorageImage[] images=new StorageImage[3];
    private int[] first;
    private long frontBlue;

    void upload(Gpu gpu,VkCommandBuffer cmd,long[] views) throws IOException {
        String[] names={"block/nether_portal","environment/end_sky","entity/end_portal/end_portal"};
        for(int i=0;i<names.length;i++) {
            String path="/assets/minecraft/textures/"+names[i]+".png";
            try(var stream=PortalProbe.class.getResourceAsStream(path);var s=MemoryStack.stackPush()) {
                var png=ImageIO.read(Objects.requireNonNull(stream,path));
                int side=png.getWidth();
                var image=images[i]=new StorageImage(gpu,side,side,VK_FORMAT_R8G8B8A8_UNORM,
                        VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
                views[i]=image.view;
                image.transition(cmd,VK_IMAGE_LAYOUT_GENERAL);
                var src=gpu.upload(side*side*4,Gpu.UPLOAD);
                gpu.later(src::close);
                for(int y=0;y<side;y++)for(int x=0;x<side;x++) {
                    int c=png.getRGB(x,y);
                    src.mapped.putInt((c&0xff00ff00)|(c&255)<<16|(c>>>16)&255);
                }
                var region=VkBufferImageCopy.calloc(1,s);
                region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                region.imageExtent().set(side,side,1);
                vkCmdCopyBufferToImage(cmd,src.handle,image.image,VK_IMAGE_LAYOUT_GENERAL,region);
            }
        }
    }
    private static void nether(ByteBuffer b,float z) {
        int start=b.position();
        StormProbe.quad(b,-1,CUTOUT|NETHER_PORTAL|(11<<EMISSION),
                -2.8f,-1.6f,z,2.8f,-1.6f,z,2.8f,1.6f,z,-2.8f,1.6f,z);
        for(int i=0;i<4;i++)b.putFloat(start+i*STRIDE+12,i==1 || i==2?1:0).putFloat(start+i*STRIDE+16,i<2?1:0);
    }
    private static void end(ByteBuffer b,float z,boolean fallback) {
        int start=b.position();
        StormProbe.wall(b,z,-1,DYNAMIC|CUTOUT|END_PORTAL|(15<<EMISSION)|((fallback?Dynamic.WHITE:2)<<TEXTURE));
        for(int i=start;i<b.position();i+=STRIDE)b.putFloat(i+12,fallback?Dynamic.WHITE:1);
    }
    int mesh(Frame frame,int f) {
        var shot=Shot.values()[f];
        var settings=ProbeSettings.baseline();
        settings.setProperty("volumetricLighting","false");
        settings.setProperty("volumetricFire","false"); // Must never remove unrelated material tags.
        settings.setProperty("portalGlow",shot==Shot.OFF?"0":"100");
        var cfg=Config.parse(settings);
        var v=frame.sceneUpload.mapped;
        // Roll the camera by half a turn in the End. Both trace pipelines
        // must project the same world directions onto the same texture.
        if(shot==Shot.TURN)v.putFloat(0,-1).putFloat(20,-1);
        v.putFloat(96,0).putFloat(108,0).putFloat(124,0).putLong(128,0).putLong(136,0);
        v.putLong(176,0).putLong(184,0);
        v.putInt(Frame.PATH_DEPTH_OFFSET,shot==Shot.INDIRECT?2:1).putInt(Frame.FLAGS_OFFSET,View.flags(cfg));
        v.position(13*16);
        View.writeAtmosphere(v,Vec3.ZERO,0,cfg,false,shot==Shot.TURN);
        v.putFloat(Frame.WEATHER_OFFSET+8,shot==Shot.LATER?.75f:shot==Shot.WRAP?1024f:0);
        v.position(Frame.HEADER);
        var b=frame.dynamicUpload.mapped.clear();
        int white=DYNAMIC|(Dynamic.WHITE<<TEXTURE);
        if(shot==Shot.INDIRECT) {
            // No explicitly sampled lights. Only diffuse rays from the wall
            // to the off-screen portal can deliver its teal light.
            StormProbe.wall(b,-2,-1,white);
            end(b,1,false);
        } else if(shot==Shot.END_CAST || shot==Shot.NETHER_CAST) {
            // From the diffuse wall the shadow ray crosses the emitting sheet.
            StormProbe.wall(b,-2,-1,white);
            boolean isNether=shot==Shot.NETHER_CAST;
            if(isNether)nether(b,1);else end(b,1,false);
            var lights=new LightSet();
            lights.reset(cfg.effects().portalGlow()*.01f);
            lights.add(BlockLights.source(isNether?"nether_portal":"end_portal",isNether?11:15,0,0,1.1f,0),0,0,0);
            lights.write(v);
        } else if(shot==Shot.NETHER_FRONT || shot==Shot.NETHER) {
            nether(b,-2);
            if(shot==Shot.NETHER)nether(b,-2.25f);
            StormProbe.wall(b,-3,0xff000000,0);
        } else {
            if(shot==Shot.WINDOW) {
                StormProbe.wall(b,-.8f,-1,white|GLASS);
                StormProbe.wall(b,-1,-1,white|GLASS);
            }
            if(shot==Shot.MIRROR)StormProbe.wall(b,-1,0xff000000,METAL);
            end(b,shot==Shot.MIRROR?1:-2,shot==Shot.FALLBACK);
        }
        return b.position()/QUAD;
    }

    void pixels(ByteBuffer src,int f) {
        var shot=Shot.values()[f];
        var data=new int[src.remaining()/4];
        src.asIntBuffer().get(data);
        StormProbe.save("portal",shot,data,Reconstruction.NATIVE);
        if(f==0)first=data;
        long r=0,g=0,b=0;
        int bright=0,changed=0,turnErrors=0,count=data.length;
        for(int i=0;i<count;i++) {
            int c=data[i],blue=(c>>>16)&255;
            r+=c&255; g+=(c>>>8)&255; b+=blue;
            if(blue>153)bright++;
            if(Math.abs(blue-((first[i]>>>16)&255))>8)changed++;
            if(shot==Shot.TURN && Math.abs(blue-((first[count-1-i]>>>16)&255))>8)turnErrors++;
        }
        System.out.printf("Portal %s | RGB %.1f %.1f %.1f, stars %d, changed %d%n",
                shot,(double)r/count,(double)g/count,(double)b/count,bright,changed);
        if(shot==Shot.NETHER_FRONT)frontBlue=b;
        boolean ok=switch(shot) {
            case END,WINDOW -> b>20L*count && b<155L*count && g>r && bright>count/400;
            case FALLBACK -> b>12L*count && b<110L*count && g>r && bright>100;
            case LATER -> changed>count/8;
            case WRAP -> changed<count/1000;
            case TURN -> changed>count/8 && turnErrors<count/100;
            case MIRROR -> b>6L*count && bright>100;
            case OFF -> b<5L*count;
            case NETHER_FRONT,NETHER_CAST -> b>r && r>2*g && b>50L*count;
            case NETHER -> b>r && r>2*g && b>frontBlue+2L*count;
            case END_CAST -> b>g && g>2*r && b>24L*count;
            case INDIRECT -> b>g && g>r && b>24L*count;
        };
        if(!ok)throw new AssertionError("Portal colour, projection or motion: "+shot);
    }
    @Override public void close() {
        for(var image:images)if(image!=null)image.close();
    }
}
