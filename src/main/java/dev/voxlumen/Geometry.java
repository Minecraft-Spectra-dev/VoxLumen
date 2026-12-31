package dev.voxlumen;

import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3fc;
import java.nio.*;
import java.util.Arrays;
import java.util.List;

/** Each rendered face becomes exactly two triangles, with original corner order and atlas UVs. */
public final class Geometry {
    public static final int STRIDE = 28, QUAD = STRIDE * 4;
    public static final int CUTOUT = 1, GLASS = 2, WATER = 4, METAL = 8, DYNAMIC = 16, HAND = 32;
    // Static cutouts have no hand. This bit is consumed by the ray candidate test.
    static final int FRONT_ONLY=HAND;
    public static final int GRASS_BASE=64, GRASS_OVERLAY=128;
    static final int IDENTITY=0xe4; // Two bits per corner, in order 0, 1, 2, 3.
    public static final int EMISSION = 8, GLASS_COLOR = 24;
    // Dynamic faces reuse terrain's grass bits and light owner. Bits 12..16 store
    // the overlay (0 = none, 1..15 = white, 16 = red), 17..23 the texture slot.
    public static final int PARTICLE=1<<6, WATER_BODY=1<<7, OVERLAY=12, TEXTURE=17;
    // Only on dynamic boat model vertices, never a particle, fire or portal.
    static final int RIDDEN_BOAT=1<<28;
    static final int RED_OVERLAY=16<<OVERLAY;
    static final int BANNER_LAYERS=31<<OVERLAY; // Vanilla overlay codes end at 16.
    static final int SIGN_MASK=29<<OVERLAY, SIGN_COLOR=30<<OVERLAY;
    static final int BEAM_CORE=27<<OVERLAY, BEAM_GLOW=28<<OVERLAY;
    static final int LABEL_MASK=25<<OVERLAY, LABEL_COLOR=26<<OVERLAY;
    // Both triangles read an odd second corner. Its high byte is free on
    // entity models: two bits for the eye mask and six for its texture slot.
    static final int EYE_LAYER=1<<30, DRAGON_EYES=2<<30, ALLAY_EYES=3<<30, EYE_SLOT=24;
    // On a non-emissive solid interface bits 12..17 hold the waterline.
    static final int FULL_GLASS=1<<18, ICE_GLASS=1<<19, GLASS_JOIN=1<<20;
    static final int ICE=1<<29, SEALED=1<<30, LAVA=1<<31;
    static final int FIRE_VOLUME=1<<30; // SEALED is only meaningful on glass.
    // ICE always comes with GLASS. On dry faces this bit selects a five-bit
    // finish instead of a dye, flame or portal. See integratedSurface in hit.glsl.
    static final int FINISH=ICE, GRATE=FINISH|28<<24;
    // Non-metal finishes. Leave the three fire bits clear for the cutout fast path.
    static final int LEAF=FINISH|8<<24, HERB=FINISH|16<<24;
    // Only non-glass faces can reuse the five dye bits. The light level and
    // owner still come from the block instance, including the unlit state.
    static final int FIRE_KIND=GLASS|7<<24, FLAME=1<<24, WICK=2<<24, TORCH=3<<24,
            CANDLE=4<<24, LOG=5<<24, LANTERN=6<<24, ITEM_TORCH=7<<24;
    static final int SOUL=1<<27, COPPER=1<<28;
    // Non-glass, non-flame faces share this tag. PARTICLE distinguishes
    // luminous sprites from mineral veins, including ores held in the hand.
    static final int GLOW=3<<27, LICHEN=30<<24, BERRIES=31<<24;
    // A single grass bit is free on a static fruit-bearing vine. The other
    // bit stays clear so this can never be mistaken for a paired grass face.
    static final int VINE_LIGHT=1<<7;
    // Position word only. WaterBoundary.JOIN owns this bit on glass interfaces.
    static final int LICHEN_INSTANCE=1<<29;
    // With no glass, fire kind or particle tag these bits identify portal sheets.
    static final int END_PORTAL=1<<27, NETHER_PORTAL=1<<28;
    // In a bound position the two mutually exclusive block tags encode a third kind.
    static final int PAIRED_INSTANCE=NETHER_PORTAL|LICHEN_INSTANCE;
    // On dynamic particles with no flame kind the same bits identify smoke
    // and lava droplets. LightCoordsUtil only uses the low byte of each half.
    static final int SMOKE=1<<27, SPARK=1<<28, PARTICLE_TAG=0x5a00;
    public static int particleLight(int light,String sprite) {
        // The vanilla particles atlas uses an empty directory prefix.
        int kind=switch(sprite) {
            case "flame" -> WICK;
            case "soul_fire_flame" -> WICK|SOUL;
            case "copper_fire_flame" -> WICK|COPPER;
            case "lava" -> SPARK;
            case "smoke" -> SMOKE;
            case "glow" -> GLOW;
            default -> 0;
        };
        return kind==0 || (light&0xff00ff00)!=0 ? light : light|PARTICLE_TAG|kind;
    }
    static int particleMaterial(int light,boolean fire,boolean lava) {
        if((light&0xff00)!=PARTICLE_TAG) return 0;
        int flags=light&(31<<24);
        // Preserve animated block-light levels on portals and fireflies. A
        // bright lightmap alone is never evidence that a particle emits.
        if(flags==GLOW) return GLOW|((8+((light&255)>>>5))<<EMISSION);
        if(flags==SMOKE) return fire?SMOKE:0;
        if(flags!=SPARK && (flags&FIRE_KIND)!=WICK) return 0;
        // A disabled procedural effect still has its original luminous sprite.
        return ((flags==SPARK?lava:fire)?flags:GLOW)|(15<<EMISSION);
    }
    private static final List<String> DYES=List.of("white","orange","magenta","light_blue","yellow","lime","pink","gray",
            "light_gray","cyan","purple","blue","brown","green","red","black");
    private Geometry() {}

