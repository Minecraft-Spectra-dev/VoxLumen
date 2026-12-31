package dev.voxlumen;

import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.model.geom.builders.UVPair;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.voxlumen.mixin.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.model.object.banner.BannerFlagModel;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.feature.*;
import net.minecraft.client.renderer.entity.state.BoatRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.blockentity.AbstractEndPortalRenderer;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.SpriteGetter;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.GameType;
import org.joml.Matrix4f;
import java.nio.ByteBuffer;
import java.util.*;
import static dev.voxlumen.Geometry.*;

/** CPU extraction only. All supported feature types feed a camera-relative, dynamic BLAS. */
public final class Dynamic implements VertexConsumer {
    public static final int TEXTURES = 64, WHITE = TEXTURES;
    private static final Direction[] SIDES = Direction.values();
    private final long[] views = new long[TEXTURES];
    private final VulkanGpuTextureView[] sources = new VulkanGpuTextureView[TEXTURES];
    private int textureLimit = TEXTURES;
    private final Map<Identifier,Integer> slots = new HashMap<>();
    private final Map<RenderType,Integer> typeSlots = new IdentityHashMap<>();
    private final Map<Matrix4f,List<ModelFeatureRenderer.Submit<?>>> banners = new LinkedHashMap<>();
    private final Map<EntityRenderState,EyeLayers> eyeLayers=new LinkedHashMap<>();
    private final QuadInstance instance = new QuadInstance();
    private final FlameFeatureRenderer flames=new FlameFeatureRenderer();
    private final WorldGlyphs glyphs=new WorldGlyphs();
    private final PoseStack pose = new PoseStack();
    private final int limit;
    private ByteBuffer data;
    private TextureManager textures;
    private SpriteGetter sprites;
    private boolean volumetricFire,enhancedLava;
    private int mode, vertex = -1;
    private boolean warned, hands, useOverlay;
    private int worldQuads, selfQuads, handStart;
    final BoatMasks boats=new BoatMasks();
    private BoatRenderState riddenBoat;
    private final HeldLights held=new HeldLights();
    private HeldLights.Hand heldItem;
    void addLights(LightSet lights) { held.addTo(lights); }
    public Dynamic(int maxQuads) { limit = maxQuads; }
    public long[] views() { return views; }
    VulkanGpuTextureView source(int slot) { return sources[slot]; }
    Map<Identifier,Integer> textureSlots() { return slots; }
    public int worldQuads() { return worldQuads; }
    public int selfQuads() { return selfQuads; }
    public int handStart() { return handStart; }
    public int handQuads() { return data.position()/QUAD - handStart; }
    void reset(ByteBuffer target,SpriteGetter sprites,Config config) {
        data = target.clear();
        this.sprites=sprites;
        volumetricFire=config.volumetricFire();
        enhancedLava=config.enhancedLava();
        boats.clear();
        vertex = -1;
        textureLimit = TEXTURES;
        slots.clear();
        typeSlots.clear();
    }
    void collect(Minecraft client, ByteBuffer target, Config config, DistantTerrain.Layer layer) {
        reset(target,client.getAtlasManager(),config);
        textures = client.getTextureManager();
        int block = texture(client.getAtlasManager().getAtlasOrThrow(net.minecraft.data.AtlasIds.BLOCKS).location());
        if (block != 0) throw new IllegalStateException("VoxLumen needs the 26.4 block texture atlas");
        Arrays.fill(views,1,views.length,views[0]);
        // Reserve the provider views only for an active LOD frame, before actor
        // textures are assigned. A new skin must never erase the horizon.
        if (layer != null) textureLimit = layer.bind(views);

        var game = client.gameRenderer;
        var state = game.gameRenderState();
        var level = state.levelRenderState;
        var player = level.playerRenderState;
        var camera = level.cameraRenderState;
        boolean playing = client.gameMode != null && client.gameMode.getPlayerMode() != GameType.SPECTATOR;
        held.update(level,playing);
        hands = false;
        var storage = new SubmitNodeStorage();
        storage.setUseImprovedTransparency(true);
        var avatar = player.avatarRenderState;
        boolean includeSelf = config.firstPersonPlayer() && playing && player.hasPlayer && avatar != null
                && !avatar.isSpectator && camera.isFirstPerson && !camera.isPanoramicMode
                && !camera.entityRenderState.isSleeping
                && client.player != null && client.getCameraEntity() == client.player;
        SubmitNodeStorage self = null;
        if (includeSelf) {
            self = new SubmitNodeStorage();
            self.setUseImprovedTransparency(true);
        }
        // Collection consumes and clears the frame's entity list.
        if (includeSelf && avatar.isPassenger && client.player.getVehicle() instanceof AbstractBoat boat)
            riddenBoat = findRiddenBoat(level.entityRenderStates, avatar, boat.getType());
        try {
            ((LevelBridge)client.levelRenderer).vl$updateAndCollect(storage,self);
            consume(storage,client.font);
        } finally {
            riddenBoat = null;
        }
        worldQuads = data.position()/QUAD;
        if (self != null) consume(self);
        handStart = data.position()/QUAD;
        selfQuads = handStart - worldQuads;
        hands = true;
        if (player.hasPlayer && camera.isFirstPerson && !camera.isPanoramicMode
                && !camera.entityRenderState.isSleeping && !state.guiRenderState.isHudHidden
                && playing) {
            var hand = new SubmitNodeStorage();
            var poses = new PoseStack();
            var inverse = camera.viewRotationMatrix.invert(new Matrix4f());
            poses.mulPose(inverse);
            float hudY = (float)Math.tan(Math.toRadians(camera.hudFov) * .5);
            float zoom = 1 / (Math.max(.01f,hudY) * Math.max(.01f, Math.abs(camera.projectionMatrix.m11())));
            poses.scale(zoom, zoom, 1);
            game.firstPersonHandsAndItemsRenderer.submitHandsWithItems(camera.cameraEntityPartialTicks, poses,
                    hand, player, player.firstPersonHandsAndItems);
            consume(hand);
        }
        hands=false;
    }
    // BoatRenderState has no entity id. Use the passenger and hull positions
    // from the same render snapshot, including the offset of a second seat.
    static BoatRenderState findRiddenBoat(List<EntityRenderState> states, EntityRenderState rider,
                                         EntityType<?> type) {
        BoatRenderState result = null;
        double best = .8 * .8;
        for (var state : states) {
            if (!(state instanceof BoatRenderState boat) || boat.entityType != type || Math.abs(boat.y - rider.y) > 1) continue;
            double x = boat.x - rider.x, z = boat.z - rider.z;
            double distance = x*x + z*z;
            if (distance < best) {
                best = distance;
                result = boat;
            }
        }
        return result;
    }

