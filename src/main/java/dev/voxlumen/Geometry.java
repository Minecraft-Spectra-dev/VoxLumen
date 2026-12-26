package dev.voxlumen;

import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3fc;
import java.nio.*;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;

/** Each rendered face becomes exactly two triangles, with original corner order and atlas UVs. */
public final class Geometry {
    public static final int STRIDE = 28, QUAD = STRIDE * 4;
    public static final int CUTOUT = 1, GLASS = 2, WATER = 4, METAL = 8, DYNAMIC = 16, HAND = 32;
    public static final int GRASS_BASE=64, GRASS_OVERLAY=128;
    static final int IDENTITY=0xe4; // Two bits per corner, in order 0, 1, 2, 3.
    public static final int EMISSION = 8, TEXTURE = 16;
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
    public sealed interface Layer permits ModelQuads,PackedQuads {
        int[] faces();
        int[] materials();
        float coordinate(int model,int vertex,int axis);
        default int count() { return faces().length/3; }
        void writeQuad(ByteBuffer dst,int quad,int order);
        default void write(ByteBuffer dst) {
            for(int i=0;i<count();i++) writeQuad(dst,i,IDENTITY);
        }
        List<Light> lights();
    }
    static float channel(int packed) { return SectionBufferBuilder.unpackPositionChannel(packed); }
    record ModelQuads(int[] faces, BakedQuad[] models, int[] materials, List<Light> lights) implements Layer {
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
                    .putInt(tint).putInt(materials[index]);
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

    public record Terrain(Layer solid, Layer cutout, Layer translucent, GrassSides grass) {
        public Terrain(Layer solid,Layer cutout,Layer translucent) {
            this(solid,cutout,translucent,GrassSides.pair(solid,cutout,translucent));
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
        String[] ids = new String[models.size()];
        for (int i=0; i<materials.length; i++) {
            var material = models.get(i).materialInfo();
            ids[i]=material.sprite().contents().name().getPath();
            materials[i] = material(base, ids[i], material.lightEmission());
        }
        var data=new ModelQuads(faces,models.toArray(BakedQuad[]::new),materials,List.of());
        return new ModelQuads(faces,data.models,materials,lights(data,ids));
    }

    static List<Light> lights(Layer layer,String[] ids) {
        int[] faces=layer.faces(),materials=layer.materials();
        var lights = new ArrayList<Light>();
        var seen = new HashMap<Integer,Integer>();
        for (int i=0; i<faces.length; i+=3) {
            int p=faces[i]&0xffffff, index=faces[i+2];
            int emission=(materials[index]>>>EMISSION)&15;
            if (emission<4) continue;
            int side=plane(corners(layer,index));
            int mask=side<0?0:1<<side;
            Integer previous=seen.get(p);
            if(previous!=null) {
                var l=lights.get(previous);
                if((l.mask&mask)!=mask) lights.set(previous,new Light(l.x,l.y,l.z,l.intensity,l.r,l.g,l.b,l.mask|mask));
                continue;
            }
            if(lights.size()>=64) continue;
            seen.put(p,lights.size());
            var id=ids[index];
            boolean cold=id.contains("soul") || id.contains("sea_lantern");
            lights.add(new Light(SectionBufferBuilder.unpackPositionChannel(p)+.5f,
                SectionBufferBuilder.unpackPositionChannel(p>>>8)+(id.endsWith("torch") ? .72f : .5f),
                SectionBufferBuilder.unpackPositionChannel(p>>>16)+.5f,
                emission*emission*.026f, cold ? .32f:1, cold ? .78f:.58f, cold ? 1:.24f,mask));
        }
        return List.copyOf(lights);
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
            faces[3*i] = in.getInt(pos);
            faces[3*i+1] = in.getInt(pos+5) & 0xffffff;
            faces[3*i+2] = idx;
        }
        return faces;
    }

    public static int material(int flags, String id, int emission) {
        if (id.equals("block/grass_block_side")) flags|=GRASS_BASE;
        if (id.equals("block/grass_block_side_overlay")) flags|=GRASS_OVERLAY;
        if (id.contains("water_still") || id.contains("water_flow")) flags |= WATER | GLASS;
        if (id.endsWith("block_of_iron") || id.endsWith("iron_block") || id.endsWith("gold_block")
                || id.contains("polished_") || id.endsWith("diamond_block") || id.endsWith("copper_block")) flags |= METAL;
        if (id.contains("lava_") || id.contains("glowstone") || id.contains("sea_lantern")
                || id.contains("shroomlight") || id.contains("fire_") || id.endsWith("lantern")
                || id.endsWith("torch") || id.contains("redstone_lamp_on") || id.endsWith("froglight")
                || id.endsWith("_froglight_side") || id.endsWith("_froglight_top")
                || id.endsWith("furnace_front_on")) emission = Math.max(13, emission);
        return flags | Math.clamp(emission,0,15) << EMISSION;
    }

    public static void indices(ByteBuffer out, int quads) {
        for (int i=0; i<quads; i++) {
            int v = i*4;
            out.putInt(v).putInt(v+1).putInt(v+2).putInt(v+2).putInt(v+3).putInt(v);
        }
    }
}