    public interface LayerLink {
        Layer vl$get();
        void vl$set(Layer layer);
    }
    public interface SectionLink {
        Terrain vl$terrain(boolean leafCulling);
        default Terrain vl$terrain() { return vl$terrain(false); }
    }

    // Store compact instances and shared model references on the CPU. Expand straight into
    // the mapped upload ring only when this section enters the GPU cache.
    // Bit order: -X, +X, -Y, +Y, -Z, +Z. A zero mask denotes a small non-cube source.
    public record Light(float x, float y, float z, float intensity, float r,float g,float b,int mask,boolean portal) {
        public Light(float x,float y,float z,float intensity,float r,float g,float b,int mask) {
            this(x,y,z,intensity,r,g,b,mask,false);
        }
    }
    public sealed interface Layer permits ModelQuads,PackedQuads,JoinedLayer {
        int[] faces();
        int[] materials();
        int[] skylight();
        short[] shade();
        float coordinate(int model,int vertex,int axis);
        float uv(int model,int vertex,int axis);
        default int count() { return faces().length/3; }
        default int tint(int face) { return faces()[face*3+1]|0xff000000; }
        void writeQuad(ByteBuffer dst,int quad,int order);
        default void write(ByteBuffer dst) {
            for(int i=0;i<count();i++) writeQuad(dst,i,IDENTITY);
        }
        // Keep per-face corner lighting in the same order when a subset of the
        // mesh is drawn separately. Models and baked vertex data remain shared.
        default Layer without(java.util.BitSet excluded) {
            if(excluded.isEmpty())return this;
            if(this instanceof JoinedLayer j)
                return new JoinedLayer(j.base.without(excluded),j.quads,j.tints);
            int count=count()-excluded.cardinality();
            int[] compact=new int[3*count], sky=skylight()==null ? null : new int[count];
            short[] ambient=shade()==null ? null : new short[count];
            for(int i=0,k=0;i<count();i++) if(!excluded.get(i)) {
                System.arraycopy(faces(),3*i,compact,3*k,3);
                if(sky!=null)sky[k]=skylight()[i];
                if(ambient!=null)ambient[k]=shade()[i];
                k++;
            }
            if(this instanceof ModelQuads m)return new ModelQuads(compact,m.models,m.materials,sky,ambient);
            var packed=(PackedQuads)this;
            return new PackedQuads(compact,packed.corners(),packed.materials(),sky,ambient);
        }
    }
    /** Appends generated vertical water boundary lips without copying the section's base mesh. */
    record JoinedLayer(Layer base,float[] quads,int[] tints) implements Layer {
        public int[] faces() { return base.faces(); }
        public int[] materials() { return base.materials(); }
        public int[] skylight() { return base.skylight(); }
        public short[] shade() { return base.shade(); }
        public float coordinate(int model,int vertex,int axis) { return base.coordinate(model,vertex,axis); }
        public float uv(int model,int vertex,int axis) { return base.uv(model,vertex,axis); }
        public int count() { return base.count()+tints.length; }
        public void writeQuad(ByteBuffer dst,int number,int order) {
            int baseCount=base.count();
            if(number<baseCount) { base.writeQuad(dst,number,order); return; }
            int idx=number-baseCount, tint=tints[idx]|0xff000000, off=idx*12;
            for(int k=0;k<4;k++) {
                int src=(order>>>(k*2))&3;
                dst.putFloat(quads[off+src*3]).putFloat(quads[off+src*3+1]).putFloat(quads[off+src*3+2])
                   .putFloat(0).putFloat(0).putInt(tint).putInt(GLASS|WATER);
            }
        }
    }
    static float channel(int packed) { return SectionBufferBuilder.unpackPositionChannel(packed); }
    static int instanceMaterial(int model,int pos) {
        if(pos>=0) return model;
        if((pos&WaterBoundary.JOIN)!=0)return WaterBoundary.material(model,pos);
        int level=(pos>>>24)&15;
        if((pos&PAIRED_INSTANCE)==PAIRED_INSTANCE)model|=FRONT_ONLY;
        else if((pos&NETHER_PORTAL)!=0)model=CUTOUT|NETHER_PORTAL;
        else if((pos&LICHEN_INSTANCE)!=0)model=CUTOUT|LICHEN;
        if(level==0 && (model&(GLASS|FINISH))==0 && (model&FIRE_KIND)!=0) model&=~(31<<24);
        return (model&~(15<<EMISSION)) | (level<<EMISSION) | (level==0?0:BlockLights.cell(pos)<<12);
    }
    // Cross models submit separate front and back UVs on the very same plane.
    // Pair instances, not shared models. Unpaired cards still need both sides.
    static void pairCutouts(Layer layer) {
        int[] faces=layer.faces(),materials=layer.materials(),links=null;
        int count=faces.length/3;
        if(count<2)return;
        int buckets=Integer.highestOneBit(Math.min(count,4096));
        for(int i=0;i<count;i++) {
            int pos=faces[3*i],model=faces[3*i+2];
            if((pos&PAIRED_INSTANCE)!=0 ||
                    (materials[model]&(CUTOUT|GLASS|GRASS_BASE|GRASS_OVERLAY))!=CUTOUT)continue;
            if(links==null)links=new int[buckets+count];
            int bucket=(pos*0x9e3779b9)>>>Integer.numberOfLeadingZeros(buckets-1);
            int link=bucket;
            while(links[link]!=0) {
                int j=links[link]-1;
                if(faces[3*j]==pos && reverseCorners(layer,model,faces[3*j+2])) {
                    faces[3*i]|=PAIRED_INSTANCE;
                    faces[3*j]|=PAIRED_INSTANCE;
                    links[link]=links[buckets+j];
                    break;
                }
                link=buckets+j;
            }
            if((faces[3*i]&PAIRED_INSTANCE)==0) {
                links[buckets+i]=links[bucket];
                links[bucket]=i+1;
            }
        }
    }
    private static boolean reverseCorners(Layer layer,int a,int b) {
        if(a==b)return false;
        start: for(int offset=0;offset<4;offset++) {
            for(int k=0;k<4;k++)for(int axis=0;axis<3;axis++)
                if(Math.abs(layer.coordinate(a,k,axis)-layer.coordinate(b,(offset-k)&3,axis))>1e-5f)
                    continue start;
            return true;
        }
        return false;
    }
    // Both section encodings store four (block, sky) byte pairs at offset 12.
    // Only the sky component describes connectivity to the outside. Never
    // treat block light as skylight or re-apply vanilla vertex darkening.
    static int[] readSkylight(ByteBuffer src,int count,int stride) {
        int[] result=null;
        for(int i=0,p=src.position()+13;i<count;i++,p+=stride) {
            int sky=(src.get(p)&255)|((src.get(p+2)&255)<<8)|((src.get(p+4)&255)<<16)|(src.get(p+6)<<24);
            if(sky==0)continue;
            if(result==null)result=new int[count];
            result[i]=sky;
        }
        return result;
    }
    // Vanilla and Indigo both pack the four corner brightness bytes at +8.
    // Preserve their directional shading and occlusion only in deep shadow.
    // One nibble per corner fits the unused material bits on dry terrain.
    static short[] readShade(ByteBuffer src,int count,int stride,int[] sky) {
        short[] result=null;
        for(int i=0,p=src.position()+8;i<count;i++,p+=stride) {
            int light=sky==null ? 0 : sky[i];
            if((light&0x80808080)==0x80808080)continue;
            int packed=0;
            for(int k=0;k<4;k++) {
                int access=(light>>>(8*k))&255;
                if(access>=64)continue;
                int value=src.get(p+k)&255;
                packed|=shade(value,access)<<(4*k);
            }
            if(packed==0)continue;
            if(result==null)result=new short[count];
            result[i]=(short)packed;
        }
        return result;
    }
    static int shade(int brightness,int access) {
        return (brightness*15*(64-access)+255*32)/(255*64);
    }
    static boolean litVine(int flags) {
        return (flags&(0xff000000|DYNAMIC|GLASS|GRASS_BASE|GRASS_OVERLAY))==BERRIES &&
                (flags&(15<<EMISSION))!=0;
    }
    // Active ore and fruit need all twelve owner bits. Pack both four-bit
    // lighting levels in the otherwise constant alpha of their vertex tint.
    static int cornerTint(int tint,int flags,int sky,int shade,int corner) {
        if ((flags&(15<<EMISSION))==0) return tint;
        if ((flags&(DYNAMIC|GLASS|CUTOUT|63<<24))!=GLOW &&
                (flags&(DYNAMIC|GLASS|GRASS_BASE|VINE_LIGHT|0xff000000))!=(BERRIES|VINE_LIGHT)) return tint;
        int daylight=Math.min(15,(((sky>>>(8*corner))&255)+8)/16);
        return (tint&0xffffff)|(daylight<<28)|(((shade>>>(4*corner))&15)<<24);
    }
    // Free liquid faces have no owner or encoded waterline either. Their
    // skylight is used beyond the local surface-visibility cache, not as emission.
    static int cornerMaterial(int flags,int sky,int corner) {
        return cornerMaterial(flags,sky,0,corner);
    }
    static int cornerMaterial(int flags,int sky,int shade,int corner) {
        int medium=flags&(GLASS|WATER);
        if((flags&(DYNAMIC|LAVA|SEALED|15<<EMISSION))!=0 || (flags&(63<<24))==ICE ||
                (medium!=0 && medium!=(GLASS|WATER)) ||
                (flags&(GRASS_BASE|GRASS_OVERLAY))==(GRASS_BASE|GRASS_OVERLAY))return flags;
        int fill=medium==0 ? (shade>>>(4*corner))&15 : 0;
        return flags|((sky>>>(8*corner))&255)<<12|fill<<20;
    }
    record ModelQuads(int[] faces, BakedQuad[] models, int[] materials, int[] skylight, short[] shade) implements Layer {
        ModelQuads(int[] faces,BakedQuad[] models,int[] materials) { this(faces,models,materials,null,null); }
        public float coordinate(int model,int vertex,int axis) {
            return models[model].position(vertex).get(axis);
        }
        public float uv(int model,int vertex,int axis) {
            long uv=models[model].packedUV(vertex);
            return axis==0 ? UVPair.unpackU(uv) : UVPair.unpackV(uv);
        }
        public void writeQuad(ByteBuffer dst,int number,int order) {
            int i=3*number,p=faces[i],index=faces[i+2];
            float x=channel(p),y=channel(p>>>8),z=channel(p>>>16);
            int tint=faces[i+1]|0xff000000;
            BakedQuad quad=models[index];
            int flags=instanceMaterial(materials[index],p);
            if(litVine(flags))flags|=VINE_LIGHT;
            int sky=skylight==null ? 0 : skylight[number];
            int ambient=shade==null ? 0 : shade[number];
            for(int k=0;k<4;k++) {
                int src=(order>>>(k*2))&3;
                Vector3fc v=quad.position(src);
                long uv=quad.packedUV(src);
                dst.putFloat(x+v.x()).putFloat(y+v.y()).putFloat(z+v.z())
                    .putFloat(UVPair.unpackU(uv)).putFloat(UVPair.unpackV(uv))
                    .putInt(cornerTint(tint,flags,sky,ambient,src)).putInt(cornerMaterial(flags,sky,ambient,src));
            }
        }
    }