    void consume(SubmitNodeStorage storage) {
        consume(storage,null);
    }
    void consume(SubmitNodeStorage storage,Font font) {
        int instanceStart = data.position();
        storage.drainPhases(phase -> phase.sortInto((submit, ordered) -> {
            if (data.remaining() < QUAD || data.position() >= limit * QUAD) { reportLimit(); return; }
            if (submit instanceof ModelFeatureRenderer.Submit<?> model) {
                if (model.model() instanceof BannerFlagModel && model.uvMapping() instanceof TextureAtlasSprite
                        && !model.renderType().isOutline() && model.sheetedDecalPose()==null)
                    banners.computeIfAbsent(model.pose().pose(), key -> new ArrayList<>()).add(model);
                else model(model);
            }
            else if (font!=null && submit instanceof TextFeatureRenderer.Submit text
                    && text.content() instanceof TextFeatureRenderer.Content.Text)
                glyphs.add(text);
            else if (submit instanceof FlameFeatureRenderer.Submit flame) flame(flame);
            else if (submit instanceof LeashFeatureRenderer.Submit leash) leash(leash);
            else if (submit instanceof ItemFeatureRenderer.Submit item && item.outlineColor()==0) item(item);
            else if (submit instanceof BlockModelFeatureRenderer.Submit block) block(block);
            else if (submit instanceof MovingBlockFeatureRenderer.Submit moving && moving.outlineColor()==0) moving(moving);
            else if (submit instanceof QuadParticleFeatureRenderer.Submit particles) particles(particles);
            else if (submit instanceof CustomFeatureRenderer.Submit custom && !custom.renderType().isOutline()
                    && custom.renderType().primitiveTopology()==PrimitiveTopology.QUADS) {
                var type=custom.renderType();
                if(type==RenderTypes.endPortal() || type==RenderTypes.endGateway()) endPortal(custom);
                else if(type==RenderTypes.beaconBeam(BeaconRenderer.BEAM_LOCATION,false) ||
                        type==RenderTypes.beaconBeam(BeaconRenderer.BEAM_LOCATION,true)) {
                    boolean halo=type==RenderTypes.beaconBeam(BeaconRenderer.BEAM_LOCATION,true);
                    begin(texture(type),CUTOUT|(halo?BEAM_GLOW:BEAM_CORE),false);
                    custom.customGeometryRenderer().render(custom.pose(),this);
                }
                else {
                    begin(texture(type),CUTOUT,setup(type).vl$useOverlay());
                    custom.customGeometryRenderer().render(custom.pose(),this);
                }
            }
            data.position(data.position() / QUAD * QUAD);
            vertex = -1;
        }));
        for (var layers : eyeLayers.values()) layers.draw();
        eyeLayers.clear();
        for (var layers : banners.values()) banner(layers,instanceStart);
        banners.clear();
        if(!glyphs.lines.isEmpty() || !glyphs.labels.isEmpty()) glyphs.draw(font);
    }
    private void endPortal(CustomFeatureRenderer.Submit custom) {
        // Vanilla submits only positions. The star layer uses the regular
        // texture slot and the otherwise unused U stores the backing sky slot.
        int stars=texture(AbstractEndPortalRenderer.END_PORTAL_LOCATION);
        int sky=texture(AbstractEndPortalRenderer.END_SKY_LOCATION);
        int start=data.position();
        begin(stars,CUTOUT|END_PORTAL|(15<<EMISSION),false);
        custom.customGeometryRenderer().render(custom.pose(),this);
        for(int i=start;i<data.position();i+=STRIDE)data.putFloat(i+12,sky);
    }
    // Vanilla submits the unpainted cloth, dye and up to 16 patterns in separate
    // ordered phases. Trace just the dyed cloth so coplanar triangles never race.
    private void banner(List<ModelFeatureRenderer.Submit<?>> layers, int instanceStart) {
        int base=layers.size()>1 && ((TextureAtlasSprite)layers.getFirst().uvMapping()).contents().name()
                .equals(Sheets.BANNER_BASE.texture()) ? 1 : 0;
        var cloth=layers.get(base);
        int start=data.position();
        model(cloth);
        vertex=-1;
        int count=Math.min(16,layers.size()-base-1);
        if(count==0 || data.position()==start || texture(cloth.renderType())==WHITE) return;

        // Reserve vertex-sized UV transforms in the unused tail of the dynamic buffer.
        // The three BLASes have different origins, so store a relative vertex index.
        int end=data.limit()-Math.ceilDiv(count,4)*QUAD;
        if(end<data.position()) { reportLimit(); return; }
        var sprite=(TextureAtlasSprite)cloth.uvMapping();
        for(int i=0;i<count;i++) {
            var layer=layers.get(base+1+i);
            var pattern=(TextureAtlasSprite)layer.uvMapping();
            if(!sprite.atlasLocation().equals(pattern.atlasLocation())) return;
            float x=(pattern.getU1()-pattern.getU0())/(sprite.getU1()-sprite.getU0());
            float y=(pattern.getV1()-pattern.getV0())/(sprite.getV1()-sprite.getV0());
            int offset=end+i*STRIDE;
            data.putFloat(offset,x).putFloat(offset+4,y)
                    .putFloat(offset+8,pattern.getU0()-sprite.getU0()*x)
                    .putFloat(offset+12,pattern.getV0()-sprite.getV0()*y)
                    .putInt(offset+20,ARGB.toABGR(layer.tintedColor()));
        }
        data.limit(end);
        int reference=((end-instanceStart)/STRIDE<<5)|count;
        // Both triangles start on an even corner and have an odd second corner.
        // The tint is uniform, leaving the second color word free for the reference.
        for(int offset=start;offset<data.position();offset+=2*STRIDE) {
            data.putInt(offset+24,data.getInt(offset+24)|BANNER_LAYERS);
            data.putInt(offset+STRIDE+20,reference);
        }
    }
    private record Label(org.joml.Matrix4fc pose,float x,float y,net.minecraft.util.FormattedCharSequence text) {}
    private final class WorldGlyphs implements Font.GlyphVisitor {
        private final List<TextFeatureRenderer.Submit> lines=new ArrayList<>();
        private final Map<Label,TextFeatureRenderer.Submit> labels=new LinkedHashMap<>();
        private final Matrix4f transform=new Matrix4f();
        private int light;
        private boolean label;

