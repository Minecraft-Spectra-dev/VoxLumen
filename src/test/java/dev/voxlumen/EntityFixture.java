package dev.voxlumen;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.font.GlyphInfo;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GlyphSource;
import net.minecraft.client.gui.font.GlyphRenderTypes;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.object.banner.BannerFlagModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.blockentity.AbstractEndPortalRenderer;
import net.minecraft.client.renderer.blockentity.TheEndPortalRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.client.renderer.entity.state.BoatRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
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
        capture.reset(data,null,Config.defaults());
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
        var firstBoat=new BoatRenderState();
        var secondBoat=new BoatRenderState();
        // These snapshots precede registry bootstrap, so both types are null.
        firstBoat.x=.7;
        secondBoat.x=-.4;
        secondBoat.y=.42;
        var hulls=List.<EntityRenderState>of(firstBoat,state,secondBoat);
        check(Dynamic.findRiddenBoat(hulls,state,firstBoat.entityType)==secondBoat,"Wrong hull for seated passenger");
        state.z=5;
        check(Dynamic.findRiddenBoat(hulls,state,firstBoat.entityType)==null,"Distant boat selected");
        state.z=0;
        var mount=Dynamic.class.getDeclaredField("riddenBoat");
        mount.setAccessible(true);
        mount.set(capture,secondBoat);
        for(var boat:List.of(firstBoat,secondBoat)) {
            storage.submitModel(model,boat,pose,type,0,OverlayTexture.NO_OVERLAY,-1,null,0);
            capture.consume(storage);
            face(data,normal|(boat==secondBoat?RIDDEN_BOAT:0));
        }
        mount.set(capture,null);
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
        for(boolean burning:new boolean[]{true,false}) {
            state.displayFireAnimation=burning;
            storage.submitModel(model,state,pose,type,0xf000f0,OverlayTexture.pack(0f,true),-1,null,0);
            capture.consume(storage);
            face(data,normal|RED_OVERLAY|(burning?3<<EMISSION:0));
        }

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
        eyes(capture,data,model,(Map<Identifier,Integer>)slots.get(capture));
        portals(capture,data,(Map<Identifier,Integer>)slots.get(capture));
        var beam=net.minecraft.client.renderer.blockentity.BeaconRenderer.BEAM_LOCATION;
        ((Map<Identifier,Integer>)slots.get(capture)).put(beam,6);
        net.minecraft.client.renderer.blockentity.BeaconRenderer.submitBeaconBeam(pose,storage,beam,0,1,
                0,16,0xffff8040,.2f,.25f);
        capture.consume(storage);
        int cores=0,halos=0;
        for(int i=0;i<data.position();i+=QUAD) {
            int tag=data.getInt(i+24);
            if(tag==(CUTOUT|DYNAMIC|BEAM_CORE|(6<<TEXTURE)))cores++;
            if(tag==(CUTOUT|DYNAMIC|BEAM_GLOW|(6<<TEXTURE)))halos++;
            check((data.getInt(i+20)&0xffffff)==0x4080ff,"Beacon beam lost glass dye");
        }
        check(cores==4 && halos==4,"Beacon core and halo layers "+cores+" "+halos);
        data.clear();
        banners(capture,data,texture);
        signs(capture,data,texture);
        originalFlames(capture,data);
        flames(capture,data);
        leashes(capture,data);
    }
    private static void eyes(Dynamic capture,ByteBuffer data,Model<Object> model,Map<Identifier,Integer> slots) {
        var pose=new PoseStack();
        var storage=new SubmitNodeStorage();
        storage.setUseImprovedTransparency(true);
        var state=new LivingEntityRenderState();
        for(String name:List.of("enderman/enderman","spider/spider","spider/cave_spider","enderdragon/dragon","allay/allay")) {
            var skin=Identifier.withDefaultNamespace("textures/entity/"+name+".png");
            var mask=Identifier.withDefaultNamespace("textures/entity/"+name.replace("cave_spider","spider")+"_eyes.png");
            boolean allay=name.startsWith("allay");
            int tag=allay?ALLAY_EYES:(name.startsWith("enderdragon")?DRAGON_EYES:EYE_LAYER)|(63<<EYE_SLOT);
            slots.put(skin,6);
            slots.put(mask,63);
            if(!allay) storage.submitModel(model,state,pose,RenderTypes.eyes(mask),0,OverlayTexture.NO_OVERLAY,0);
            storage.order(1).submitModel(model,state,pose,RenderTypes.entityCutout(skin),0,OverlayTexture.pack(0f,true),0);
            capture.consume(storage);
            check(data.position()==QUAD,"Duplicate eye geometry for "+name);
            int body=CUTOUT|DYNAMIC|WATER_BODY|RED_OVERLAY|(6<<TEXTURE);
            for(int k=0;k<4;k++)check(data.getInt(k*STRIDE+24)==(body|((k&1)==0?0:tag)),
                    "Eye mask or hurt overlay lost on "+name+" corner "+k);
            data.clear();
            if(allay)continue;
            storage.submitModel(model,state,pose,RenderTypes.eyes(mask),0,OverlayTexture.NO_OVERLAY,0);
            capture.consume(storage);
            check(data.position()==QUAD && data.getInt(STRIDE+24)==(CUTOUT|DYNAMIC|WATER_BODY|(63<<TEXTURE)|tag),
                    "Missing standalone eyes for "+name);
            data.clear();
            storage.submitModel(model,state,pose,RenderTypes.entityCutout(skin),0,OverlayTexture.NO_OVERLAY,0);
            capture.consume(storage);
            face(data,body&~RED_OVERLAY);
        }
        var missing=Identifier.withDefaultNamespace("textures/entity/spider/spider_eyes.png");
        capture.reset(data,null,Config.defaults());
        slots.put(missing,Dynamic.WHITE);
        storage.submitModel(model,state,pose,RenderTypes.eyes(missing),0,OverlayTexture.NO_OVERLAY,0);
        capture.consume(storage);
        check(data.position()==0,"A missing eye texture produced a white model");
        slots.put(Identifier.withDefaultNamespace("test"),63);
        System.out.println("  Paired and standalone eye layers, allay mask, hurt overlay and texture fallback PASS");
    }
    private static void portals(Dynamic capture,ByteBuffer data,Map<Identifier,Integer> slots) {
        slots.put(AbstractEndPortalRenderer.END_SKY_LOCATION,5);
        slots.put(AbstractEndPortalRenderer.END_PORTAL_LOCATION,37);
        var pose=new PoseStack();
        var storage=new SubmitNodeStorage();
        storage.setUseImprovedTransparency(true);
        // Use the vanilla submission path directly. Constructing a block entity
        // render state would initialize the game registries in this offline JVM.
        class PortalFaces extends TheEndPortalRenderer {
            static void submitFace(boolean gateway,PoseStack pose,SubmitNodeStorage storage) {
                pose.pushPose();
                if(!gateway) pose.mulPose(TRANSFORMATION);
                submitCube(List.of(Direction.UP),gateway?RenderTypes.endGateway():RenderTypes.endPortal(),pose,storage);
                pose.popPose();
            }
        }
        for(boolean gateway:new boolean[]{false,true}) {
            PortalFaces.submitFace(gateway,pose,storage);
            capture.consume(storage);
            for(int i=0;i<QUAD;i+=STRIDE) {
                check(data.getFloat(i+4)==(gateway?1f:.75f),"Portal transform");
                check(data.getFloat(i+12)==5,"End sky slot missing");
            }
            face(data,CUTOUT|DYNAMIC|END_PORTAL|(15<<EMISSION)|(37<<TEXTURE));
        }
    }
    private static void banners(Dynamic capture,ByteBuffer data,Identifier atlas) {
        var model=new BannerFlagModel(BannerFlagModel.createFlagLayer(true).bakeRoot());
        var type=RenderTypes.entityCutout(atlas);
        var storage=new SubmitNodeStorage();
        storage.setUseImprovedTransparency(true);
        var pose=new PoseStack();
        var blank=new SpriteContents(Sheets.BANNER_BASE.texture(),new FrameSize(16,16),new NativeImage(16,16,true));
        try(var cloth=new TextureAtlasSprite(atlas,blank,32,16,0,0,0) {};
            var dye=sprite(0);var pattern=sprite(16)) {
            for(int count:new int[]{0,1,16,17}) {
                // Simulate an earlier world BLAS in the same upload, then a held flag.
                data.clear().position(2*QUAD);
                storage.submitModel(model,.25f,pose,type,0,OverlayTexture.NO_OVERLAY,-1,cloth,0);
                storage.order(1).submitModel(model,.25f,pose,type,0,OverlayTexture.NO_OVERLAY,0xffc01234,dye,0);
                for(int i=count-1;i>=0;i--)
                    storage.order(i+2).submitModel(model,.25f,pose,type,0,OverlayTexture.NO_OVERLAY,
                            0xff000000|i,pattern,0);
                if(count==17) data.limit(8*QUAD);
                capture.consume(storage);
                check(data.position()==8*QUAD,"More than one flag mesh or incomplete cloth");
                int layers=count==17?0:count;
                int flags=DYNAMIC|CUTOUT|(63<<TEXTURE)|(layers==0?0:BANNER_LAYERS);
                for(int i=2*QUAD;i<data.position();i+=2*STRIDE) {
                    check(data.getInt(i+20)==0xff3412c0 && data.getInt(i+24)==flags,"Banner dye or overlay");
                    if(layers>0) check(data.getInt(i+STRIDE+20)==(((data.limit()-2*QUAD)/STRIDE<<5)|layers),
                            "Layer reference relative to wrong BLAS");
                }
                var all=data.duplicate().order(data.order()).clear();
                for(int i=0;i<layers;i++) {
                    int offset=data.limit()+i*STRIDE;
                    check(all.getFloat(offset)==1 && all.getFloat(offset+4)==1 && all.getFloat(offset+8)==.5f
                            && all.getFloat(offset+12)==0 && all.getInt(offset+20)==(0xff000000|i<<16),
                            "Banner layer mapping, order or dye");
                }
            }
        }
        data.clear();
        capture.consume(storage);
        check(data.position()==0,"Stale banner layers");
        System.out.println("  Banner dye, ordered patterns, triangle references, capacity fallback and retirement PASS");
    }
    private static void signs(Dynamic capture,ByteBuffer data,Identifier atlas) {
        var color=new BakedSheetGlyph(GlyphInfo.simple(6),GlyphRenderTypes.createForColorTexture(atlas),
                null,0,.25f,0,.5f,0,5,0,8);
        var mask=new BakedSheetGlyph(GlyphInfo.simple(9),GlyphRenderTypes.createForGrayscaleTexture(atlas),
                null,.5f,1,0,.5f,0,8,0,8);
        var source=new GlyphSource() {
            public BakedSheetGlyph getGlyph(int code) { return code<128?color:mask; }
            public BakedSheetGlyph getRandomGlyph(RandomSource random,int code) { return getGlyph(code); }
        };
        var font=new Font(new Font.Provider() {
            public GlyphSource glyphs(FontDescription description) { return source; }
            public BakedSheetGlyph effect() { return color; }
        });
        var storage=new SubmitNodeStorage();
        storage.setUseImprovedTransparency(true);
        var pose=new PoseStack();
        var text=FormattedCharSequence.forward("A\u4e2d",Style.EMPTY);
        int flags=CUTOUT|DYNAMIC|(63<<TEXTURE);
        for(var mode:Font.DisplayMode.values()) {
            storage.submitText(pose,1,2,text,false,mode,0,0xff123456,0,0);
            capture.consume(storage,font);
            if(mode==Font.DisplayMode.POLYGON_OFFSET) {
                check(data.position()==2*QUAD && data.getInt(24)==(flags|SIGN_COLOR)
                        && data.getInt(QUAD+24)==(flags|SIGN_MASK),"Sign atlas or glyph count");
                check(data.getInt(20)==0xff563412 && data.getFloat(QUAD+12)==.5f
                        && data.getFloat(QUAD)-data.getFloat(0)==6,"Sign dye, UV or advance");
            } else check(data.position()==2*QUAD && data.getInt(24)==(flags|LABEL_COLOR)
                    && data.getInt(QUAD+24)==(flags|LABEL_MASK),"Missing name tag");
            data.clear();
        }
        for(boolean reverse:new boolean[]{true,false}) {
            for(boolean normal:new boolean[]{reverse,!reverse})
                storage.submitText(pose,1,2,text,false,normal?Font.DisplayMode.NORMAL:Font.DisplayMode.SEE_THROUGH,
                        0,normal?0xff123456:0x80ffffff,normal?0:0x40000000,0);
            capture.consume(storage,font);
            int ink=0,background=0;
            for(int p=0;p<data.position();p+=QUAD) {
                int tint=data.getInt(p+20);
                if(tint==0xff563412)ink++;
                if(tint==0x40000000)background++;
            }
            check(ink==2 && background==1 && data.position()==3*QUAD,"Duplicated name tag or missing background");
            data.clear();
        }
        for(int side:new int[]{1,-1}) {
            pose.last().pose().scaling(1,-1,side);
            storage.submitText(pose,0,0,text,false,Font.DisplayMode.POLYGON_OFFSET,
                    LightCoordsUtil.FULL_BRIGHT,0xffccaa55,0,0xff224466);
            capture.consume(storage,font);
            check(data.position()==18*QUAD && data.getInt(24)==(flags|SIGN_COLOR|7<<EMISSION),
                    "Missing luminous sign or eight-way outline");
            check(data.getInt(20)==0xff55aacc && data.getInt(2*QUAD+20)==0xff664422
                    && side*(data.getFloat(8)-data.getFloat(2*QUAD+8))>0,"Ink behind outline");
            data.clear();
        }
        data.limit(2*QUAD);
        storage.submitText(pose,0,0,text,false,Font.DisplayMode.POLYGON_OFFSET,
                LightCoordsUtil.FULL_BRIGHT,0xffccaa55,0,0xff224466);
        capture.consume(storage,font);
        check(data.position()==2*QUAD && data.getInt(QUAD+20)==0xff55aacc,"Outline displaced ink");
        data.clear();
        storage.submitText(pose,0,0,FormattedCharSequence.EMPTY,false,Font.DisplayMode.POLYGON_OFFSET,0,-1,0,0);
        capture.consume(storage,font);
        check(data.position()==0,"Stale sign text");
        System.out.println("  Sign layout, grayscale, dye, outline depth, budget and paired name tags PASS");
    }
    private static void leashes(Dynamic capture,ByteBuffer data) {
        var storage=new SubmitNodeStorage();
        var pose=new PoseStack();
        pose.translate(2,1,-3);
        var leash=new EntityRenderState.LeashState();
        leash.offset=new Vec3(.5,1,0);
        leash.start=new Vec3(100,65,100);
        for(int height:new int[]{2,-2,0}) for(boolean slack:new boolean[]{false,true}) {
            leash.slack=slack;
            leash.end=leash.start.add(height==0?4:0,height,0);
            storage.submitLeash(pose,leash);
            capture.consume(storage);
            check(data.position()==48*QUAD,"Incomplete leash strips");
            for(int i=0;i<data.position();i+=STRIDE) {
                for(int c=0;c<3;c++) check(Float.isFinite(data.getFloat(i+c*4)),"Invalid leash position");
                check(data.getInt(i+24)==(DYNAMIC|(Dynamic.WHITE<<TEXTURE)),"Unexpected leash material");
            }
            int mid=12*QUAD;
            float x=(data.getFloat(mid)+data.getFloat(mid+STRIDE))*.5f;
            float y=(data.getFloat(mid+4)+data.getFloat(mid+STRIDE+4))*.5f;
            check(Math.abs(x-(height==0?4.5f:2.5f))<.0001f,"Leash attachment");
            check(Math.abs(y-(2.025f+height*.5f-(slack?Math.abs(height)*.25f:0)))<.0001f,"Leash slack");
            check(data.getInt(20)!=data.getInt(QUAD+20),"Missing alternating leash color");
            data.clear();
        }
        leash.end=leash.start;
        storage.submitLeash(pose,leash);
        capture.consume(storage);
        check(data.position()==0,"Coincident leash anchors");
        System.out.println("  Leash attachment, slack, vertical and coincident ends PASS");
    }
    private static void flames(Dynamic capture,ByteBuffer data) {
        var settings=Config.defaults().properties();
        settings.setProperty("volumetricFire","true");
        var volumetric=Config.parse(settings);
        capture.reset(data,null,volumetric);
        var state=new LivingEntityRenderState();
        state.boundingBoxHeight=1.8f;
        var storage=new SubmitNodeStorage();
        var pose=new PoseStack();
        pose.translate(2,1,-3);
        var rotation=new Quaternionf().rotationY((float)Math.PI/2);
        storage.submitFlame(pose,state,rotation);
        capture.consume(storage);
        check(data.position()==0,"Zero-width flame");
        state.boundingBoxWidth=.6f;
        storage.submitFlame(pose,state,rotation);
        capture.consume(storage);
        check(data.position()==6*QUAD,"Missing closed flame volume");
        for(int i=0;i<6;i++) {
            int offset=i*QUAD;
            check(data.getFloat(offset+12)==2 && data.getFloat(offset+20)==-3,"Entity center");
            float y=data.getFloat(offset+16),ry=data.getFloat(offset+STRIDE+16);
            check(Math.abs(y-ry-1)<.0001f && 2*ry>1.8f,"Entity fire height");
            for(int v=0;v<4;v++)
                check(data.getInt(offset+v*STRIDE+24)==(DYNAMIC|CUTOUT|PARTICLE|FIRE_VOLUME|FLAME|(15<<EMISSION)),
                        "Flame emission or shadow flags");
        }
        var first=data.flip().asReadOnlyBuffer();
        var second=ByteBuffer.allocate(64*QUAD).order(ByteOrder.nativeOrder());
        capture.reset(second,null,volumetric);
        storage.submitFlame(pose,state,new Quaternionf());
        capture.consume(storage);
        check(first.equals(second.flip()),"Entity fire turned with the camera");
        capture.reset(data,null,volumetric);
        capture.consume(storage);
        check(data.position()==0,"Fire persisted after the last submit");
        System.out.println("  Entity flame volume, bounds, camera invariance and retirement PASS");
    }
    private static TextureAtlasSprite sprite(int x) {
        var id=Identifier.withDefaultNamespace("fire_test");
        var contents=new SpriteContents(id,new FrameSize(16,16),new NativeImage(16,16,true));
        return new TextureAtlasSprite(id,contents,32,16,x,0,0) {};
    }
    private static void originalFlames(Dynamic capture,ByteBuffer data) {
        var settings=Config.defaults().properties();
        settings.setProperty("volumetricFire","false");
        try(var first=sprite(0);var second=sprite(16)) {
            capture.reset(data,id -> switch(id.texture().getPath()) {
                case "block/fire_0" -> first;
                case "block/fire_1" -> second;
                default -> throw new AssertionError(id);
            },Config.parse(settings));
            var state=new LivingEntityRenderState();
            state.boundingBoxHeight=1.8f;
            var storage=new SubmitNodeStorage();
            var pose=new PoseStack();
            pose.translate(2,1,-3);
            var rotation=new Quaternionf().rotationY((float)Math.PI/2);
            storage.submitFlame(pose,state,rotation);
            capture.consume(storage);
            check(data.position()==0,"Zero-width flame");
            state.boundingBoxWidth=.6f;
            storage.submitFlame(pose,state,rotation);
            capture.consume(storage);
            check(data.position()==5*QUAD,"Wrong flame height");
            check(Math.abs(data.getFloat(8)-data.getFloat(STRIDE+8)-.84f)<.0001f,"Flame rotation or scale");
            for(int i=0;i<5;i++) {
                int offset=i*QUAD;
                check(Math.abs(data.getFloat(offset+4)-(1+i*.45f*.84f))<.0001f,"Flame translation");
                float mid=(data.getFloat(offset+12)+data.getFloat(offset+STRIDE+12))*.5f;
                check(mid==(i%2==0?.25f:.75f),"Flame sprite alternation");
                for(int v=0;v<4;v++)
                    check(data.getInt(offset+v*STRIDE+24)==(DYNAMIC|CUTOUT|PARTICLE|(15<<EMISSION)),
                            "Flame texture, emission or shadow flags");
            }
            data.clear();
            capture.consume(storage);
            check(data.position()==0,"Fire persisted after the last submit");
            System.out.println("  Vanilla flame layers, rotation, sprites, emission and retirement PASS");
        }
    }
}