    /** Four distinct unit-cube corners encoded in twelve bits. Reject partial and diagonal models. */
    static int corners(Layer layer,int model) {
        int pattern=0,seen=0;
        for(int k=0;k<4;k++) {
            int xyz=0;
            for(int axis=0;axis<3;axis++) {
                float v=layer.coordinate(model,k,axis);
                if (Math.abs(v-1)<.0001f) xyz|=1<<axis;
                else if (!(Math.abs(v)<.0001f)) return -1;
            }
            if((seen&(1<<xyz))!=0) return -1;
            seen|=1<<xyz;
            pattern|=xyz<<(3*k);
        }
        return pattern;
    }
    static int plane(int code) {
        if(code<0) return -1;
        for(int axis=0;axis<3;axis++) {
            int mask=0x249<<axis;
            if ((code&mask)==0) return axis*2;
            if ((code&mask)==mask) return axis*2+1;
        }
        return -1;
    }

    // Shared with hit.glsl. Collisions only request the slower exact owner test.
    static int ownerBit(int cell) { return 1 << ((cell * 0x9e3779b9) >>> 27); }

    public record Terrain(Layer solid, Layer cutout, Layer translucent, List<Light> lights, GrassSides grass,
                          List<FireVolume> fireBounds,Terrain original) {
        public Terrain(Layer solid,Layer cutout,Layer translucent) {
            this(solid,cutout,translucent,List.of());
        }
        public Terrain(Layer solid,Layer cutout,Layer translucent,List<Light> lights) {
            this(FireVolume.collect(solid,cutout,translucent),lights,solid,cutout,translucent);
        }
        private Terrain(FireVolume.Mesh mesh,List<Light> lights,Layer solid,Layer cutout,Layer translucent) {
            this(mesh.solid(),mesh.cutout(),mesh.translucent(),lights,
                    GrassSides.pair(mesh.solid(),mesh.cutout(),mesh.translucent()),mesh.fires(),
                    mesh.fires().isEmpty()?null:new Terrain(solid,cutout,translucent,lights,
                            GrassSides.pair(solid,cutout,translucent),mesh.fires(),null));
        }
        // Both variants retain the original wick positions. Only the enhanced
        // mesh uploads volume geometry in addition to its textured faces.
        public List<FireVolume> fires() { return original==null ? List.of() : fireBounds; }
        // Keep the original atlas quads on the worker snapshot. Only sections
        // containing a flame need a second layout, sharing their model data.
        Terrain forFire(boolean enabled) {
            return enabled || original==null ? this : original;
        }
        // A section rebuild may replace every array without changing a single
        // upload byte. Compare the compact source only on replacement, before
        // expanding the quads. Grass pairing is derived from these same layers.
        boolean sameRendering(Terrain other) {
            return this==other || (opaque()==other.opaque() && quads()==other.quads() &&
                    lights.equals(other.lights) && fireBounds.equals(other.fireBounds) &&
                    sameLayer(solid,other.solid) && sameLayer(cutout,other.cutout) &&
                    sameLayer(translucent,other.translucent));
        }
        private static boolean sameLayer(Layer a,Layer b) {
            if(a==b)return true;
            if(a==null || b==null || a.getClass()!=b.getClass())return false;
            if(a instanceof JoinedLayer x && b instanceof JoinedLayer y)
                return Arrays.equals(x.quads,y.quads) && Arrays.equals(x.tints,y.tints) && sameLayer(x.base,y.base);
            if(!Arrays.equals(a.faces(),b.faces()) || !Arrays.equals(a.materials(),b.materials()) ||
                    !Arrays.equals(a.skylight(),b.skylight()) || !Arrays.equals(a.shade(),b.shade()))return false;
            if(a instanceof PackedQuads x && b instanceof PackedQuads y)return Arrays.equals(x.corners(),y.corners());
            return a instanceof ModelQuads x && b instanceof ModelQuads y && Arrays.equals(x.models,y.models);
        }
        private int records() {return (solid==null?0:solid.count())+(cutout==null?0:cutout.count())
                +(translucent==null?0:translucent.count());}
        public int opaque() { return grass!=null ? grass.opaque : solid==null ? 0 : solid.count(); }
        public int quads() { return (grass!=null ? grass.count : records())+FireVolume.FACES*fires().size(); }
        public int storageBytes() { return Math.multiplyExact(records()+FireVolume.FACES*fires().size(),QUAD); }
        // Only solid contributes to the opaque BLAS prefix. Pairing grass can
        // remove faces, never add any. Use the final fire/leaf variant, so
        // procedural flames in the transparent suffix need no special case.
        int opaqueOwners() {
            if(solid==null || lights.isEmpty())return 0;
            int[] faces=solid.faces(),materials=solid.materials();
            int mask=0;
            for(int i=0;i<faces.length && mask!=-1;i+=3) {
                int pos=faces[i];
                if(pos<0 && (pos&0x0f000000)==0)continue; // Bound, unlit block.
                int flags=instanceMaterial(materials[faces[i+2]],pos);
                if((flags&(15<<EMISSION))!=0)mask|=ownerBit((flags>>>12)&4095);
            }
            return mask;
        }
        public void write(ByteBuffer dst) {
            int start=dst.position();
            if(grass!=null) grass.writeVisible(dst,solid,cutout,translucent);
            else {
                if (solid != null) solid.write(dst);
                if (cutout != null) cutout.write(dst);
                if (translucent != null) translucent.write(dst);
            }
            for(var fire:fires()) fire.write(dst);
            if(grass!=null) grass.writeMasks(dst,start,quads());
        }
    }