        void add(TextFeatureRenderer.Submit submit) {
            if(submit.displayMode()==Font.DisplayMode.POLYGON_OFFSET) {
                lines.add(submit);
                return;
            }
            var line=(TextFeatureRenderer.Content.Text)submit.content();
            // Vanilla splits a name tag into NORMAL ink and a SEE_THROUGH
            // background. Both refer to the same visual-order sequence.
            var key=new Label(submit.pose(),line.x(),line.y(),line.string());
            labels.merge(key,submit,(a,b)->{
                var ink=a.displayMode()==Font.DisplayMode.NORMAL?a:b;
                var other=ink==a?b:a;
                var text=(TextFeatureRenderer.Content.Text)ink.content();
                int bg=((TextFeatureRenderer.Content.Text)other.content()).backgroundColor();
                if(bg==0 || text.backgroundColor()!=0)return ink;
                return new TextFeatureRenderer.Submit(ink.pose(),ink.displayMode(),ink.lightCoords(),
                        new TextFeatureRenderer.Content.Text(text.x(),text.y(),text.string(),text.dropShadow(),
                                text.color(),bg,text.outlineColor()));
            });
        }

        void draw(Font font) {
            lines.addAll(labels.values());
            labels.clear();
            // Draw all ink before spending up to eight more quads per glyph on outlines.
            for(int pass=0;pass<2;pass++) for(var submit:lines) {
                var line=(TextFeatureRenderer.Content.Text)submit.content();
                if(pass==1 && line.outlineColor()==0) continue;
                if(data.remaining()<QUAD) { reportLimit(); break; }
                transform.set(submit.pose());
                label=submit.displayMode()!=Font.DisplayMode.POLYGON_OFFSET;
                light=submit.lightCoords();
                if(pass==0) {
                    // Replace polygon offset with a fraction of a font pixel along
                    // local +Z, which points outwards on both sides of the sign.
                    if(line.outlineColor()!=0) transform.translate(0,0,.04f);
                    font.prepareText(line.string(),line.x(),line.y(),line.color(),line.dropShadow(),
                            false,line.backgroundColor()).visit(this);
                } else {
                    font.prepare8xTextOutline(line.string(),line.x(),line.y(),line.outlineColor()).visit(this);
                }
            }
            lines.clear();
            vertex=-1;
        }
        @Override public void acceptRenderable(TextRenderable glyph) {
            if(data.remaining()<QUAD) { reportLimit(); return; }
            int slot=texture(glyph.renderType(label?Font.DisplayMode.NORMAL:Font.DisplayMode.POLYGON_OFFSET));
            if(slot==WHITE) return;
            boolean gray=glyph.guiPipeline()==GuiPipeline.TEXT_GRAYSCALE;
            int format=label?(gray?LABEL_MASK:LABEL_COLOR):(gray?SIGN_MASK:SIGN_COLOR);
            // A level of 7 gives about unit linear radiance without adding a block light.
            begin(slot,CUTOUT|format|(!label && light==LightCoordsUtil.FULL_BRIGHT ? 7<<EMISSION : 0),false);
            glyph.render(transform,Dynamic.this,light,false);
        }
    }
    private void reportLimit() {
        if (!warned) {
            Config.LOG.warn("Reached the configured dynamic geometry or texture budget. Excess features are simplified.");
            warned = true;
        }
    }
    private int texture(Identifier id) {
        Integer known = slots.get(id);
        if (known != null) return known;
        if (slots.size() >= textureLimit) { reportLimit(); return WHITE; }
        var view = textures.getTexture(id).textureView();
        if (!(view instanceof VulkanGpuTextureView vk) || vk.isClosed() || (vk.texture().usage() & 16) != 0)
            return WHITE;
        int index = slots.size();
        views[index] = vk.vkImageView();
        sources[index] = vk;
        slots.put(id,index);
        return index;
    }
    private static Identifier textureId(RenderType type) {
        var binding=setup(type).vl$textures().get("Sampler0");
        return binding instanceof BindingAccess access ? access.vl$location() : null;
    }
    private int texture(RenderType type) {
        Integer value = typeSlots.get(type);
        if (value != null) return value;
        var id=textureId(type);
        int result=id==null ? WHITE : texture(id);
        typeSlots.put(type,result);
        return result;
    }
    private static RenderSetupAccess setup(RenderType type) {
        return (RenderSetupAccess)(Object)((RenderTypeAccess)type).vl$state();
    }
    private void begin(int texture, int flags, boolean overlay) {
        mode = flags | DYNAMIC | (hands ? HAND : 0) | (texture << TEXTURE);
        useOverlay = overlay;
    }
    private void flame(FlameFeatureRenderer.Submit s) {
        var state=s.entityRenderState();
        float w=state.boundingBoxWidth, h=state.boundingBoxHeight;
        if (!(w>0 && h>0 && Float.isFinite(w+h) && h/w<=limit)) return;
        if(!volumetricFire) {
            begin(0,CUTOUT|PARTICLE|(15<<EMISSION),false);
            ((FlameAccess)flames).vl$flame(s,this,sprites.get(ModelBakery.FIRE_0),sprites.get(ModelBakery.FIRE_1));
            return;
        }
        var p=s.pose().pose();
        float radius=w*.82f,halfHeight=h*.57f+w*.18f;
        volume(new FireVolume(p.m30(),p.m31()+halfHeight,p.m32(),radius,halfHeight,radius,
                DYNAMIC|PARTICLE|FLAME|15<<EMISSION));
    }
    private void volume(FireVolume fire) {
        if(data.position()+FireVolume.FACES*QUAD>limit*QUAD || data.remaining()<FireVolume.FACES*QUAD) {
            reportLimit();
            return;
        }
        fire.write(data);
    }
    private void leash(LeashFeatureRenderer.Submit s) {
        final int steps=24, dark=0xff594735, light=0xff7f664c;
        final float radius=.025f;
        var leash=s.leashState();
        var delta=leash.end.subtract(leash.start);
        if (!(delta.lengthSqr()>1e-10)) return;
        var transform=s.pose().translate((float)leash.offset.x,(float)leash.offset.y,(float)leash.offset.z);
        float x=(float)delta.x, y=(float)delta.y, z=(float)delta.z;
        float horizontal=(float)Math.hypot(x,z);
        boolean vertical=horizontal<1e-5f;
        begin(WHITE,0,false);
        // Expand vanilla's two crossing triangle strips into independent quads.
        // For vertical leads use two horizontal width axes instead of dividing by zero.
        for(int side=-1;side<=1;side+=2) {
            float dx=vertical ? radius : radius*z/horizontal;
            float dy=vertical ? 0 : radius*side;
            float dz=vertical ? radius*side : -radius*x/horizontal;
            float px=0,py=radius,pz=0;
            int color=side<0 ? dark : light;
            for(int step=1;step<=steps;step++) {
                float t=(float)step/steps;
                float rise=!leash.slack?t:y>0?t*t:t*(2-t);
                float qx=x*t,qy=radius+y*rise,qz=z*t;
                int next=color==dark ? light : dark;
                addVertex(transform,px-dx,py-dy,pz-dz).setColor(color);
                addVertex(transform,px+dx,py+dy,pz+dz).setColor(color);
                addVertex(transform,qx+dx,qy+dy,qz+dz).setColor(next);
                addVertex(transform,qx-dx,qy-dy,qz-dz).setColor(next);
                px=qx;py=qy;pz=qz;color=next;
            }
        }
    }
    // The ordered eye pass repeats the entire animated body at exactly the
    // same depth. Pair by render state, even if sorting delivers eyes first.
    private final class EyeLayers {
        ModelFeatureRenderer.Submit<?> body,eyes;
        int kind;

