package dev.voxlumen;

import java.io.*;
import java.nio.*;
import java.util.*;
import javax.imageio.ImageIO;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.joml.Vector3f;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import static org.lwjgl.vulkan.VK12.*;
import static dev.voxlumen.Geometry.*;

/** Local-only probes for grass layers and for a cube lamp casting onto a test wall. */
final class TerrainProbe {
    private static final int W=384,H=216;
    private static final int[][] FACE={
        {0,4,6,2},{5,1,3,7},{0,1,5,4},{6,7,3,2},{1,0,2,3},{4,5,7,6}
    };
    private static final int DRY=0xff55cce0, GREEN=0xff4bd742;
    private static final int[] alpha=new int[256];
    private static void require(boolean ok,String detail) {
        if(!ok) throw new AssertionError(detail);
    }
    private static int position(int x,int y,int z) {
        return (7+x*15)|((7+y*15)<<8)|((7+z*15)<<16);
    }
    private static Layer layer(int[] sides,int[] blocks,int[] colors,String name,int order,int flags) {
        boolean overlay=name.endsWith("_overlay");
        var atlas=new BlockSpriteIndex();
        float u0=overlay?.5f:0;
        atlas.add(u0,0,u0+.5f,1,name);
        int count=sides.length;
        var data=ByteBuffer.allocate(count*(32+128)).order(ByteOrder.nativeOrder());
        for(int i=0;i<count;i++) {
            int face=sides[i];
            data.putInt(i*32,blocks[i]).putInt(i*32+4,Integer.rotateLeft(colors[i],8)).putInt(i*32+20,i);
            for(int k=0;k<4;k++) {
                int corner=(order>>>(2*k))&3;
                int code=FACE[face][corner];
                int start=count*32+i*128+k*32;
                data.putFloat(start,code&1).putFloat(start+4,(code>>>1)&1).putFloat(start+8,(code>>>2)&1);
                data.putFloat(start+12,u0+((corner==1||corner==2)?.5f:0));
                data.putFloat(start+16,corner<2?1:0).putInt(start+20,-1);
            }
        }
        return Geometry.decode(data,count,32,128,flags,List.of(),atlas);
    }
    static Terrain grass(int face,int order) {
        int a=position(0,0,0), b=position(1,0,0);
        int[] dirs={face,face};
        Layer grass=layer(dirs,new int[]{a,b},new int[]{-1,-1},"block/grass_block_side",IDENTITY,0);
        Layer mask=layer(dirs,new int[]{b,a},new int[]{GREEN,DRY},"block/grass_block_side_overlay",order,CUTOUT);
        return new Terrain(grass,mask,null);
    }
    private static ModelQuads vanilla(Layer layer) {
        var packed=(PackedQuads)layer;
        var models=new BakedQuad[packed.materials().length];
        for(int i=0;i<models.length;i++) {
            var pos=new Vector3f[4];
            long[] uv=new long[4];
            for(int k=0;k<4;k++) {
                pos[k]=new Vector3f(packed.coordinate(i,k,0),packed.coordinate(i,k,1),packed.coordinate(i,k,2));
                int word=(4*i+k)*6;
                uv[k]=UVPair.pack(Float.intBitsToFloat(packed.corners()[word+3]),Float.intBitsToFloat(packed.corners()[word+4]));
            }
            models[i]=new BakedQuad(pos[0],pos[1],pos[2],pos[3],uv[0],uv[1],uv[2],uv[3],null,null);
        }
        return new ModelQuads(packed.faces().clone(),models,packed.materials(),packed.skylight(),packed.shade());
    }
    static void checkCpu() {
        checkReplacement();
        checkIceBoundaries();
        checkGlassStack();
        checkFlames();
        checkLeafCulling();
        checkEmission();
        checkOpaqueOwners();
        checkCutoutPairs();
        var fluid=vanilla(lamp("block/water_still")).models()[0];
        var atlas=new BlockSpriteIndex();
        atlas.add(0,0,.5f,1,"block/water_still");
        require(material(GLASS,fluid,atlas)==(GLASS|WATER),"Missing vanilla fluid MaterialInfo");
        require(material(GLASS,fluid,new BlockSpriteIndex())==GLASS,"Missing atlas entry");
        for(String id:List.of("block/lava_still","block/lava_flow")) {
            var lava=new BlockSpriteIndex();
            lava.add(0,0,.5f,1,id);
            int flags=material(GLASS,fluid,lava);
            require(flags==(LAVA|15<<EMISSION) && flags==lamp(id).materials()[0],"Lava atlas "+id);
            require(instanceMaterial(flags,position(3,2,1)|0x8f000000)==(flags|0x123<<12),"Lava owner");
        }
        require((material(0,"item/lava_bucket",0)&LAVA)==0,"Lava bucket is an item");
        var buried=new BlockLights.Emitter("lava",15,false);
        require(buried.finish(0)==null,"Buried lava displaced an exposed light");
        buried.include(lamp("block/lava_still"),0);
        require(buried.finish(0)!=null,"Exposed lava stopped lighting the wall");
        require(new BlockLights.Emitter("light",15,false).finish(0)!=null,"Invisible light lost with buried lava");
        var surface=layer(new int[]{3,2,5},new int[]{position(5,2,6),position(5,2,6),position(5,2,6)},
                new int[]{-1,-1,-1},"block/water_still",IDENTITY,GLASS);
        for(var variant:List.of(surface,vanilla(surface))){
            var tile=WaterMap.Tile.read(variant);
            require(tile!=null && Arrays.equals(tile.tops(),new float[]{5.5f,3,6.5f}),"Isolate liquid tops");
        }
        require((Geometry.material(GLASS,"block/water_overlay",0)&WATER)!=0,"Water overlay");
        checkIce();
        for (int side:new int[]{0,1,4,5}) for(int order:new int[]{IDENTITY,0x39,0x4e,0x93,0x1b,0xb1}) {
            Terrain terrain=grass(side,order);
            require(terrain.opaque()==2 && terrain.quads()==2 && terrain.storageBytes()==4*QUAD,"Paired primitive count");
            int origin=16;
            ByteBuffer b=ByteBuffer.allocate(origin+4*QUAD).order(ByteOrder.nativeOrder()).position(origin);
            terrain.write(b);
            require(b.position()==b.capacity(),"Upload end");
            var plain=new Terrain(vanilla(terrain.solid()),vanilla(terrain.cutout()),null);
            var reference=ByteBuffer.allocate(plain.storageBytes()).order(ByteOrder.nativeOrder());
            plain.write(reference);
            require(plain.quads()==2 && reference.flip().equals(b.duplicate().flip().position(origin)),
                    "Vanilla and Indigo should produce identical GPU vertices");
            for(int q=0;q<2;q++) for(int v=0;v<4;v++) {
                int i=origin+q*QUAD+v*STRIDE;
                int meta=b.getInt(i+24);
                int j=origin+(meta>>>8)*QUAD+v*STRIDE;
                require((meta&0xc0)==0xc0 && b.getInt(i+20)==-1,"Do not tint dirt");
                require(b.getInt(j+20)==(q==0?DRY:GREEN),"Tint must belong to the same block");
                for(int off=0;off<12;off+=4)require(b.getFloat(i+off)==b.getFloat(j+off),"Corner order");
                require(b.getFloat(j+12)==b.getFloat(i+12)+.5f && b.getFloat(j+16)==b.getFloat(i+16),"UV alignment");
            }
        }
        var single=grass(5,IDENTITY);
        require(new Terrain(single.solid(),null,null).quads()==2,"Bare side");
        require(new Terrain(single.solid(),grass(0,IDENTITY).cutout(),null).quads()==4,"Unrelated faces");
        require(material(0,"block/grass_block_snow",0)==0,"Snow must not be tinted");
        var mixed=new Terrain(null,join(single.cutout(),single.solid()),null);
        require(mixed.quads()==2 && mixed.opaque()==0,"Mask-first ordering");
        var dst=ByteBuffer.allocate(mixed.storageBytes()).order(ByteOrder.nativeOrder());
        mixed.write(dst);
        require((dst.getInt(24)>>>8)==2 && (dst.getInt(QUAD+24)>>>8)==3,"Remapped base indices");
        for (String id:List.of("block/glowstone","block/sea_lantern","block/ochre_froglight_top","block/ochre_froglight_side")) {
            var lit=lamp(id);
            require(bindLamp(lit,id).mask()==63,"Six linked faces for "+id);
        }
        var covered=layer(new int[]{1,3,4},new int[]{position(0,0,0),position(0,0,0),position(0,0,0)},
                new int[]{-1,-1,-1},"block/glowstone",IDENTITY,0);
        require(bindLamp(covered,"glowstone").mask()==26,"Hidden faces are not lights");
        System.out.println("  Terrain PASS: vanilla + Indigo, 4 sides, reordered corners, biome tints, snow and exposed lamp faces");
    }
    private static void checkCutoutPairs() {
        int a=position(1,2,3),b=position(2,2,3);
        var cards=(PackedQuads)layer(new int[]{0,0,0,0,1},new int[]{a,b,a,b,a},
                new int[]{-1,-1,-1,-1,-1},"block/poppy",IDENTITY,CUTOUT);
        // Reuse the first model in a block with two same-facing copies, and
        // rotate the starting vertex of its reversed partner in the first block.
        cards.faces()[5]=cards.faces()[11]=0;
        for(int k=0;k<4;k++)for(int axis=0;axis<3;axis++)
            cards.corners()[(8+k)*6+axis]=cards.corners()[((1-k)&3)*6+axis];
        var out=ByteBuffer.allocate(cards.count()*QUAD).order(ByteOrder.nativeOrder());
        for(var mesh:List.<Layer>of(cards,vanilla(cards))) {
            BlockLights.bind(null,mesh);
            mesh.write(out.clear());
            for(int i=0;i<mesh.count();i++)for(int k=0;k<4;k++) {
                int material=out.getInt(i*QUAD+k*STRIDE+24);
                require(material==(CUTOUT|HERB|((i==0 || i==2)?FRONT_ONLY:0)),"Cutout face pairing "+i);
            }
        }
    }
    private static void checkOpaqueOwners() {
        require(ownerBit(4095)==1<<27 && ownerBit(3)==ownerBit(4095) && ownerBit(21)==1<<31,
                "Opaque owner hash or sign bit");
        int[] cells={position(15,15,15),position(5,1,0),position(0,0,0)};
        var emitters=new BlockLights.Emitter[4096];
        emitters[4095]=new BlockLights.Emitter("lava",15,false);
        emitters[21]=new BlockLights.Emitter("lava",15,false);
        var lava=layer(new int[]{3,3,3},cells,new int[]{-1,-1,-1},"block/lava_still",IDENTITY,0);
        BlockLights.bind(emitters,lava);
        var lamps=List.of(emitters[4095].finish(4095),emitters[21].finish(21));
        for(var variant:List.of(lava,vanilla(lava))) {
            var terrain=new Terrain(variant,null,null,lamps);
            require(terrain.opaqueOwners()==(ownerBit(4095)|ownerBit(21)),"Lava owner or unlit sibling");
            require(new Terrain(null,variant,null,lamps).opaqueOwners()==0,"Nonopaque surface marked as solid");
        }
        var fire=layer(new int[]{5},new int[]{cells[0]},new int[]{-1},"block/fire_0",IDENTITY,0);
        BlockLights.bind(emitters,fire);
        var flames=new Terrain(fire,null,null,lamps);
        require(flames.forFire(false).opaqueOwners()==ownerBit(4095) && flames.opaqueOwners()==0,
                "Fire volume retained a retired solid owner");
    }
    private static void checkLeafCulling() {
        int a=position(2,3,4),b=position(3,3,4),c=position(4,3,4);
        var leaves=new LeafFaces();
        leaves.add(2,3,4);
        leaves.add(3,3,4);
        // The two leaves, a neighboring non-leaf and a partial decoration use the same custom sprite.
        var canopy=(PackedQuads)layer(new int[]{0,1,0,1,0,1,1},new int[]{a,a,b,b,c,a,a+1},
                new int[]{GREEN,GREEN,DRY,DRY,-1,-1,-1},"block/custom",IDENTITY,CUTOUT);
        canopy.corners()[5*24]=Float.floatToIntBits(.75f);
        int[] sky={0x11223344,0x22334455,0x33445566,0x44556677,0x55667788,0x66778899,0x778899aa};
        canopy=new PackedQuads(canopy.faces(),canopy.corners(),canopy.materials(),sky);
        BlockLights.bind(null,canopy);
        var water=layer(new int[]{1},new int[]{a},new int[]{-1},"block/water_still",IDENTITY,GLASS);
        var flame=lamp("block/fire_0");
        for(var layer:List.of(canopy,vanilla(canopy))) {
            var full=new Terrain(flame,layer,water);
            var culled=leaves.cull(full);
            require(culled.cutout().count()==5 && full.cutout().count()==7 &&
                    culled.translucent()==water && culled.fires().size()==1 &&
                    culled.forFire(false).quads()==full.forFire(false).quads()-2,"Leaf, fire or water layout");
            var bytes=ByteBuffer.allocate(culled.storageBytes()).order(ByteOrder.nativeOrder());
            culled.write(bytes);
            require(bytes.position()==bytes.capacity(),"Incorrect culled upload capacity");
            var expected=ByteBuffer.allocate(5*QUAD).order(ByteOrder.nativeOrder());
            for(int face:new int[]{0,3,4,5,6})layer.writeQuad(expected,face,IDENTITY);
            require(expected.flip().equals(bytes.flip().limit(5*QUAD)),"Leaf culling changed visible UVs, skylight, tints or order");
        }
        int[][] offsets={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
        for(int side=0;side<6;side++) {
            int[] d=offsets[side];
            int x=d[0]>0?15:0,y=d[1]>0?15:0,z=d[2]>0?15:0;
            var border=new LeafFaces();
            border.add(x,y,z);
            var face=layer(new int[]{side},new int[]{position(x,y,z)},new int[]{GREEN},"block/custom",IDENTITY,0);
            var mesh=new Terrain(face,null,null);
            require(border.cull(mesh)==mesh,"Outer leaf face removed "+side);
            border.add(x+d[0],y+d[1],z+d[2]);
            var empty=border.cull(mesh);
            require(empty.quads()==0 && empty.storageBytes()==0 && empty.opaque()==0,"Section border leaf "+side);
        }
    }
    private static void checkReplacement() {
        record Mesh(Terrain terrain) implements SectionLink {
            public Terrain vl$terrain(boolean leafCulling) { return terrain; }
        }
        var config=Config.defaults();
        var mesh=new Mesh(grass(5,IDENTITY));
        require(Scene.replacement(mesh,45,45,config)==mesh.terrain(),"Same-node rebuild dropped before upload");
        require(Scene.replacement(mesh,45,46,config)==null,"Reused terrain after section relocation");
        require(Scene.replacement(new Mesh(new Terrain(null,null,null)),45,45,config)==null,
                "Stale terrain after clearing a section");
        require(Scene.replacement(null,45,45,config)==null,"Stale terrain after unloading a section");
        var original=mesh.terrain();
        var copy=grass(5,IDENTITY);
        require(original.sameRendering(copy),"Equivalent Indigo rebuild lost its geometry");
        var baked=new Terrain(vanilla(original.solid()),null,null);
        require(baked.sameRendering(new Terrain(vanilla(copy.solid()),null,null)),"Equivalent vanilla rebuild");
        require(!baked.sameRendering(new Terrain(vanilla(grass(4,IDENTITY).solid()),null,null)),"Changed vanilla positions");
        var packed=(PackedQuads)copy.solid();
        packed.corners()[3]^=1;
        require(!original.sameRendering(copy),"Changed atlas UV ignored");
        packed.corners()[3]^=1;
        packed.faces()[1]^=1;
        require(!original.sameRendering(copy),"Changed face tint ignored");
        packed.faces()[1]^=1;
        var relit=new PackedQuads(packed.faces(),packed.corners(),packed.materials(),new int[]{0xf0f0f0f0,0});
        require(!original.sameRendering(new Terrain(relit,copy.cutout(),null)),"Changed corner sky light ignored");
        var cave=new PackedQuads(packed.faces(),packed.corners(),packed.materials(),null,new short[]{(short)0xf951,0});
        require(!original.sameRendering(new Terrain(cave,copy.cutout(),null)),"Changed corner occlusion ignored");
        for(var layer:List.of(cave,vanilla(cave))) {
            var buffer=ByteBuffer.allocate(QUAD).order(ByteOrder.nativeOrder());
            layer.writeQuad(buffer,0,0x1b);
            for(int k=0;k<4;k++)
                require((buffer.getInt(k*STRIDE+24)>>>20&15)==(0x159f>>>(4*k)&15),"Rotated corner occlusion");
        }
        var lamp=new Light(0,1,2,1,1,1,1,0);
        require(!original.sameRendering(new Terrain(copy.solid(),copy.cutout(),null,List.of(lamp))),"Changed emitter ignored");
        var lip=new JoinedLayer(packed,new float[12],new int[]{-1});
        var shifted=new JoinedLayer(packed,new float[12],new int[]{-1});
        var seam=new Terrain(null,null,lip);
        require(seam.sameRendering(new Terrain(null,null,shifted)),"Equivalent water seam");
        shifted.quads()[1]=.5f;
        require(!seam.sameRendering(new Terrain(null,null,shifted)),"Changed water seam ignored");
    }
    private static void checkEmission() {
        for(String id:List.of("beacon","glass","obsidian")) {
            var mesh=lamp("block/"+id);
            var sources=new BlockLights.Emitter[4096];
            sources[BlockLights.cell(mesh.faces()[0])]=new BlockLights.Emitter("beacon",15,false);
            BlockLights.bind(sources,mesh);
            int flags=instanceMaterial(mesh.materials()[0],mesh.faces()[0]);
            require(((flags>>EMISSION)&15)==(id.equals("beacon")?15:0),"Beacon emission on "+id);
            require(((flags&GLASS)!=0)==id.equals("glass"),"Beacon glass on "+id);
        }
        for(String id:List.of("diamond","emerald","lapis","gold","redstone","nether_gold"))
            for(String prefix:id.equals("nether_gold")?List.of(""):List.of("","deepslate_")) {
                var ore=lamp("block/"+prefix+id+"_ore");
                BlockLights.bind(null,ore);
                for(var layer:List.of(ore,vanilla(ore))) {
                    int flags=layer.materials()[0];
                    require(instanceMaterial(flags,layer.faces()[0])==GLOW,"Lost vein tag or false cube light: "+id);
                    int lit=instanceMaterial(flags,position(4,2,6)|0x89000000);
                    require(lit==(GLOW|9<<8|0x624<<12) && cornerMaterial(lit,-1,0)==lit,"Activated ore owner");
                    require(cornerMaterial(flags,0xf01f1e1d,3)==(GLOW|240<<12),"Ore skylight");
                }
            }
        for(String name:List.of("stone","coal_ore","deepslate_coal_ore","diamond_block","nether_quartz_ore")) {
            int flags=material(0,"block/"+name,0);
            // Integrated finishes share the compressed high tag bits with
            // legacy effects. The FINISH marker is decoded before lighting.
            require((flags&FINISH)!=0 || (flags&GLOW)==0,"False mineral glow: "+name);
        }
        int bright=0xf000f0;
        for(boolean enabled:new boolean[]{true,false}) {
            require(particleMaterial(bright,enabled,enabled)==0,"Ambient light is not emission");
            require(particleMaterial(particleLight(bright,"glow"),enabled,enabled)==(GLOW|15<<EMISSION),
                    "Glow depends on fire or lava");
            require(particleMaterial(particleLight(bright,"smoke"),enabled,enabled)==(enabled?SMOKE:0),
                    "Smoke cannot emit");
            require(particleMaterial(particleLight(bright,"lava"),enabled,enabled)==
                    ((enabled?SPARK:GLOW)|15<<EMISSION),"Lava particle fallback");
        }
    }
    private static void checkFlames() {
        for(String id:List.of("fire_0","fire_1","campfire_fire","soul_fire_0","soul_fire_1","soul_campfire_fire")) {
            int flags=material(CUTOUT,"block/"+id,0);
            require((flags&FIRE_KIND)==FLAME && ((flags&SOUL)!=0)==id.startsWith("soul"),id);
        }
        for(String id:List.of("fire_coral","firefly_bush","redstone_torch","redstone_torch_off",
                "torchflower","candle","sea_lantern","jack_o_lantern","lava_cauldron"))
            require((material(CUTOUT,"block/"+id,0)&FIRE_KIND)==0,"False flame "+id);
        var shell=lamp("block/soul_fire_1");
        var log=lamp("block/campfire_log");
        var lit=join(shell,log);
        for(var variant:List.of(lit,vanilla(lit))) {
            var terrain=new Terrain(null,variant,null);
            var original=terrain.forFire(false);
            require(original.cutout()==variant && original.fires().isEmpty() && terrain.forFire(true)==terrain,
                    "Original fire sheets lost during toggle");
            var raw=ByteBuffer.allocate(original.storageBytes()).order(ByteOrder.nativeOrder());
            var reference=ByteBuffer.allocate(raw.capacity()).order(ByteOrder.nativeOrder());
            original.write(raw);
            variant.write(reference);
            require(raw.flip().equals(reference.flip()),"Fire off must retain the original UVs and triangles");
            require(terrain.cutout().count()==6 && terrain.fires().size()==1 && terrain.quads()==12,
                    "All flame planes must be replaced, leaving the six log faces");
            var fire=terrain.fires().getFirst();
            require(fire.rx()==.5f && fire.ry()==.5f && fire.rz()==.5f && (fire.flags()&SOUL)!=0,
                    "Wrong soul fire volume");
            var dst=ByteBuffer.allocate(terrain.storageBytes()).order(ByteOrder.nativeOrder());
            terrain.write(dst);
            for(int k=0;k<6;k++) {
                require((dst.getInt(k*QUAD+24)&FIRE_KIND)==LOG,"Lost log");
                int i=(k+6)*QUAD;
                require((dst.getInt(i+24)&FIRE_VOLUME)!=0 && dst.getFloat(i+12)==.5f &&
                        dst.getFloat(i+STRIDE+20)==.5f,"Missing volume metadata");
            }
        }
        var grass=grass(5,IDENTITY);
        for(String id:List.of("torch","soul_torch","copper_torch","red_candle_lit")) {
            int p=position(4,2,6);
            var cap=(PackedQuads)layer(new int[]{3,2,3},new int[]{p,p,position(3,2,6)},
                    new int[]{-1,-1,-1},"block/"+id,IDENTITY,CUTOUT);
            for(int i=0;i<12;i++)for(int j=0;j<3;j++) {
                int k=i*6+j;
                float d=Float.intBitsToFloat(cap.corners()[k])*.125f;
                cap.corners()[k]=Float.floatToIntBits(d+(j==1?.5f:.4375f));
            }
            var sources=new BlockLights.Emitter[4096];
            sources[0x624]=new BlockLights.Emitter(id,10,false);
            BlockLights.bind(sources,cap);
            var combined=join(cap,grass.cutout());
            for(var variant:List.of(combined,vanilla(combined))) {
                var terrain=new Terrain(grass.solid(),variant,null);
                require(terrain.forFire(false).quads()==5 && terrain.forFire(false).fires().isEmpty() &&
                        terrain.forFire(false).opaque()==2,"Remove flames without losing the torch or grass");
                require(terrain.forFire(false).fireBounds()==terrain.fires(),"Lost vanilla torch projection "+id);
                require(terrain.fires().size()==1 && terrain.opaque()==2 && terrain.quads()==11,"Lit caps "+id);
                var wick=terrain.fires().getFirst();
                require(wick.x()==4.5f && wick.z()==6.5f && (wick.flags()&FIRE_KIND)==WICK &&
                        (wick.flags()>>>8&65535)==0x624a && ((wick.flags()&SOUL)!=0)==id.startsWith("soul") &&
                        ((wick.flags()&COPPER)!=0)==id.startsWith("copper"),"Wick flags "+id);
                var dst=ByteBuffer.allocate(terrain.storageBytes()).order(ByteOrder.nativeOrder());
                terrain.write(dst);
                require(dst.position()==13*QUAD && dst.getInt(24)>>>8==11 && dst.getInt(QUAD+24)>>>8==12 &&
                        dst.getInt(5*QUAD+24)==(wick.flags()|FIRE_VOLUME) &&
                        dst.getInt(10*QUAD+24)==(wick.flags()|FIRE_VOLUME),"Wick/grass layout");
            }
        }
        int light=0xf00090;
        require(particleLight(light,"soul_fire_flame")== (light|PARTICLE_TAG|WICK|SOUL),"Soul particle");
        require(particleLight(light,"lava")== (light|PARTICLE_TAG|SPARK),"Lava particle");
        require(particleLight(light,"smoke")== (light|PARTICLE_TAG|SMOKE),"Smoke tag");
        require(particleLight(light,"generic_7")==light && particleLight(light|256,"smoke")== (light|256),
                "Other particles or occupied light bits");
    }
    // Encode both faces of each block separately. The stack starts at
    // local Z=14, so the second pair of neighbors straddles a section seam.
    static int[] glassStack(boolean vanilla,String... ids) {
        var out=ByteBuffer.allocate(2*QUAD).order(ByteOrder.nativeOrder());
        int[] result=new int[2*ids.length];
        for(int i=0;i<ids.length;i++) {
            int local=(14+i)&15,base=i-local,p=position(2,3,local);
            var l=layer(new int[]{4,5},new int[]{p,p},new int[]{-1,-1},
                    "block/"+ids[i],IDENTITY,ids[i].equals("glass")?CUTOUT:GLASS);
            if(vanilla)l=vanilla(l);
            BlockLights.bind(null,l);
            WaterBoundary.bind(l,(x,y,z)->x==2 && y==3 && z+base>=0 && z+base<ids.length
                    ? WaterBoundary.glassCell(ids[z+base]) : 0).write(out.clear());
            for(int q=0;q<2;q++) {
                int material=out.getInt(q*QUAD+24);
                for(int k=1;k<4;k++)require(out.getInt(q*QUAD+k*STRIDE+24)==material,"Mismatched filter vertices");
                result[2*i+q]=material;
            }
        }
        return result;
    }
    private static void checkGlassStack() {
        String clear="glass",red="red_stained_glass",blue="blue_stained_glass",dark="tinted_glass";
        int edge=GLASS|FULL_GLASS,hidden=GLASS|SEALED,join=GLASS|GLASS_JOIN;
        int r=15<<GLASS_COLOR,b=12<<GLASS_COLOR,t=17<<GLASS_COLOR;
        for(boolean vanilla:new boolean[]{false,true}) {
            require(Arrays.equals(glassStack(vanilla,clear,red,clear),
                    new int[]{edge,join|r,hidden,hidden,join|r,edge}),"Lost inner red pane");
            require(Arrays.equals(glassStack(vanilla,clear,dark,clear),
                    new int[]{edge,join|t,hidden,hidden,join|t,edge}),"Lost inner tinted glass");
            require(Arrays.equals(glassStack(vanilla,red,red,red),
                    new int[]{edge|r,hidden,hidden,hidden,hidden,edge|r}),"Duplicate internal dye");
            require(Arrays.equals(glassStack(vanilla,blue,red),
                    new int[]{edge|b,join|r|(12<<12),hidden,edge|r}),"Joined colors must share one filter");
        }
    }
    private static void checkIceBoundaries() {
        require(material(GLASS,"block/water_overlay",0)==(WATER|GLASS),"Ice edge water overlay");
        for(String id:List.of("packed_ice","blue_ice","ice_crystal","snow"))
            require((material(0,"block/"+id,0)&(GLASS|ICE))==0,"Opaque "+id);
        int p=position(0,0,0);
        for(int face=0;face<6;face++) {
            int step=(face&1)*2-1;
            int nx=face/2==0?step:0,ny=face/2==1?step:0,nz=face/2==2?step:0;
            var water=(PackedQuads)layer(new int[]{face,face},new int[]{p,position(4,4,4)},
                    new int[]{-1,-1},face==3?"block/water_still":"block/water_overlay",IDENTITY,GLASS);
            // Indigo and vanilla use inset side quads and sloped top faces.
            for(int k=0;k<4;k++) {
                float v=face==3?(k==0?.999f:.8879f):step>0?.999f:.001f;
                water.corners()[6*k+face/2]=Float.floatToIntBits(v);
            }
            water.faces()[5]=0; // share the model across a covered and a free surface
            require(WaterBoundary.planeOf(water,0)==face,"Water face direction "+face);
            var ice=layer(new int[]{face,face},new int[]{p,position(4,4,4)},
                    new int[]{-1,-1},"block/custom_sprite",IDENTITY,GLASS);
            ice.faces()[5]=0;
            WaterBoundary.Cells contact=(x,y,z)->x==nx && y==ny && z==nz?ICE:8;
            WaterBoundary.Cells neighbor=(x,y,z)->x==nx && y==ny && z==nz?8:
                    x==0&&y==0&&z==0 || x==4&&y==4&&z==4 ? ICE:0;
            for(boolean vanilla:new boolean[]{true,false}) {
                Layer w=vanilla?vanilla(water):water;
                Layer i=vanilla?vanilla(ice):ice;
                BlockLights.bind(null,w);
                BlockLights.bind(null,i);
                if(face==3) {
                    WaterBoundary.bind(w,(x,y,z)->y==1?ICE:4);
                    require((w.faces()[0]&WaterBoundary.JOIN)==0,"Gap over stream");
                }
                if(face==2) {
                    WaterBoundary.bind(i,(x,y,z)->y==-1?4:ICE);
                    require(instanceMaterial(GLASS,i.faces()[0])==(GLASS|ICE),"Wet bottom above stream");
                }
                WaterBoundary.bind(w,contact);
                WaterBoundary.bind(i,neighbor);
                var b=ByteBuffer.allocate(4*QUAD).order(ByteOrder.nativeOrder());
                i.write(b); w.write(b);
                for(int k=0;k<4;k++) {
                    int offset=k*STRIDE+24;
                    int height=face/2==1?63:56;
                    require(b.getInt(offset)==(GLASS|ICE|height<<12),"Water level at ice face");
                    require(b.getInt(offset+QUAD)==(GLASS|ICE),"Shared ice model leaked water");
                    require(b.getInt(offset+2*QUAD)==(GLASS|WATER|SEALED),"Duplicate liquid face");
                    require(b.getInt(offset+3*QUAD)==(GLASS|WATER),"Free surface no longer water");
                }
                // A section rebuild after thaw must not inherit the old interface tag.
                BlockLights.bind(null,i);
                require(instanceMaterial(i.materials()[0],i.faces()[0])==GLASS,"Stale ice tag");
                for(int dye:new int[]{0,7,17}){
                    int base=dye==0?CUTOUT|GLASS:GLASS|(dye<<GLASS_COLOR);
                    BlockLights.bind(null,w);
                    WaterBoundary.bind(w,(x,y,z)->x==nx&&y==ny&&z==nz?WaterBoundary.GLASS_BLOCK:8);
                    require((instanceMaterial(w.materials()[0],w.faces()[0])&SEALED)!=0,"Liquid next to glass "+face);
                    WaterBoundary.bind(i,(x,y,z)->x==nx&&y==ny&&z==nz?8:
                            x==0&&y==0&&z==0?WaterBoundary.GLASS_BLOCK:0);
                    int wet=instanceMaterial(base,i.faces()[0]);
                    require(wet==(GLASS|FULL_GLASS|(dye<<GLASS_COLOR)|((face/2==1?63:56)<<12)),"Glass contact lost dye or wet exit");
                    WaterBoundary.bind(i,(x,y,z)->x==nx&&y==ny&&z==nz?ICE:WaterBoundary.GLASS_BLOCK);
                    require(instanceMaterial(base,i.faces()[0])==(GLASS|ICE|ICE_GLASS),"Glass/ice junction");
                    WaterBoundary.bind(i,(x,y,z)->WaterBoundary.GLASS_BLOCK);
                    require((instanceMaterial(base,i.faces()[0])&SEALED)!=0,"Glass internal face");
                    WaterBoundary.bind(i,(x,y,z)->x==0&&y==0&&z==0?WaterBoundary.GLASS_BLOCK:0);
                    require(instanceMaterial(base,i.faces()[0])==(GLASS|FULL_GLASS|(dye<<GLASS_COLOR)),"Dry glass exit");
                    WaterBoundary.bind(i,(x,y,z)->x==nx&&y==ny&&z==nz?WaterBoundary.OPAQUE:WaterBoundary.GLASS_BLOCK);
                    require((instanceMaterial(base,i.faces()[0])&SEALED)!=0,"Glass against opaque solid");
                }
            }
        }
        // Sealed water under glass/ice must close exposed 1/9-block vertical lips facing open air or air-capped water.
        int cell=position(2,2,2);
        var topPair=(PackedQuads)layer(new int[]{3,3},new int[]{cell,cell},new int[]{0xffcc8844,0xffcc8844},
                "block/water_still",IDENTITY,GLASS);
        for(int k=0;k<4;k++) topPair.corners()[6*k+1]=Float.floatToIntBits(.8879f);
        topPair.faces()[5]=0; // Duplicate top quad (vanilla renders both front & back)
        for(boolean vanilla:new boolean[]{true,false}) {
            Layer w=vanilla?vanilla(topPair):topPair;
            BlockLights.bind(null,w);
            // West (1,2,2) is air-capped water (8); East (3,2,2) is opaque; North (2,2,1) is glass-capped water; South (2,2,3) is full water (9).
            WaterBoundary.Cells well=(x,y,z)->{
                if(x==2&&y==3&&z==2) return WaterBoundary.GLASS_BLOCK;
                if(x==2&&y==2&&z==2) return 8;
                if(x==1&&y==2&&z==2) return 8;
                if(x==3&&y==2&&z==2) return WaterBoundary.OPAQUE;
                if(x==2&&y==2&&z==1) return 8;
                if(x==2&&y==3&&z==1) return WaterBoundary.GLASS_BLOCK;
                if(x==2&&y==2&&z==3) return 9;
                return 0;
            };
            Layer sealed=WaterBoundary.bind(w,well);
            require(sealed.count()==3,"Expected exactly one deduplicated west lip, got "+(sealed.count()-2));
            var t=new Terrain(null,null,sealed);
            require(t.quads()==3 && t.storageBytes()==3*QUAD,"Terrain count with water lip");
            var buf=ByteBuffer.allocate(t.storageBytes()).order(ByteOrder.nativeOrder());
            t.write(buf);
            require(buf.position()==buf.capacity(),"Lip write byte count");
            int baseOff=2*QUAD;
            for(int k=0;k<4;k++) {
                float lx=buf.getFloat(baseOff+k*STRIDE), ly=buf.getFloat(baseOff+k*STRIDE+4);
                require(Math.abs(lx-2f)<.001f,"Lip must sit on west face x=2, got "+lx);
                require(k<2 ? Math.abs(ly-2.8879f)<.001f : Math.abs(ly-3f)<.001f,"Lip vertical span");
                require(buf.getInt(baseOff+k*STRIDE+24)==(GLASS|WATER),"Lip material");
            }
            // Vanilla 0.999f inset full-height fluid top still seals its 0.001 gap against open air/water.
            var inset=(PackedQuads)layer(new int[]{3},new int[]{cell},new int[]{-1},"block/water_still",IDENTITY,GLASS);
            for(int k=0;k<4;k++) inset.corners()[6*k+1]=Float.floatToIntBits(.999f);
            Layer iw=vanilla?vanilla(inset):inset;
            BlockLights.bind(null,iw);
            require(WaterBoundary.bind(iw,well).count()==2,"Inset 0.999 top quad must emit sealing lip");
            // Exact 1.0f top quad emits zero lips.
            var full=(PackedQuads)layer(new int[]{3},new int[]{cell},new int[]{-1},"block/water_still",IDENTITY,GLASS);
            Layer fw=vanilla?vanilla(full):full;
            BlockLights.bind(null,fw);
            require(WaterBoundary.bind(fw,well)==fw,"Full-height top quad should not emit lips");
        }
        System.out.println("  Ice and glass PASS: vanilla + Indigo, six sides, source, shallow flow, water lips, tinted interfaces and thaw");
    }
    private static Layer join(Layer a,Layer b) {
        var p=(PackedQuads)a;
        var q=(PackedQuads)b;
        int[] faces=concat(p.faces(),q.faces());
        for(int i=p.faces().length+2;i<faces.length;i+=3)faces[i]+=p.materials().length;
        return new PackedQuads(faces,concat(p.corners(),q.corners()),concat(p.materials(),q.materials()));
    }
    private static int[] concat(int[] a,int[] b) {
        int[] result=Arrays.copyOf(a,a.length+b.length);
        System.arraycopy(b,0,result,a.length,b.length);
        return result;
    }
    private static void checkIce() {
        int ice=material(0,"block/ice",0), still=material(GLASS,"block/water_still",0);
        require((ice&(GLASS|ICE))==(GLASS|ICE) && (ice&WATER)==0,"Ice is its own dielectric");
        require(material(0,"block/frosted_ice_3",0)==ice,"Frosted ice");
        require(material(0,"block/brittle_ice_2",0)==ice,"Brittle ice");
        for (String name:List.of("blue_ice","packed_ice","white_stained_glass","tinted_glass"))
            require((material(0,"block/"+name,0)&ICE)==0,"Non-ice material "+name);
        int tagged=WaterBoundary.mark(position(5,2,6),8f/9);
        require(BlockLights.cell(tagged)==0x625 && (instanceMaterial(ice,tagged)>>12&63)==56,"Side waterline");
        require((instanceMaterial(still,tagged)&SEALED)!=0,"Suppress paired liquid face");
        var faces=layer(new int[]{3,2,5},new int[]{position(5,2,6),position(5,2,6),position(5,2,6)},
                new int[]{-1,-1,-1},"block/water_still",IDENTITY,GLASS);
        for(var sample:List.of(faces,vanilla(faces))){
            require(WaterBoundary.planeOf(sample,0)==3 && WaterBoundary.planeOf(sample,1)==2 &&
                    WaterBoundary.planeOf(sample,2)==5,"Liquid face directions");
            sample.faces()[0]=tagged;
            WaterMap map=new WaterMap();
            map.begin(8,2.5,8);
            map.add(WaterMap.Tile.read(sample),0,0,0);
            map.finish();
            int cell=(6-map.z)*WaterMap.SIDE+5-map.x;
            require(map.surfaceAbove(5.5,2.5,6.5)==3 && map.slot(cell,3)<0,"Frozen column admitted a wake");
        }
    }
    private static Light bindLamp(Layer layer,String id) {
        var states=new BlockLights.Emitter[4096];
        states[0]=new BlockLights.Emitter(id,15,true);
        BlockLights.bind(states,layer);
        return states[0].finish(0);
    }
    private static Layer lamp(String id) {
        int[] pos=new int[6],tint=new int[6];
        Arrays.fill(pos,position(0,0,0));Arrays.fill(tint,-1);
        return layer(new int[]{0,1,2,3,4,5},pos,tint,id,IDENTITY,0);
    }
    static void atlas(Gpu gpu,VkCommandBuffer cmd,StorageImage image) {
        var transfer=gpu.upload(32*16*4,Gpu.UPLOAD);
        gpu.later(transfer::close);
        for(int slot=0;slot<2;slot++) {
            String suffix=slot==1?"_overlay":"";
            String path="/assets/minecraft/textures/block/grass_block_side"+suffix+".png";
            try(var stream=TerrainProbe.class.getResourceAsStream(path)) {
                var img=ImageIO.read(Objects.requireNonNull(stream,path));
                require(img.getWidth()==16 && img.getHeight()==16,"Unexpected local sprite resolution");
                for(int y=0;y<16;y++) for(int x=0;x<16;x++) {
                    int argb=img.getRGB(x,y);
                    int offset=(y*32+slot*16+x)*4;
                    transfer.mapped.putInt(offset,(argb&0xff00ff00)|((argb&255)<<16)|((argb>>>16)&255));
                    if(slot==1) alpha[y*16+x]=argb>>>24;
                }
            } catch(IOException ex){throw new UncheckedIOException(ex);}
        }
        try(var s=MemoryStack.stackPush()) {
            var region=VkBufferImageCopy.calloc(1,s);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(32,16,1);
            vkCmdCopyBufferToImage(cmd,transfer.handle,image.image,VK_IMAGE_LAYOUT_GENERAL,region);
        }
    }
    static void grassPixels(ByteBuffer data) {
        int tinted=0,dirt=0;
        for(int y=0;y<16;y++) for(int x=0;x<16;x++) {
            int addr=((145-y*5)*W+114+x*5)*4;
            int dry=data.getInt(addr),green=data.getInt(addr+80*4);
            int dr=(dry&255)-(green&255);
            if(alpha[16*y+x]==255) {
                require(dr>12,"Missing grass tint at "+x+","+y+" diff="+dr);
                tinted++;
            } else if(alpha[16*y+x]==0) {
                for(int channel=0;channel<3;channel++) {
                    int shift=channel*8;
                    require(Math.abs(((dry>>>shift)&255)-((green>>>shift)&255))<=2,"Dirt tint leaked at "+x+","+y);
                }
                dirt++;
            }
        }
        require(tinted>=16 && dirt>=64,"Insufficient texture coverage");
        System.out.printf("GRASS PASS: %d opaque overlay and %d dirt texels compared across two tints%n",tinted,dirt);
    }
    private static void wall(ByteBuffer b,float x0,float x1,float y0,float y1,float z) {
        for(int v=0;v<4;v++) b.putFloat(v==0||v==3?x0:x1).putFloat(v<2?y0:y1)
            .putFloat(z).putFloat(0).putFloat(0).putInt(0xffb0b0b0).putInt(0);
    }
    static int lampMesh(Frame frame,int index) {
        var scene=frame.sceneUpload.mapped;
        scene.putFloat(108,0).putFloat(140,0).putInt(164,1);
        View.writeShadows(scene.duplicate().order(scene.order()).position(16*16),67,0);
        var cube=lamp("block/glowstone");
        var lights=new LightSet();
        lights.add(bindLamp(cube,"glowstone"),-.5f,-.5f,-3.5f,0);
        lights.write(scene);
        var dst=frame.dynamicUpload.mapped.clear();
        cube.write(dst);
        // All positions get the cube's translation when instanced.
        wall(dst,-6,7,-4,5,-1.5f);
        // Frame 0 leaves part of the luminous square visible. In frame 1 the
        // wider baffle covers the entire light as viewed from the wall probe.
        if(index==0) wall(dst,-1.05f,-.52f,-.15f,1.15f,-.60f);
        else wall(dst,-1.50f,-.13f,.10f,.90f,-.60f);
        return dst.position()/QUAD;
    }
    private static int red(ByteBuffer pixels,int x,int y) {
        return pixels.getInt((W*y+x)*4)&255;
    }
    static void lampPixels(ByteBuffer b,int index) {
        if (Boolean.getBoolean("voxlumen.captureLamp")) {
            try {
                var img=new java.awt.image.BufferedImage(W,H,java.awt.image.BufferedImage.TYPE_INT_RGB);
                for(int y=0;y<H;y++) for(int x=0;x<W;x++) {
                    int c=b.getInt((y*W+x)*4);
                    img.setRGB(x,H-1-y,(c&255)<<16|(c&0xff00)|((c>>>16)&255));
                }
                var file=new File("build/lamp-"+index+".png");
                ImageIO.write(img,"png",file);
            } catch(IOException e) { throw new UncheckedIOException(e); }
        }
        int min=255,max=0;
        for(int x:new int[]{128,256}) for(int y:new int[]{44,172}) {
            int r=red(b,x,y);
            min=Math.min(min,r); max=Math.max(max,r);
        }
        int x=index==0?118:105;
        int shadow=red(b,x,108),lit=red(b,W-1-x,108);
        System.out.printf("LAMP %s: corners %d..%d, blocker %d, open %d%n",index==0?"penumbra":"umbra",min,max,shadow,lit);
        require(min>64 && max-min<14,"Spurious corner occlusion");
        require(lit>90,"Unobstructed light");
        if (index==0) require(shadow>lit*.10 && shadow<lit*.80,"Narrow baffle should cast a partial shadow");
        else require(shadow<=2,"Light leaking around full blocker");
        require(b.capacity()==W*H*4,"Frame size");
    }
}