    public static Layer read(ByteBuffer src, int count, ChunkSectionLayer layer, List<BakedQuad> models) {
        int base = layer == ChunkSectionLayer.SOLID ? 0 : layer == ChunkSectionLayer.CUTOUT ? CUTOUT : GLASS;
        return decode(src,count,layer.vertexBufferFaceSize(),layer.vertexBufferBakedFaceSize(),base,models,BlockSpriteIndex.current());
    }

    static Layer decode(ByteBuffer src,int count,int stride,int quadBytes,int base,List<BakedQuad> models,BlockSpriteIndex atlas) {
        if (models.isEmpty() && count>0)
            return PackedQuads.decode(src,count,stride,quadBytes,base,atlas);
        int[] faces = readFaces(src, count, stride, models.size());
        int[] materials = new int[models.size()];
        for (int i=0; i<materials.length; i++) {
            materials[i]=material(base,models.get(i),atlas);
        }
        int[] sky=readSkylight(src,count,stride);
        return new ModelQuads(faces,models.toArray(BakedQuad[]::new),materials,sky,
                base==GLASS ? null : readShade(src,count,stride,sky));
    }

    static int material(int base,BakedQuad quad,BlockSpriteIndex atlas) {
        var m=quad.materialInfo();
        if(m!=null && m.sprite()!=null)
            return material(base,m.sprite().contents().name().getPath(),m.lightEmission());
        // Vanilla fluid quads carry their atlas coordinates but no MaterialInfo.
        float u=0,v=0;
        for(int k=0;k<4;k++) {
            long uv=quad.packedUV(k);
            u+=UVPair.unpackU(uv);
            v+=UVPair.unpackV(uv);
        }
        return material(base,atlas.lookup(u*.25f,v*.25f),m==null?0:m.lightEmission());
    }