        void draw() {
            if(body!=null) texture(body.renderType()); // Reserve the body before the optional mask.
            int slot=eyes==null ? WHITE : texture(eyes.renderType());
            if(body==null && slot==WHITE) return;
            // Invisible mobs can submit just their alpha-tested eyes.
            ModelFeatureRenderer.Submit<?> model=body!=null ? body : eyes;
            drawModel(model,slot==WHITE ? 0 : kind|(slot<<EYE_SLOT));
            vertex=-1;
        }
    }
    private void model(ModelFeatureRenderer.Submit<?> s) {
        if (s.renderType().isOutline() || s.sheetedDecalPose()!=null) return;
        if(!hands && s.state() instanceof EntityRenderState state && s.uvMapping()==null) {
            var id=textureId(s.renderType());
            if(id!=null && id.getNamespace().equals("minecraft")) switch(id.getPath()) {
                case "textures/entity/allay/allay.png" -> {
                    drawModel(s,ALLAY_EYES);
                    return;
                }
                case "textures/entity/enderman/enderman.png", "textures/entity/spider/spider.png",
                     "textures/entity/spider/cave_spider.png", "textures/entity/enderdragon/dragon.png" -> {
                    eyeLayers.computeIfAbsent(state,key -> new EyeLayers()).body=s;
                    return;
                }
                case "textures/entity/enderman/enderman_eyes.png", "textures/entity/spider/spider_eyes.png",
                     "textures/entity/enderdragon/dragon_eyes.png" -> {
                    var layers=eyeLayers.computeIfAbsent(state,key -> new EyeLayers());
                    layers.eyes=s;
                    layers.kind=id.getPath().endsWith("/dragon_eyes.png") ? DRAGON_EYES : EYE_LAYER;
                    return;
                }
            }
        }
        drawModel(s,0);
    }
    private <S> void drawModel(ModelFeatureRenderer.Submit<S> s,int eyes) {
        boolean patch=s.renderType()==RenderTypes.waterMask();
        int start=data.position();
        boolean body=!hands && (s.state() instanceof LivingEntityRenderState || s.state() instanceof BoatRenderState);
        int flags=CUTOUT | (body?WATER_BODY:0);
        if(!patch && riddenBoat!=null && s.state()==riddenBoat)flags|=RIDDEN_BOAT;
        if(!hands && !patch && s.state() instanceof EntityRenderState entity) {
            // Burning entities keep a small diffuse floor below the flames.
            int level=entity.displayFireAnimation ? 3 : 0;
            // GlowSquidRenderer encodes the hurt fade in block light. Map full
            // brightness to 8/15 emission to preserve the teal skin and markings.
            if(entity.entityType!=null && entity.entityType==EntityTypes.GLOW_SQUID)
                level=Math.max(level,(LightCoordsUtil.block(s.lightCoords())*8+7)/15);
            flags|=level<<EMISSION;
        }
        int slot=patch?WHITE:texture(s.renderType());
        begin(slot,flags,setup(s.renderType()).vl$useOverlay());
        pose.last().set(s.pose());
        s.model().setupAnim(s.state());
        var consumer = s.uvMapping() == null ? this : s.uvMapping().wrap(this);
        s.model().renderToBuffer(pose,consumer,s.lightCoords(),s.overlayCoords(),s.tintedColor());
        if(eyes!=0 && slot!=WHITE) {
            for(int i=start+STRIDE+24;i<data.position();i+=2*STRIDE)
                data.putInt(i,data.getInt(i)|eyes);
        }
        if(patch){
            if(!hands)boats.add(data,start,s.pose().pose());
            data.position(start);
            vertex=-1;
        }
    }
    private void item(ItemFeatureRenderer.Submit s) {
        int start=data.position();
        instance.setOverlayCoords(s.overlayCoords());
        heldItem=hands && s.displayContext().firstPerson() ? held.get(s.displayContext().leftHand()) : null;
        for (var quad:s.quads()) baked(quad,s.pose(),s.tintLayers(),-1);
        if(heldItem!=null) heldItem.locate(data,start);
        heldItem=null;
    }
    private void moving(MovingBlockFeatureRenderer.Submit s) {
        var mc = Minecraft.getInstance();
        var state = s.movingBlockRenderState();
        var block = state.blockState;
        var renderer = new ModelBlockRenderer(false,false,mc.getBlockColors());
        var pose = new PoseStack();
        pose.mulPose(s.pose());
        renderer.tesselateBlock((x,y,z,q,inst) -> {
            pose.pushPose();
            pose.translate(x,y,z);
            begin(0,CUTOUT,false);
            inst.setBrightness((short)255);
            putBakedQuad(pose.last(),q,inst);
            pose.popPose();
        }, 0,0,0,state,state.blockPos,block,mc.getModelManager().getBlockStateModelSet().get(block),
        block.getSeed(state.randomSeedPos));
    }
    private void block(BlockModelFeatureRenderer.Submit s) {
        if (s.renderType().isOutline() || s.sheetedDecalPose()!=null) return;
        instance.setOverlayCoords(setup(s.renderType()).vl$useOverlay() ? s.overlayCoords() : OverlayTexture.NO_OVERLAY);
        for (var part:s.modelParts()) {
            for (var side:SIDES) for (var q:part.getQuads(side)) baked(q,s.pose(),s.tintLayers(),s.tintColor());
            for (var q:part.getQuads(null)) baked(q,s.pose(),s.tintLayers(),s.tintColor());
        }
    }
    private void baked(BakedQuad quad, PoseStack.Pose p, int[] colors, int tint) {
        var m = quad.materialInfo();
        int i = m==null ? -1 : m.tintIndex();
        int flags=material(CUTOUT|DYNAMIC,quad,BlockSpriteIndex.current())&~(GRASS_BASE|GRASS_OVERLAY);
        if(heldItem!=null && !heldItem.name.isEmpty() && !heldItem.name.equals("beacon"))
            flags=(flags&~(15<<EMISSION)) | (heldItem.level<<EMISSION) | heldItem.glass;
        begin(m==null || m.sprite()==null ? 0 : texture(m.sprite().atlasLocation()),flags,true);
        instance.setColor(i >= 0 && i < colors.length ? ARGB.multiply(tint,colors[i]) : tint);
        putBakedQuad(p,quad,instance);
        // Both faces of a generated item share a single tilted flame.
        if(volumetricFire && (flags&FIRE_KIND)==TORCH && quad.direction()==Direction.SOUTH && m!=null && m.sprite()!=null) {
            var sprite=m.sprite();
            long a=quad.packedUV(0),c=quad.packedUV(2);
            if(Math.abs(UVPair.unpackU(a)-UVPair.unpackU(c))>.9f*(sprite.getU1()-sprite.getU0()) &&
               Math.abs(UVPair.unpackV(a)-UVPair.unpackV(c))>.9f*(sprite.getV1()-sprite.getV0())) {
                var center=p.pose().transformPosition(.5f,.625f,.5f,new org.joml.Vector3f());
                var axis=p.pose().transformDirection(0,.155f,0,new org.joml.Vector3f());
                center.fma(.93f,axis);
                if(axis.lengthSquared()>1e-10f)
                    volume(new FireVolume(center.x,center.y,center.z,axis.x,axis.y,axis.z,
                            (flags&~FIRE_KIND)|ITEM_TORCH|DYNAMIC|(hands?HAND:0)));
            }
        }
    }
    private void particles(QuadParticleFeatureRenderer.Submit s) {
        for (var layer:s.particles().layers()) if (layer.translucent() == s.translucent()) {
            begin(texture(layer.textureAtlasLocation()), CUTOUT | PARTICLE,false);
            s.particles().buildLayer(layer,this);
        }
    }

