package dev.voxlumen;

import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.util.*;
import javax.imageio.ImageIO;

final class LabPbrChecks {
    static Resource png(int w,int h,int... argb) throws IOException {
        var image=new BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB);
        for(int y=0;y<h;y++)for(int x=0;x<w;x++)image.setRGB(x,y,argb[(y*w+x)%argb.length]);
        var stream=new ByteArrayOutputStream();
        ImageIO.write(image,"png",stream);
        var bytes=stream.toByteArray();
        return new Resource(null,()->new ByteArrayInputStream(bytes));
    }

    static void run() throws Exception {
        var name=Identifier.parse("example:textures/block/ore");
        var resources=ResourceProvider.fromMap(Map.of(
                name.withSuffix("_s.png"),png(2,4,0xff7fe708,0xfe7fe708,0xff7fe708,0xfe7fe708,0x00ff1002,0x00ff1002,0x00ff1002,0x00ff1002),
                name.withSuffix("_n.png"),png(1,1,0x568080ff)));
        var atlas=new MaterialAtlas(64,32);
        var seq=new AtlasTransfers.Sequence(new int[]{1,0},new int[]{2,3},1,true);
        atlas.add(resources,name,24,8,16,16,seq,2);
        atlas.add(ResourceProvider.EMPTY,name,0,0,8,8,null,1);
        var coverage=atlas.coverage();
        var quads=ByteBuffer.allocate(Geometry.QUAD).position(Geometry.QUAD);
        int material=Geometry.DYNAMIC|3<<Geometry.TEXTURE;
        for(int i=0;i<Geometry.QUAD;i+=Geometry.STRIDE)
            quads.putFloat(i+12,.1f).putFloat(i+16,.5f).putInt(i+24,material);
        if(coverage.used(quads,3) || !coverage.used(quads,0))throw new AssertionError("Unmapped item or terrain");
        quads.putFloat(3*Geometry.STRIDE+12,.8f);
        if(!coverage.used(quads,3) || coverage.used(quads,4))throw new AssertionError("Interior UV coverage or slot");
        quads.putInt(24,material|Geometry.PARTICLE);
        if(!coverage.used(quads,3))throw new AssertionError("Second triangle uses material");
        quads.putInt(2*Geometry.STRIDE+24,material|Geometry.PARTICLE);
        if(coverage.used(quads,3))throw new AssertionError("Particle atlas bypass");
        quads.putInt(24,material).putFloat(3*Geometry.STRIDE+12,1.1f);
        if(!coverage.used(quads,3))throw new AssertionError("Wrapped UV");
        var data=IntBuffer.allocate(128);
        if(atlas.prepare(()->true)!=null)throw new AssertionError("Cancelled reload produced data");
        var animations=atlas.write(data,0,0,()->false);
        int left=data.get(4),right=data.get(5),pair=data.get(left+2);
        if(left==0 || right==0 || data.get(right+2)!=pair || data.get(left)!=(24|8<<16)
                || data.get(left+1)!=(16|16<<16))throw new AssertionError("Atlas cell links");
        int normal=data.get(pair),spec=data.get(pair+1);
        if(data.get(normal+4)!=0x56ff8080 || data.get(normal)!=(1|1<<16) || data.get(normal+3)!=0)
            throw new AssertionError("Static normal over animated albedo");
        if(data.get(spec+4)!=0x0008e77f || data.get(spec+5)!=0xfe08e77f || data.get(spec+8)!=0x7f08e77f)
            throw new AssertionError("Alpha sentinel or metallic mip");
        if(animations.size()!=1 || data.get(spec+1)!=spec+9 || data.get(spec+2)!=spec+4)
            throw new AssertionError("Wrong animation start");
        var a=animations.getFirst();
        var update=IntBuffer.allocate(3);
        if(!a.advance(1,update) || update.get(2)!=384 || a.advance(1,update) || !a.advance(2,update)
                || update.get(0)!=spec+4 || a.offset()!=(spec+1)*4L || !a.advance(5,update) || update.get(0)!=spec+9)
            throw new AssertionError("Animation interpolation/loop");
        if(MaterialAtlas.stride(7,5)!=42 || MaterialAtlas.stride(1,3)!=3)throw new AssertionError("Odd mips");
        if((MaterialAtlas.average(0x00000541,0x0000e704,0x0000e704,0x00000541,true)&0xff00)!=0xe700 ||
                (MaterialAtlas.average(0x0000e704,0x00000541,0x00000441,0x00000641,true)&0xff00)!=0x0500 ||
                (MaterialAtlas.average(0x0000e704,0x0000ea04,0x0000ea04,0x0000ea04,true)&0xff00)!=0xea00 ||
                (MaterialAtlas.average(0x00400004,0x00410004,0x00410004,0x00400004,true)&0xff0000)!=0x410000)
            throw new AssertionError("Categorical metallic/SSS mip encoding");
        System.out.println("LabPBR atlas, RGBA, missing maps, mips and animation PASS");
    }
}