    public static int[] readFaces(ByteBuffer src, int count, int stride, int models) {
        if (stride < 24 || count < 0 || (long)count * stride > src.remaining())
            throw new IllegalArgumentException("Incompatible 26.4 section layout");
        ByteBuffer in = src.duplicate().order(ByteOrder.nativeOrder());
        int[] faces = new int[Math.multiplyExact(count,3)];
        for (int i=0; i<count; i++) {
            int pos = in.position() + i*stride;
            int idx = in.getInt(pos+20);
            if (idx < 0 || idx >= models) throw new IllegalArgumentException(
                    "Terrain face "+i+" references baked index "+idx+" outside [0,"+models+")");
            faces[3*i] = in.getInt(pos)&0xffffff;
            faces[3*i+1] = in.getInt(pos+5) & 0xffffff;
            faces[3*i+2] = idx;
        }
        return faces;
    }

    public static int material(int flags, String id, int emission) {
        if (id.equals("block/beacon"))return (flags&~GLASS)|(15<<EMISSION);
        if (id.equals("block/lava_still") || id.equals("block/lava_flow"))
            return (flags&~GLASS) | LAVA | (15<<EMISSION);
        int fire=switch(id) {
            case "block/fire_0","block/fire_1","block/campfire_fire" -> FLAME;
            case "block/soul_fire_0","block/soul_fire_1","block/soul_campfire_fire" -> FLAME|SOUL;
            case "block/torch" -> TORCH;
            case "block/soul_torch" -> TORCH|SOUL;
            case "block/copper_torch" -> TORCH|COPPER;
            case "block/campfire_log","block/campfire_log_lit","block/soul_campfire_log_lit" -> LOG;
            case "block/lantern","block/soul_lantern","block/copper_lantern","block/exposed_copper_lantern",
                    "block/weathered_copper_lantern","block/oxidized_copper_lantern","item/lantern","item/soul_lantern" -> LANTERN;
            default -> id.equals("block/candle_lit") || id.endsWith("_candle_lit") ? CANDLE : 0;
        };
        if(fire!=0) {
            int level=fire==LOG?emission:Math.max(emission,13);
            return (flags&~GLASS)|fire|Math.clamp(level,0,15)<<EMISSION;
        }
        flags|=glass(id);
        // Retain the real block light level and owner. Dark ores get no
        // cube-shaped emitter in LightSet, only the sampled mineral radiance.
        switch(id) {
            case "block/glow_lichen" -> { if((flags&GLASS)==0)flags|=LICHEN; }
            case "block/cave_vines_lit","block/cave_vines_plant_lit","item/glow_berries" -> flags|=BERRIES;
            case "block/diamond_ore","block/deepslate_diamond_ore",
                 "block/emerald_ore","block/deepslate_emerald_ore",
                 "block/lapis_ore","block/deepslate_lapis_ore",
                 "block/gold_ore","block/deepslate_gold_ore","block/nether_gold_ore",
                 "block/redstone_ore","block/deepslate_redstone_ore" -> flags|=GLOW;
        }
        if (id.equals("block/grass_block_side")) flags|=GRASS_BASE;
        if (id.equals("block/grass_block_side_overlay")) flags|=GRASS_OVERLAY;
        if (id.contains("water_still") || id.contains("water_flow") || id.endsWith("/water_overlay")) flags |= WATER | GLASS;
        if (id.equals("block/ice") || id.startsWith("block/frosted_ice_") || id.startsWith("block/brittle_ice_")) flags |= ICE|GLASS;
        if((flags&GLASS)==0)flags|=finish(id);
        if((flags&(GLASS|DYNAMIC|FINISH|31<<24))==0)flags|=foliage(id);
        if (id.contains("lava_") || id.contains("glowstone") || id.contains("sea_lantern")
                || id.contains("shroomlight") || id.contains("fire_") || id.endsWith("lantern")
                || id.endsWith("torch") || id.contains("redstone_lamp_on") || id.endsWith("froglight")
                || id.endsWith("_froglight_side") || id.endsWith("_froglight_top")
                || id.endsWith("furnace_front_on")) emission = Math.max(13, emission);
        return flags | Math.clamp(emission,0,15) << EMISSION;
    }