    @Override public VertexConsumer addVertex(float x,float y,float z) {
        if (data.remaining() < STRIDE) { vertex=-1; reportLimit(); return this; }
        vertex = data.position();
        data.putFloat(x).putFloat(y).putFloat(z).putFloat(0).putFloat(0).putInt(-1).putInt(mode);
        return this;
    }
    @Override public VertexConsumer setColor(int color) {
        if (vertex>=0) data.putInt(vertex+20,ARGB.toABGR(color)); return this;
    }
    @Override public VertexConsumer setColor(int r,int g,int b,int a) {
        if (vertex>=0) data.putInt(vertex+20,(r&255)|((g&255)<<8)|((b&255)<<16)|(a<<24)); return this;
    }
    @Override public VertexConsumer setUv(float u,float v) {
        if (vertex>=0) data.putFloat(vertex+12,u).putFloat(vertex+16,v); return this;
    }
    @Override public VertexConsumer setUv1(int u,int v) {
        if (vertex>=0 && useOverlay) {
            // OverlayTexture's lower eight rows are solid red, independent of white progress.
            int effect = v<8 ? RED_OVERLAY : Math.clamp(u,0,15)<<OVERLAY;
            if (effect!=0) data.putInt(vertex+24,mode|effect);
        }
        return this;
    }
    @Override public VertexConsumer setUv2(int u,int v) { return this; }
    @Override public VertexConsumer setLight(int light) {
        if(vertex>=0 && (mode&PARTICLE)!=0) {
            int flags=particleMaterial(light,volumetricFire,enhancedLava);
            if(flags!=0) data.putInt(vertex+24,mode|flags);
        }
        return this;
    }
    @Override public VertexConsumer setUv3(float u,float v) { return this; }
    @Override public VertexConsumer setNormal(float x,float y,float z) { return this; }
    @Override public VertexConsumer setLineWidth(float width) { return this; }
}
