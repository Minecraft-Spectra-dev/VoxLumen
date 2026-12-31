package dev.voxlumen;

import net.minecraft.resources.Identifier;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.*;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.*;
import static dev.voxlumen.Geometry.*;
import static org.lwjgl.vulkan.VK12.*;

/** Read the lighting guides before tone mapping and exposure. */
final class LabPbrProbe implements AutoCloseable {
    static final int FRAMES=15, ATLAS=128;
    private static final int GLOSSY=7, SINGLE=8, SUN=9, BACK=10, BACK_AIR=11, CANOPY=12, NO_SCATTER=13, OFF=14;
    private final LabPbr materials=new LabPbr();
    private final Identifier blocks=Identifier.parse("probe:textures/atlas/blocks.png");
    private final Identifier item=Identifier.parse("probe:textures/entity/test.png");
    private LabPbr.Atlas published;
    private final Map<Identifier,Resource> files=new HashMap<>();

    static void atlas(Gpu gpu,VkCommandBuffer cmd,StorageImage atlas) {
        var upload=gpu.upload(ATLAS*16*4,Gpu.UPLOAD);
        gpu.later(upload::close);
        // A cutout strip in tile 5. Keep the normal test at its center opaque.
        for(int y=0;y<16;y++)for(int x=0;x<ATLAS;x++)
            upload.mapped.putInt(x>=82 && x<86?0x00ffffff:-1);
        try(var stack=MemoryStack.stackPush()) {
            var copy=VkBufferImageCopy.calloc(1,stack);
            copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.imageExtent().set(ATLAS,16,1);
            vkCmdCopyBufferToImage(cmd,upload.handle,atlas.image,VK_IMAGE_LAYOUT_GENERAL,copy);
        }
    }

    // Optional local pack fixture. No user assets enter the project or the mod JAR.
    private static void pack(Gpu gpu,VkCommandBuffer cmd,String path) throws IOException {
        var location=new PackLocationInfo("lab_test",Component.literal("Test"),PackSource.DEFAULT,Optional.empty());
        var pack=new PathPackResources(location,Path.of(path));
        try(var files=new MultiPackResourceManager(PackType.CLIENT_RESOURCES,List.of(pack))) {
            int total=0;
            for(var dir:List.of("block","item","entity","models")) {
                var entries=files.listResources("textures/"+dir,id->id.getPath().endsWith("_n.png") ||
                        id.getPath().endsWith("_s.png"));
                if(entries.isEmpty())continue;
                var names=new TreeSet<Identifier>();
                for(var id:entries.keySet())names.add(id.withPath(s->s.substring(0,s.length()-6)));
                int rows=Math.ceilDiv(names.size(),64);
                var maps=new MaterialAtlas(64*128,rows*128);
                int i=0;
                for(var name:names) {
                    maps.add(files,name,i%64*128,i/64*128,128,128,null,1);
                    i++;
                }
                LabPbr.Material material;
                try(var prepared=Objects.requireNonNull(maps.prepare(()->false))) {
                    material=prepared.upload(gpu,cmd,null,Identifier.parse("test:"+dir));
                }
                if(material.buffer()==null)throw new AssertionError("No maps decoded in "+dir);
                gpu.later(material.buffer()::close);
                total+=entries.size();
                System.out.printf("LabPBR pack %s | %d maps, %d materials, %d animations, %d KiB%n",
                        dir,entries.size(),names.size(),material.animations().size(),material.buffer().bytes/1024);
            }
            if(total==0)throw new AssertionError("No LabPBR companions in "+path);
        }
    }