    // Also called with flags=0 to index UVs for Sodium. Only the shader knows
    // whether a given sprite is on a thin cutout or an opaque terrain face.
    private static int foliage(String id) {
        if(!id.startsWith("block/"))return 0;
        if(id.endsWith("_leaves") || id.equals("block/bamboo_singleleaf"))return LEAF;
        if(id.endsWith("_sapling") || id.endsWith("_tulip") || id.startsWith("block/wheat_stage") ||
                id.startsWith("block/beetroots_stage") || id.startsWith("block/carrots_stage") ||
                id.startsWith("block/potatoes_stage") || id.startsWith("block/sweet_berry_bush_stage"))return HERB;
        return switch(id) {
            case "block/vine","block/cave_vines","block/cave_vines_plant","block/hanging_roots",
                 "block/pale_hanging_moss","block/pale_hanging_moss_tip","block/bush","block/red_shrub",
                 "block/fern","block/large_fern_top","block/large_fern_bottom","block/short_grass",
                 "block/short_dry_grass","block/tall_grass_bottom","block/tall_grass_top","block/tall_dry_grass",
                 "block/big_dripleaf_top","block/small_dripleaf_top","block/azalea_side","block/azalea_top",
                 "block/flowering_azalea_side","block/flowering_azalea_top","block/sugar_cane","block/lily_pad",
                 "block/mangrove_propagule","block/mangrove_propagule_hanging","block/poppy","block/dandelion",
                 "block/allium","block/azure_bluet","block/oxeye_daisy","block/lily_of_the_valley","block/cornflower",
                 "block/pink_petals","block/wildflowers","block/blue_orchid","block/torchflower","block/cactus_flower",
                 "block/sunflower_top","block/sunflower_bottom","block/sunflower_front","block/sunflower_back",
                 "block/lilac_top","block/lilac_bottom","block/rose_bush_top","block/rose_bush_bottom",
                 "block/peony_top","block/peony_bottom" -> HERB;
            default -> 0;
        };
    }

