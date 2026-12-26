package dev.voxlumen;

import com.mojang.blaze3d.vertex.*;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import java.lang.reflect.Proxy;
import java.nio.*;
import org.joml.Vector3f;

/** Runs the installed Indigo builder mixin together with VoxLumen on synthetic CPU-only geometry. */
public final class IndigoFixture {
    public static void run() throws Exception {
        var iface=Class.forName("net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadView");
        var ext=Class.forName("net.fabricmc.fabric.impl.client.indigo.renderer.render.SectionBufferBuilderExtension");
        var add=ext.getMethod("addQuad",float.class,float.class,float.class,iface,QuadInstance.class);
        Object quad=Proxy.newProxyInstance(iface.getClassLoader(),new Class<?>[]{iface},(obj,method,args) -> {
            int i=(int)args[0];
            return switch(method.getName()) {
                case "x","u" -> (i==1 || i==2) ? 1f:0f;
                case "y","v" -> i>=2 ? 1f:0f;
                case "z" -> .25f;
                case "lightmap" -> 0;
                case "color" -> 0xff80ff40;
                default -> throw new AssertionError(method);
            };
        });
        var fluid=new BakedQuad(new Vector3f(),new Vector3f(1,0,0),new Vector3f(1,1,0),new Vector3f(0,1,0),
                UVPair.pack(0,0),UVPair.pack(1,0),UVPair.pack(1,1),UVPair.pack(0,1),null,null);
        for(var layer:ChunkSectionLayer.values()) {
            Geometry.Layer captured;
            try(var bytes=new ByteBufferBuilder(2048)) {
                var builder=new SectionBufferBuilder(bytes,PrimitiveTopology.QUADS,layer);
                if (!ext.isInstance(builder)) throw new AssertionError("No Indigo mixin");
                var instance=new QuadInstance();
                instance.setColor(0xffffffff);
                add.invoke(builder,1f,2f,3f,quad,instance);
                add.invoke(builder,7f,0f,8f,quad,instance);
                builder.addFluidQuad(4,5,6,fluid,0xff80aaff,255,0);
                try(var mesh=builder.build()) {
                    captured=((Geometry.LayerLink)mesh).vl$get();
                    if (!(captured instanceof PackedQuads data) || data.count()!=3 || data.materials().length!=2)
                        throw new AssertionError("Indigo deduplication or packed capture");
                }
            }
            ByteBuffer dst=ByteBuffer.allocate(3*Geometry.QUAD).order(ByteOrder.nativeOrder());
            captured.write(dst);
            if (dst.position()!=dst.capacity() || dst.getFloat(0)!=1 || dst.getFloat(8)!=3.25f ||
                    dst.getFloat(Geometry.QUAD)!=7 || dst.getInt(20)!=0xff40ff80 ||
                    dst.getInt(2*Geometry.QUAD+20)!=0xffffaa80 || dst.getFloat(2*Geometry.QUAD+8)!=6)
                throw new AssertionError("Unexpected uploaded vertices for "+layer);
        }
        System.out.println("  Indigo live builder mixin + VoxLumen: solid/cutout/translucent, QuadView, fluids and deduplication PASS");
    }
}
