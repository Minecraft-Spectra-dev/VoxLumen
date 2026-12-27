package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import javax.imageio.ImageIO;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.Objects;
import static dev.voxlumen.Geometry.*;
import static org.lwjgl.vulkan.VK12.*;

/** Sample real client texels in a black room, before glare and tone mapping. */
final class EmissionProbe {
    private static final String[] SPRITES={"block/diamond_ore","block/deepslate_emerald_ore",
            "block/lapis_ore","block/deepslate_redstone_ore","block/gold_ore","block/nether_gold_ore","particle/glow"};
    static final int ATLAS=16*SPRITES.length;
    private static final int[][] source=new int[SPRITES.length][256];

    static void atlas(Gpu gpu,VkCommandBuffer cmd,StorageImage image) throws IOException {
        var upload=gpu.upload(ATLAS*16*4,Gpu.UPLOAD);
        gpu.later(upload::close);
        for(int i=0;i<SPRITES.length;i++) {
            String path="/assets/minecraft/textures/"+SPRITES[i]+".png";
            try(var stream=EmissionProbe.class.getResourceAsStream(path)) {
                var img=ImageIO.read(Objects.requireNonNull(stream,path));
                for(int y=0;y<16;y++)for(int x=0;x<16;x++) {
                    int c=img.getRGB(x*img.getWidth()/16,y*img.getHeight()/16);
                    source[i][y*16+x]=c;
                    upload.mapped.putInt((y*ATLAS+i*16+x)*4,(c&0xff00ff00)|((c&255)<<16)|((c>>>16)&255));
                }
            }
        }
        try(var s=MemoryStack.stackPush()) {
            var region=VkBufferImageCopy.calloc(1,s);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(ATLAS,16,1);
            vkCmdCopyBufferToImage(cmd,upload.handle,image.image,VK_IMAGE_LAYOUT_GENERAL,region);
        }
    }

    static int mesh(Frame frame,int f) {
        var v=frame.sceneUpload.mapped;
        v.putFloat(108,0).putFloat(124,0).putLong(128,0).putLong(136,0).putLong(176,0);
        v.putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET,(1<<8)|Frame.VANILLA_FIRE);
        v.putFloat(Frame.EFFECTS+32,f==1?-1:0).putFloat(Frame.EFFECTS+36,f==2?-1:0);
        var b=frame.dynamicUpload.mapped.clear();
        for(int i=0;i<8;i++) {
            int slot=Math.min(i,6);
            int flags=i<6 ? instanceMaterial(material(0,SPRITES[i],0),i==3?0x89070707:0x80070707)
                    : CUTOUT|DYNAMIC|PARTICLE|particleMaterial(i==6?particleLight(0xf000f0,"glow"):0xf000f0,false,false);
            for(int k=0;k<4;k++) {
                float u=k==0||k==3?0:1, v0=k<2?1:0;
                // These sky bytes also exercise the sign/banner overlay codes
                // under a static material where they must not affect albedo.
                int corner=cornerMaterial(flags,0xf01f1e1d,k);
                b.putFloat(i%4-2+u).putFloat(1-i/4-v0).putFloat(-2)
                 .putFloat((slot+u)/SPRITES.length).putFloat(v0).putInt(i<6?-1:0xffff9933).putInt(corner);
            }
        }
        return b.position()/QUAD;
    }

    static void pixels(ByteBuffer guides,int f) {
        // A unit square at z=-2 projects to 80 pixels, five per source texel.
        for(int i=0;i<8;i++) {
            int bright=0;
            for(int y=0;y<16;y++) for(int x=0;x<16;x++) {
                int p=(384*(185-i/4*80-y*5)+34+i%4*80+x*5)*16;
                float r=Float.float16ToFloat(guides.getShort(p)), g=Float.float16ToFloat(guides.getShort(p+2));
                float b=Float.float16ToFloat(guides.getShort(p+4)), peak=Math.max(r,Math.max(g,b));
                int c=source[Math.min(i,6)][y*16+x];
                if(i>=6) {
                    if((c>>>24)==0) continue;
                    if(i==6 && f!=2) {
                        if(!(b>.5f && r<.1f && g>r)) throw new AssertionError("Missing particle tint or emission");
                    } else if(peak>.01f) throw new AssertionError("Unlit particle emitted");
                } else {
                    int cr=c>>>16&255,cg=c>>>8&255,cb=c&255;
                    boolean host=i==5 ? cg==cb : Math.max(cr,Math.max(cg,cb))-Math.min(cr,Math.min(cg,cb))<=9;
                    if(host && peak>.01f) throw new AssertionError("Glowing host rock "+SPRITES[i]+" at "+x+","+y);
                    if(peak>.05f) bright++;
                }
            }
            // The activated redstone keeps its native emission with added glow disabled.
            if(i<6 && (f==1 && i!=3 ? bright!=0 : bright<12 || bright>100))
                throw new AssertionError(SPRITES[i]+" emitted on "+bright+"/256 texels, frame "+f);
        }
        System.out.println("Emission "+f+" | six ore masks and luminous/ordinary particles passed");
    }
}
