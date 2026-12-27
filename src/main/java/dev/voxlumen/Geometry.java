package dev.voxlumen;

import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3fc;
import java.nio.*;
import java.util.List;

/** Each rendered face becomes exactly two triangles, with original corner order and atlas UVs. */
public final class Geometry {
    public static final int STRIDE = 28, QUAD = STRIDE * 4;
    public static final int CUTOUT = 1, GLASS = 2, WATER = 4, METAL = 8, DYNAMIC = 16, HAND = 32;
    public static final int GRASS_BASE=64, GRASS_OVERLAY=128;
    static final int IDENTITY=0xe4; // Two bits per corner, in order 0, 1, 2, 3.
    public static final int EMISSION = 8, GLASS_COLOR = 24;
    // Dynamic faces reuse terrain's grass bits and light owner. Bits 12..16 store
    // the overlay (0 = none, 1..15 = white, 16 = red), 17..23 the texture slot.
    public static final int PARTICLE=1<<6, WATER_BODY=1<<7, OVERLAY=12, TEXTURE=17;
    static final int RED_OVERLAY=16<<OVERLAY;
    // On a non-emissive solid interface bits 12..17 hold the waterline.
    static final int FULL_GLASS=1<<18, ICE_GLASS=1<<19;
    static final int ICE=1<<29, SEALED=1<<30;
    private static final List<String> DYES=List.of("white","orange","magenta","light_blue","yellow","lime","pink","gray",
            "light_gray","cyan","purple","blue","brown","green","red","black");
    private Geometry() {}

    public interface LayerLink {
        Layer vl$get();
        void vl$set(Layer layer);
    }
    public interface SectionLink { Terrain vl$terrain(); }

    // Store compact instances and shared model references on the CPU. Expand straight into
    // the mapped upload ring only when this section enters the GPU cache.
    // Bit order: -X, +X, -Y, +Y, -Z, +Z. A zero mask denotes a small non-cube source.
    public record Light(float x, float y, float z, float intensity, float r,float g,float b,int mask) {}
    public sealed interface Layer permits ModelQuads,PackedQuads,JoinedLayer {
        int[] faces();
        int[] materials();
        float coordinate(int model,int vertex,int axis);
        default int count() { return faces().length/3; }
        default int tint(int face) { return faces()[face*3+1]|0xff000000; }
        void writeQuad(ByteBuffer dst,int quad,int order);
        default void write(ByteBuffer dst) {
            for(int i=0;i<count();i++) writeQuad(dst,i,IDENTITY);
        }
    }
    /** Appends generated vertical water boundary lips without copying the section's base mesh. */
    record JoinedLayer(Layer base,float[] quads,int[] tints) implements Layer {
        public int[] faces() { return base.faces(); }
        public int[] materials() { return base.materials(); }
        public float coordinate(int model,int vertex,int axis) { return base.coordinate(model,vertex,axis); }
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
        return (model&~(15<<EMISSION)) | (level<<EMISSION) | (level==0?0:BlockLights.cell(pos)<<12);
    }
    record ModelQuads(int[] faces, BakedQuad[] models, int[] materials) implements Layer {
        public float coordinate(int model,int vertex,int axis) {
            return models[model].position(vertex).get(axis);
        }
        public void writeQuad(ByteBuffer dst,int number,int order) {
            int i=3*number,p=faces[i],index=faces[i+2];
            float x=channel(p),y=channel(p>>>8),z=channel(p>>>16);
            int tint=faces[i+1]|0xff000000;
            BakedQuad quad=models[index];
            for(int k=0;k<4;k++) {
                int src=(order>>>(k*2))&3;
                Vector3fc v=quad.position(src);
                long uv=quad.packedUV(src);
                dst.putFloat(x+v.x()).putFloat(y+v.y()).putFloat(z+v.z())
                    .putFloat(UVPair.unpackU(uv)).putFloat(UVPair.unpackV(uv))
                    .putInt(tint).putInt(instanceMaterial(materials[index],p));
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

    public record Terrain(Layer solid, Layer cutout, Layer translucent, List<Light> lights, GrassSides grass) {
        public Terrain(Layer solid,Layer cutout,Layer translucent) {
            this(solid,cutout,translucent,List.of());
        }
        public Terrain(Layer solid,Layer cutout,Layer translucent,List<Light> lights) {
            this(solid,cutout,translucent,lights,GrassSides.pair(solid,cutout,translucent));
        }
        private int records() {return (solid==null?0:solid.count())+(cutout==null?0:cutout.count())
                +(translucent==null?0:translucent.count());}
        public int opaque() { return grass!=null ? grass.opaque : solid==null ? 0 : solid.count(); }
        public int quads() { return grass!=null ? grass.count : records(); }
        public int storageBytes() { return Math.multiplyExact(records(),QUAD); }
        public void write(ByteBuffer dst) {
            if(grass!=null) { grass.write(dst,solid,cutout,translucent);return; }
            if (solid != null) solid.write(dst);
            if (cutout != null) cutout.write(dst);
            if (translucent != null) translucent.write(dst);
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
        return new ModelQuads(faces,models.toArray(BakedQuad[]::new),materials);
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
        flags|=glass(id);
        if (id.equals("block/grass_block_side")) flags|=GRASS_BASE;
        if (id.equals("block/grass_block_side_overlay")) flags|=GRASS_OVERLAY;
        if (id.contains("water_still") || id.contains("water_flow") || id.endsWith("/water_overlay")) flags |= WATER | GLASS;
        if (id.equals("block/ice") || id.startsWith("block/frosted_ice_") || id.startsWith("block/brittle_ice_")) flags |= ICE|GLASS;
        if (id.endsWith("block_of_iron") || id.endsWith("iron_block") || id.endsWith("gold_block")
                || id.contains("polished_") || id.endsWith("diamond_block") || id.endsWith("copper_block")) flags |= METAL;
        if (id.contains("lava_") || id.contains("glowstone") || id.contains("sea_lantern")
                || id.contains("shroomlight") || id.contains("fire_") || id.endsWith("lantern")
                || id.endsWith("torch") || id.contains("redstone_lamp_on") || id.endsWith("froglight")
                || id.endsWith("_froglight_side") || id.endsWith("_froglight_top")
                || id.endsWith("furnace_front_on")) emission = Math.max(13, emission);
        return flags | Math.clamp(emission,0,15) << EMISSION;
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