    // Match sprites, including shared slab/stair and waxed models. A mixed
    // sprite (ore, bulb, lantern) must not turn the entire face into a mirror.
    private static int finish(String id) {
        return switch(id) {
            // Metal codes 1..22 give smoothness in tens. Codes 23..27
            // distinguish gold, raw metals and the dielectric finishes.
            case "block/iron_block","block/block_of_iron" -> METAL|FINISH|20<<24;
            case "block/iron_bars","block/iron_bars_end" -> METAL|FINISH|19<<24;
            case "block/netherite_block","block/hopper_inside" -> METAL|FINISH|18<<24;
            case "block/iron_door_bottom","block/iron_door_top","block/iron_trapdoor",
                 "block/iron_chain","block/chain","block/bell_bottom","block/bell_side","block/bell_top" ->
                    METAL|FINISH|15<<24;
            case "block/heavy_core" -> METAL|FINISH|14<<24;
            case "block/hopper_outside" -> METAL|FINISH|14<<24;
            case "block/anvil","block/cauldron_bottom","block/cauldron_inner",
                 "block/cauldron_side" -> METAL|FINISH|10<<24;
            case "block/hopper_top" -> METAL|FINISH|9<<24;
            case "block/anvil_top","block/chipped_anvil_top","block/damaged_anvil_top",
                 "block/cauldron_top" -> METAL|FINISH|6<<24;
            case "block/gold_block","block/golden_dandelion" -> METAL|FINISH|23<<24;
            case "block/raw_iron_block","block/raw_gold_block","block/raw_copper_block" -> METAL|FINISH|24<<24;
            case "block/diamond_block","block/emerald_block","block/amethyst_block","block/amethyst_cluster",
                 "block/budding_amethyst","block/small_amethyst_bud","block/medium_amethyst_bud",
                 "block/large_amethyst_bud" -> FINISH|25<<24;
            case "block/polished_andesite","block/polished_granite","block/polished_diorite",
                 "block/polished_tuff","block/calcite_pillar_side","block/calcite_pillar_top",
                 "block/polished_calcite","block/polished_calcite_bricks","block/polished_calcite_slab_side" ->
                    FINISH|26<<24;
            case "block/polished_blackstone" -> FINISH|27<<24;
            default -> copperFinish(id);
        };
    }