    int mesh(Gpu gpu,VkCommandBuffer cmd,Frame frame,int f) throws Exception {
        var pack=System.getenv("VOXLUMEN_TEST_PACK");
        if(f==0 && pack!=null)pack(gpu,cmd,pack);
        var data=frame.sceneUpload.mapped;
        data.putLong(176,0).putFloat(108,0);
        if(f==4 || f==5)data.putInt(Frame.EFFECTS,(30<<7)|((f-4)<<6));
        boolean back=f>=BACK && f<=NO_SCATTER;
        if(f==NO_SCATTER)data.putInt(Frame.EFFECTS,((-100)&255)<<Frame.SCATTER_SHIFT);
        if(f==0 || f>=3 && f!=SUN && !back)data.putLong(128,0).putLong(136,0).putFloat(124,0);
        if(back)data.putFloat(112,0).putFloat(116,.6f).putFloat(120,-.8f);
        if(f==GLOSSY || f==SUN || f==BACK_AIR) {
            data.putInt(Frame.FLAGS_OFFSET,(4<<8)|2|NativeTiles.AIR_PRIMARY).putFloat(Frame.SHADOW_OFFSET+12,1);
            if(f==SUN) {
                // Sun aligned with the mirror ray of tile 3, away from tile 6.
                float scale=1/(float)Math.sqrt(26);
                data.putFloat(112,3*scale).putFloat(116,scale).putFloat(120,4*scale);
            }
        } else if(f!=2)data.putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET,1<<8);
        else data.putInt(Frame.FLAGS_OFFSET,(1<<8)|2|NativeTiles.AIR_PRIMARY).putFloat(Frame.SHADOW_OFFSET+12,.5f);
        if(f==0) {
            var regions=new ArrayList<LabPbr.Region>();
            int[] spec={0xfe000000,0xff000000,0x7f000000,0xffffe700};
            for(int i=0;i<7;i++) {
                var name=Identifier.parse("probe:textures/block/t"+i);
                boolean normal=i>=4;
                int texel=normal?(i==4?0xff808040:0xffe080ff):spec[i];
                if(i==0) {
                    files.put(name.withSuffix("_s.png"),LabPbrChecks.png(1,2,texel,0xff000000));
                    var sequence=new AtlasTransfers.Sequence(new int[]{0,1},new int[]{2,2},1,true);
                    regions.add(new LabPbr.Region(name,0,0,16,16,sequence,2));
                } else {
                    files.put(name.withSuffix(normal?"_n.png":"_s.png"),LabPbrChecks.png(4,4,texel));
                    regions.add(new LabPbr.Region(name,16*i,0,16,16,null,1));
                }
            }
            files.put(Identifier.parse("probe:textures/entity/test_s.png"),LabPbrChecks.png(4,4,spec[2]));
            published=LabPbr.publish(blocks,ATLAS,16,regions);
        } else if(f==3)published.tick();
        else if(f==4) {
            // Replace the atlas before the old one retires. Depth moves the
            // center sample across a sharp emission boundary on this face.
            var old=published;
            var name=Identifier.parse("probe:textures/block/relief");
            files.put(name.withSuffix("_n.png"),LabPbrChecks.png(4,4,0x008080ff));
            files.put(name.withSuffix("_s.png"),LabPbrChecks.png(4,4,0xfe000000,0xfe000000,0xff000000,0xff000000));
            var steps=Identifier.parse("probe:textures/block/steps");
            files.put(steps.withSuffix("_n.png"),LabPbrChecks.png(4,4,0xff8080ff,0xff8080ff,0x008080ff,0x008080ff));
            var copper=Identifier.parse("probe:textures/block/copper");
            files.put(copper.withSuffix("_s.png"),LabPbrChecks.png(4,4,0xffdcff00));
            published=LabPbr.publish(blocks,ATLAS,16,List.of(
                    new LabPbr.Region(name,16,0,16,16,null,1),
                    new LabPbr.Region(name,48,0,16,16,null,1),
                    new LabPbr.Region(steps,64,0,16,16,null,1),
                    new LabPbr.Region(copper,80,0,16,16,null,1),
                    new LabPbr.Region(copper,96,0,16,16,null,1)));
            old.retire();
        } else if(f==GLOSSY) {
            var old=published;
            var leaf=Identifier.parse("probe:textures/block/leaf");
            var grass=Identifier.parse("probe:textures/block/grass");
            var iron=Identifier.parse("probe:textures/block/iron");
            // Oblique normal, dark green tint, zero and low dielectric F0.
            for(var name:List.of(leaf,grass))
                files.put(name.withSuffix("_n.png"),LabPbrChecks.png(4,4,0xff1a80ff));
            files.put(leaf.withSuffix("_s.png"),LabPbrChecks.png(4,4,0xff730000));
            files.put(grass.withSuffix("_s.png"),LabPbrChecks.png(4,4,0xff510a36));
            files.put(iron.withSuffix("_s.png"),LabPbrChecks.png(4,4,0xffaaf400));
            published=LabPbr.publish(blocks,ATLAS,16,List.of(
                    new LabPbr.Region(leaf,0,0,16,16,null,1),
                    new LabPbr.Region(grass,16,0,16,16,null,1),
                    new LabPbr.Region(iron,48,0,16,16,null,1),
                    new LabPbr.Region(iron,96,0,16,16,null,1)));
            old.retire();
        } else if(f==BACK) {
            var old=published;
            var regions=new ArrayList<LabPbr.Region>();
            int[] blue={0,65,255,255};
            for(int i=0;i<blue.length;i++) {
                var name=Identifier.parse("probe:textures/block/back"+i);
                files.put(name.withSuffix("_s.png"),LabPbrChecks.png(4,4,0xff000000|blue[i]));
                regions.add(new LabPbr.Region(name,16*i,0,16,16,null,1));
            }
            published=LabPbr.publish(blocks,ATLAS,16,regions);
            old.retire();
        }
        int slot=f==0?5:9;
        materials.refresh(gpu,f!=OFF);
        var slots=Map.of(blocks,0,item,slot);
        var resources=ResourceProvider.fromMap(files);
        long end=System.nanoTime()+5_000_000_000L;
        while(!materials.bind(gpu,cmd,data,slots,resources,null) && (f==0 || f==4 || f==GLOSSY || f==BACK)) {
            if(System.nanoTime()>end)throw new AssertionError("Atlas never uploaded");
            Thread.sleep(1);
        }
        if(f==OFF && data.getLong(Frame.MATERIALS)!=0 || f!=OFF && data.getLong(Frame.MATERIALS+8*slot)==0 ||
                f>0 && data.getLong(Frame.MATERIALS+5*8)!=0)throw new AssertionError("Stale material slot");
        var b=frame.dynamicUpload.mapped.clear();
        for(int i=0;i<8;i++) {
            int flags=i==2?DYNAMIC|(slot<<TEXTURE):0;
            if(i==5 && f>=4)flags=material(CUTOUT,"block/copper_grate",0);
            if(back)flags=switch(i) {
                case 0,1,4 -> material(CUTOUT,"block/oak_leaves",0);
                case 5,6 -> material(CUTOUT,"block/short_grass",0);
                case 3 -> 0;
                default -> CUTOUT;
            };
            if(f==CANOPY && i==5)flags|=240<<12;
            int tint=f>=GLOSSY && f<=SUN && i<=1?0xff208044:-1;
            for(int k=0;k<4;k++) {
                float u=k==0||k==3?0:1,v=k<2?1:0;
                b.putFloat(i%4-2+u).putFloat(1-i/4-v).putFloat(-2)
                        .putFloat((i+(i==6?1-u:u))/8).putFloat(v).putInt(tint).putInt(flags);
            }
        }
        if(f==SUN)return 8;
        if(back) {
            // Block the sun behind tile 5 only. The same grass on tile 6 is clear.
            for(int k=0;k<4;k++) {
                float u=k==0||k==3?0:1,v=k<2?1:0;
                b.putFloat(-1+u).putFloat(.3f-v).putFloat(-2.4f)
                        .putFloat(.94f).putFloat(.5f).putInt(-1).putInt(0);
            }
            if(f==CANOPY) {
                // Behind tile 4 the _s map disables leaf transmission. Two
                // copies at one boundary behind tile 2 must attenuate once.
                int leaves=material(CUTOUT,"block/oak_leaves",0);
                for(int layer=0;layer<3;layer++)for(int k=0;k<4;k++) {
                    float u=k==0||k==3?0:1,v=k<2?1:0;
                    b.putFloat((layer==0?-2:0)+u).putFloat((layer==0?.3f:1.3f)-v).putFloat(-2.4f)
                            .putFloat(layer==0?.0625f:.3125f).putFloat(.5f).putInt(-1).putInt(leaves);
                }
            }
            return b.position()/QUAD;
        }
        // Place a white emitter behind the camera in the conductor's reflection.
        // Blue skylight alone may dominate the conductor's spectral response.
        for(int k=0;k<4;k++) {
            float u=k==0||k==3?0:1,v=k<2?1:0;
            b.putFloat(2+4*u).putFloat(3-4*v).putFloat(1)
                    .putFloat(.94f).putFloat(.5f).putInt(-1).putInt(7<<EMISSION);
        }
        if(f<4 || f>=GLOSSY)return 9;
        for(int k=0;k<4;k++) {
            float u=k==0||k==3?0:1,v=k<2?1:0;
            b.putFloat(-1.5f+1.5f*u).putFloat(-1.5f*v).putFloat(-3)
                    .putFloat(.94f).putFloat(.5f).putInt(-1).putInt(7<<EMISSION);
        }
        // An opaque texel on the far side must not close the hole in front.
        for(int k=0;k<4;k++) {
            float u=k==0||k==3?1:0,v=k<2?1:0;
            b.putFloat(-1.25f+1.25f*u).putFloat(-1.25f*v).putFloat(-2.5f)
                    .putFloat(.69f).putFloat(.5f).putInt(-1).putInt(material(CUTOUT,"block/copper_grate",0));
        }
        return 11;
    }

    public void close() {
        if(published!=null)published.retire();
        materials.close();
    }

    private static float value(ByteBuffer guides,int i,int lane) {
        return Float.float16ToFloat(guides.getShort((384*(148-i/4*80)+72+i%4*80)*16+lane*2));
    }
    private static void near(float actual,float expected) {
        if(!(Math.abs(actual-expected)<.012))throw new AssertionError("LabPBR expected "+expected+" got "+actual);
    }
    private static int offset(int x,int y) { return (y*384+x)*16; }
    // Convert ray length to axial depth in the unjittered 384x216 camera.
    private static float depth(ByteBuffer samples,int x,int y) {
        double dx=(x+.5-192)/160.,dy=(y+.5-108)/160.;
        return (float)(samples.getFloat(offset(x,y)+8)/Math.sqrt(1+dx*dx+dy*dy));
    }
    private static void relief(ByteBuffer guides,ByteBuffer samples,int f) {
        boolean on=f!=6;
        near(value(guides,0,0),0);
        near(value(guides,1,0),on?5.5f:0);
        near(Float.float16ToFloat(guides.getShort(offset(172,148))),0);
        // Both outermost columns travel across sprite boundaries. A fade
        // or atlas-wide clamp gives the opposite emission and wrong depth.
        near(Float.float16ToFloat(guides.getShort(offset(112,148))),on?0:5.5f);
        near(Float.float16ToFloat(guides.getShort(offset(351,148))),on?5.5f:0);
        near(depth(samples,112,148),on?2.3f:2);
        near(depth(samples,351,148),on?2.3f:2);
        for(int x=76;x<=81;x++) {
            float u=(x+.5f-32)/80;
            float slope=(u-2)/2;
            float z=switch(f) {
                case 4 -> (.5f-u)/slope;
                case 5 -> 1.2f*(u-.375f)/(1-1.2f*slope);
                default -> 0;
            };
            near(depth(samples,x,68),2+z);
            near(samples.get(offset(x,68)+12)/127f,f==4?1:f==5?.76822f:0);
            near(samples.get(offset(x,68)+14)/127f,f==4?0:f==5?.64018f:1);
        }
        near(depth(samples,132,68),3);
        near(depth(samples,152,68),2);
        float broad=value(guides,5,3);
        if(!(broad>.4f && broad<.95f && value(guides,6,3)<broad))
            throw new AssertionError("Grate must be less mirror-like than solid copper: "+broad);
    }
    private static void reflection(ByteBuffer guides,ByteBuffer samples,int f) {
        near(value(guides,0,3),68*68/65025f);
        near(value(guides,0,4),128*128/65025f);
        near(value(guides,0,5),32*32/65025f);
        float g=value(guides,1,4);
        if(!(g>.17f && g<.25f))throw new AssertionError("Grass base color "+g);
        near(value(guides,1,3),g*68*68/(128*128));
        near(value(guides,1,5),g/16);
        float direct=value(guides,3,0);
        if(f==GLOSSY) {
            float total=0;
            for(int y=140;y<156;y++)for(int x=304;x<320;x++)
                total+=Float.float16ToFloat(samples.getShort(offset(x,y)));
            if(!(total/256>.5f && direct<.1f && value(guides,3,3)>.95f))
                throw new AssertionError("Filtered reflection "+total/256+", direct "+direct);
        } else if(f==SINGLE) {
            if(!(direct>.5f && value(guides,3,3)<.6f))throw new AssertionError("Single reflection "+direct);
        } else if(!(direct>2 && value(guides,6,0)<direct*.3f))
            throw new AssertionError("Directional sun "+direct+" vs "+value(guides,6,0));
    }
    private static float clearBack;
    static void pixels(ByteBuffer guides,ByteBuffer samples,int f) {
        if(f==3) {
            near(value(guides,0,0),2.75f);
        } else if(f>=4 && f<=6) {
            relief(guides,samples,f);
        } else if(f==BACK || f==BACK_AIR) {
            // White cards. Explicit B=0/65 disable the default leaf, B=255
            // transmits on the cutout only. Neither the wall nor shade leaks.
            for(int i:new int[]{0,1,3,5,7})near(value(guides,i,0),0);
            for(int i:new int[]{2,4,6})if(!(value(guides,i,0)>.05f))
                throw new AssertionError("No transmitted daylight at tile "+i+" in frame "+f);
            if(f==BACK)clearBack=value(guides,2,0);
        } else if(f==CANOPY) {
            near(value(guides,4,0),0);
            float ratio=value(guides,2,0)/clearBack;
            if(!(ratio>.56f && ratio<.62f && value(guides,5,0)>.02f))
                throw new AssertionError("Leaf boundary "+ratio+" or diffuse scatter "+value(guides,5,0));
        } else if(f==NO_SCATTER) {
            for(int i=0;i<8;i++)near(value(guides,i,0),0);
        } else if(f>=GLOSSY && f<OFF) {
            reflection(guides,samples,f);
        } else if(f==OFF) {
            for(int i=0;i<8;i++) {
                near(value(guides,i,0),0);
                if(i==5) {
                    if(!(value(guides,i,3)>.1f && value(guides,i,3)<.9f))
                        throw new AssertionError("Integrated copper grate fallback");
                    continue;
                }
                near(value(guides,i,3),1);
            }
        } else {
            if(f==0) {
                near(value(guides,0,0),5.5f);
                near(value(guides,1,0),0);
                near(value(guides,2,0),2.75f);
            } else {
                if(!(value(guides,5,0)>value(guides,6,0)+.01f))throw new AssertionError("Mirrored tangent");
                float r=value(guides,3,0),g=value(guides,3,1),b=value(guides,3,2);
                if(!(r>.9 && r>g && g>b && b>.3))throw new AssertionError("Gold reflection "+r+", "+g+", "+b);
            }
            near(value(guides,3,3),0);
            near(value(guides,4,3),64/255f);
            near(value(guides,7,3),1);
        }
        System.out.println("LabPBR "+List.of("emission and AO","normals and metal","air path",
                "animated emission","sharp walls and wrap","smooth relief and wrap","zero depth",
                "grazing tint and glossy reflection","single-ray metal","metal sun lobe and PCF",
                "transmitted daylight","transmitted daylight and PCF","leaf boundaries and sky scatter",
                "disabled scattering","fallback").get(f)+" PASS");
    }
}
