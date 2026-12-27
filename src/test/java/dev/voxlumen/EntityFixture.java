package dev.voxlumen;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemDisplayContext;
import org.joml.Vector3f;
import java.nio.*;
import java.util.*;
import static dev.voxlumen.Geometry.*;

/** Exercise the actual submit phases and transformed render types without a window or device. */
public final class EntityFixture {
    private static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    private static void face(ByteBuffer data,int expected) {
        check(data.position()==QUAD,"Expected one submitted face, got "+data.position()+" bytes");
        for(int i=0;i<QUAD;i+=STRIDE)
            check(data.getInt(i+24)==expected,"Material "+Integer.toHexString(data.getInt(i+24))+
                    " != "+Integer.toHexString(expected));
        data.clear();
    }
    @SuppressWarnings("unchecked")
    public static void run() throws Exception {
        var data=ByteBuffer.allocate(64*QUAD).order(ByteOrder.nativeOrder());
        var capture=new Dynamic(64);
        capture.reset(data);
        var texture=Identifier.withDefaultNamespace("test");
        // Pre-bind the final valid slot so an overlay cannot silently change the texture.
        var slots=Dynamic.class.getDeclaredField("slots");
        slots.setAccessible(true);
        ((Map<Identifier,Integer>)slots.get(capture)).put(texture,63);
        var pose=new PoseStack();
        var storage=new SubmitNodeStorage();
        storage.setUseImprovedTransparency(true);
        var cube=new ModelPart.Cube(0,0,0,0,0,1,1,1,0,0,0,false,16,16,Set.of(Direction.SOUTH));
        var model=new Model<Object>(new ModelPart(List.of(cube),Map.of()),RenderTypes::entityCutout) {};
        var type=RenderTypes.entityCutout(texture);
        var state=new LivingEntityRenderState();
        int normal=CUTOUT|DYNAMIC|WATER_BODY|(63<<TEXTURE);
        for(int i=0;i<=16;i++) {
            int overlay=OverlayTexture.pack(i==16?15:i,OverlayTexture.v(i==16));
            storage.submitModel(model,state,pose,type,0,overlay,0x80402010,null,0);
            capture.consume(storage);
            check(data.getInt(20)==0x80102040,"Tint or alpha changed");
            face(data,normal|(i<<OVERLAY));
        }
        storage.submitModel(model,state,pose,RenderTypes.eyes(texture),0,OverlayTexture.pack(1f,true),-1,null,0);
        capture.consume(storage);
        face(data,normal);

        var info=new BakedQuad.MaterialInfo(null,null,type,type,type,-1,null,4);
        var quad=new BakedQuad(new Vector3f(),new Vector3f(1,0,0),new Vector3f(1,1,0),new Vector3f(0,1,0),
                0,0,0,0,Direction.SOUTH,info);
        var part=new BlockStateModelPart() {
            public List<BakedQuad> getQuads(Direction side) { return side==null?List.of(quad):List.of(); }
            public boolean useAmbientOcclusion() { return false; }
            public Material.Baked particleMaterial() { return null; }
            public int materialFlags() { return 0; }
        };
        int baked=CUTOUT|DYNAMIC|(4<<EMISSION);
        storage.submitBlockModel(pose,type,List.of(part),new int[0],0,OverlayTexture.pack(1f,false),-1);
        capture.consume(storage);
        face(data,baked|(15<<OVERLAY));
        var quads=new ItemQuads(List.of(quad),List.of(quad),List.of());
        for(boolean hurt:new boolean[]{true,false}) {
            storage.submitItem(pose,ItemDisplayContext.GROUND,0,OverlayTexture.pack(0f,hurt),0,
                    new int[0],quads,ItemStackRenderState.FoilType.NONE);
            capture.consume(storage);
            face(data,baked|(hurt?RED_OVERLAY:0));
        }
        System.out.println("  Model, block and item overlays, tint, texture slot and reset PASS");
    }
}