    private static int copperFinish(String id) {
        if(!id.startsWith("block/") || !(id.contains("copper") || id.endsWith("lightning_rod")))return 0;
        int start=id.startsWith("block/waxed_")?12:6;
        int stage=id.startsWith("exposed_",start)?1:id.startsWith("weathered_",start)?2:
                id.startsWith("oxidized_",start)?3:0;
        String name=id.substring(start+switch(stage) { case 1 -> 8; case 2 -> 10; case 3 -> 9; default -> 0; });
        return switch(name) {
            case "copper_grate" -> METAL|GRATE|stage<<24;
            case "copper_block","copper","cut_copper","chiseled_copper","copper_door_bottom","copper_door_top",
                 "copper_trapdoor","copper_bars","copper_bars_end","copper_chain","lightning_rod" ->
                    METAL|FINISH|(22-5*stage)<<24;
            default -> 0;
        };
    }

    static int glass(String id) {
        if(!id.contains("glass")) return 0;
        String name=id.substring(id.lastIndexOf('/')+1);
        if(name.equals("glass") || name.equals("glass_pane_top") || name.equals("glass_pane")) return GLASS;
        if(name.equals("tinted_glass")) return GLASS|(17<<GLASS_COLOR);
        int suffix=name.indexOf("_stained_glass");
        if(suffix<0) return 0;
        int dye=DYES.indexOf(name.substring(0,suffix));
        return dye<0?0:GLASS|((dye+1)<<GLASS_COLOR);
    }

    public static void indices(ByteBuffer out, int quads) {
        for (int i=0; i<quads; i++) {
            int v = i*4;
            out.putInt(v).putInt(v+1).putInt(v+2).putInt(v+2).putInt(v+3).putInt(v);
        }
    }
}
