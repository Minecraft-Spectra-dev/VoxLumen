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
            "block/lapis_ore","block/deepslate_redstone_ore","block/gold_ore","block/nether_gold_ore","particle/glow",
            "block/cave_vines_lit","block/cave_vines_plant_lit","item/glow_berries","block/cave_vines","block/glow_lichen",
            "block/torch"};
    static final int ATLAS=16*SPRITES.length;
    private static final int[][] source=new int[SPRITES.length][256];
    static final int FRUIT=3, EYES=4;
    private static final String[] SKINS={"enderman/enderman","spider/spider","spider/cave_spider","allay/allay",
            "enderdragon/dragon","enderman/enderman_eyes","spider/spider_eyes","enderdragon/dragon_eyes"};
    // A 16x16 crop for each face, then the dragon's two jaws and an untagged allay.
    private record Crop(int skin,int x,int y,int tag,int count) {}
    private static final Crop[] CROPS={
            new Crop(0,4,4,EYE_LAYER|(5<<EYE_SLOT),6),
            new Crop(1,36,6,EYE_LAYER|(6<<EYE_SLOT),20),
            new Crop(2,36,6,EYE_LAYER|(6<<EYE_SLOT),20),
            new Crop(3,0,0,ALLAY_EYES,4),
            new Crop(4,128,46,DRAGON_EYES|(7<<EYE_SLOT),14),
            new Crop(4,202,42,DRAGON_EYES|(7<<EYE_SLOT),0),
            new Crop(4,190,60,DRAGON_EYES|(7<<EYE_SLOT),0),
            new Crop(3,0,0,0,0)};
    private static final java.awt.image.BufferedImage[] skinImages=new java.awt.image.BufferedImage[SKINS.length];

    static void eyeTextures(Gpu gpu,VkCommandBuffer cmd,long[] views) throws IOException {
        for(int i=0;i<SKINS.length;i++) {
            String path="/assets/minecraft/textures/entity/"+SKINS[i]+".png";
            try(var input=EmissionProbe.class.getResourceAsStream(path);var s=MemoryStack.stackPush()) {
                var png=skinImages[i]=ImageIO.read(Objects.requireNonNull(input,path));
                int w=png.getWidth(),h=png.getHeight();
                var image=new StorageImage(gpu,w,h,VK_FORMAT_R8G8B8A8_UNORM,
                        VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
                gpu.later(image::close);
                views[i]=image.view;
                image.transition(cmd,VK_IMAGE_LAYOUT_GENERAL);
                var upload=gpu.upload(w*h*4,Gpu.UPLOAD);
                gpu.later(upload::close);
                for(int y=0;y<h;y++)for(int x=0;x<w;x++) {
                    int c=png.getRGB(x,y);
                    upload.mapped.putInt((c&0xff00ff00)|(c&255)<<16|(c>>>16)&255);
                }
                var region=VkBufferImageCopy.calloc(1,s);
                region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                region.imageExtent().set(w,h,1);
                vkCmdCopyBufferToImage(cmd,upload.handle,image.image,VK_IMAGE_LAYOUT_GENERAL,region);
            }
        }
    }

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
        if(f==EYES) {
            for(int i=0;i<CROPS.length;i++) {
                var crop=CROPS[i];
                var skin=skinImages[crop.skin];
                for(int k=0;k<4;k++) {
                    float u=k==0||k==3?0:1, v0=k<2?1:0;
                    b.putFloat(i%4-2+u).putFloat(1-i/4-v0).putFloat(-2)
                     .putFloat((crop.x+16*u)/skin.getWidth()).putFloat((crop.y+16*v0)/skin.getHeight())
                     .putInt(-1).putInt(CUTOUT|DYNAMIC|WATER_BODY|(crop.skin<<TEXTURE)|((k&1)==0?0:crop.tag));
                }
            }
            return b.position()/QUAD;
        }
        for(int i=0;i<8;i++) {
            int slot=Math.min(i,6);
            int flags=i<6 ? instanceMaterial(material(0,SPRITES[i],0),i==3?0x89070707:0x80070707)
                    : CUTOUT|DYNAMIC|PARTICLE|particleMaterial(i==6?particleLight(0xf000f0,"glow"):0xf000f0,false,false);
            if(f==FRUIT && i>=6) {
                slot=12;
                flags=i==6 ? instanceMaterial(material(CUTOUT,SPRITES[slot],0),0x8e070707)
                           : material(CUTOUT|DYNAMIC,SPRITES[slot],14);
            } else if(f==FRUIT) {
                slot=7+Math.min(i,4);
                flags=material(CUTOUT|(i==2 || i==5?DYNAMIC:0),SPRITES[slot],i>=4?7:i==2?8:14);
                // Zero packed corner light must not make the fruit transparent.
                if(litVine(flags)) flags|=VINE_LIGHT;
                if(i==3)flags=instanceMaterial(flags,0x80070707);
            }
            for(int k=0;k<4;k++) {
                float u=k==0||k==3?0:1, v0=k<2?1:0;
                // These sky bytes also exercise the sign/banner overlay codes
                // under a static material where they must not affect albedo.
                int corner=cornerMaterial(flags,0xf01f1e1d,k);
                b.putFloat(i%4-2+u).putFloat(1-i/4-v0).putFloat(-2)
                 .putFloat((slot+u)/SPRITES.length).putFloat(v0)
                 .putInt(cornerTint(i<6 || f==FRUIT?-1:0xffff9933,flags,0,0,k)).putInt(corner);
            }
        }
        return b.position()/QUAD;
    }

    static void pixels(ByteBuffer guides,int f) {
        if(f==FRUIT) {
            int[] expected={21,28,69,0};
            for(int i=0;i<4;i++) {
                int lit=0;
                for(int j=0;j<256;j++) {
                    int color=source[7+i][j];
                    if((color>>>24)==0)continue;
                    int p=(384*(185-j/16*5)+34+i*80+j%16*5)*16;
                    boolean ripe=switch(color&0xffffff) {
                        case 0xa46422,0xeb8931,0xf7e26b,0xbf6717,0xf19645,0x92441a,0xd57219,0xf4c05e -> true;
                        default -> false;
                    };
                    float red=Float.float16ToFloat(guides.getShort(p));
                    if(ripe?!(red>.1f):red>.001f)throw new AssertionError(SPRITES[7+i]+" at "+j+" red "+red);
                    if(ripe)lit++;
                }
                if(lit!=expected[i])throw new AssertionError("Fruit texels "+lit);
            }
            for(int i=0;i<2;i++) {
                int lit=0;
                for(int j=0;j<256;j++) {
                    int color=source[11][j];
                    if((color>>>24)==0)continue;
                    int p=(384*(105-j/16*5)+34+i*80+j%16*5)*16;
                    float red=Float.float16ToFloat(guides.getShort(p));
                    boolean tip=(color&0xffffff)==0xaeaf8c;
                    if(tip ? !(red>.5f) : !(red<.001f))
                        throw new AssertionError("Lichen "+i+" at "+j+" red "+red);
                    if(tip)lit++;
                }
                if(lit!=6)throw new AssertionError("Lichen tips "+lit);
            }
            // Two remaining slots use the vanilla standing and item material paths.
            for(int i=2;i<4;i++)for(int j=0;j<256;j++) {
                int color=source[12][j];
                if((color>>>24)==0)continue;
                int p=(384*(105-j/16*5)+34+i*80+j%16*5)*16;
                float red=Float.float16ToFloat(guides.getShort(p));
                boolean tip=(color>>16&255)==255;
                // The unlit side of a wooden handle catches a little diffuse
                // spill, several stops below the hot tip. Preserve its texture.
                float wood=(color>>16&255)/255f;
                float handleRed=wood*wood*.28f*196/225;
                if(tip ? !(red>3.85f && red<4.f) : !(Math.abs(red-handleRed)<.003f))
                    throw new AssertionError("Vanilla torch "+i+" at "+j+" red "+red);
            }
            System.out.println("Emission | berries, vines, bare foliage, placed/held lichen and torches PASS");
            return;
        }
        if(f==EYES) {
            for(int i=0;i<CROPS.length;i++) {
                var crop=CROPS[i];
                int bright=0;
                for(int y=0;y<16;y++)for(int x=0;x<16;x++) {
                    int u=crop.x+x,v=crop.y+y;
                    if((skinImages[crop.skin].getRGB(u,v)>>>24)==0)continue;
                    int p=(384*(185-i/4*80-y*5)+34+i%4*80+x*5)*16;
                    float r=Float.float16ToFloat(guides.getShort(p)),g=Float.float16ToFloat(guides.getShort(p+2));
                    float b=Float.float16ToFloat(guides.getShort(p+4));
                    boolean eye=switch(crop.skin) {
                        case 3 -> crop.tag!=0 && skinImages[3].getRGB(u,v)==-1;
                        case 4 -> (v==50 || v==51) && (skinImages[7].getRGB(u,v)>>>24)!=0;
                        default -> (skinImages[crop.skin==0?5:6].getRGB(u,v)>>>24)!=0;
                    };
                    boolean ok=!eye ? Math.max(r,Math.max(g,b))<.01f : switch(crop.skin) {
                        case 1,2 -> r>.2f && g<.05f && b<.05f;
                        case 3 -> Math.min(r,Math.min(g,b))>1;
                        default -> b>1 && r>.8f && g<r;
                    };
                    if(!ok) throw new AssertionError(SKINS[crop.skin]+" at "+u+","+v+" expected eye="+eye+" got "+r+","+g+","+b);
                    if(eye)bright++;
                }
                if(bright!=crop.count)throw new AssertionError(crop+" got "+bright+" luminous texels");
            }
            System.out.println("Emission | Enderman, both spiders, allay and dragon eyes, unlit skin and jaws PASS");
            return;
        }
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
