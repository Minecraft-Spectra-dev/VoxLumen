package dev.voxlumen;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import static dev.voxlumen.Geometry.*;

/**
 * Indigo writes indices and vertices to MeshData while leaving the vanilla bakedQuads list
 * empty. Read the finalized stream, including the extra ABGR word at each corner. Store only
 * the six useful words per corner, because the section builder is recycled immediately.
 */
record PackedQuads(int[] faces, int[] corners, int[] materials, List<Light> lights) implements Layer {
    private static final int WORDS=6;
    static PackedQuads decode(ByteBuffer source,int count,int faceBytes,int quadBytes,int base,BlockSpriteIndex atlas) {
        if (count<0 || faceBytes<24 || quadBytes<4*WORDS*4 || quadBytes%4!=0)
            throw new IllegalArgumentException("Unsupported packed terrain strides "+faceBytes+"/"+quadBytes);
        long header=(long)count*faceBytes;
        long remaining=source.remaining()-header;
        if (remaining<0 || remaining%quadBytes!=0 || (count>0 && remaining==0))
            throw new IllegalArgumentException("Incomplete packed terrain buffer: "+count+" instances, "+remaining+" baked bytes");
        int modelCount=(int)(remaining/quadBytes);
        var data=source.duplicate().order(ByteOrder.nativeOrder());
        int[] faces=readFaces(data,count,faceBytes,modelCount);
        for (int i=0;i<count;i++) {
            // Indigo packs the instance alpha before RGB, including for vanilla fluids.
            int color=data.getInt(data.position()+i*faceBytes+4);
            faces[3*i+1]=Integer.rotateRight(color,8);
        }
        int[] corners=new int[Math.multiplyExact(modelCount,4*WORDS)];
        int[] materials=new int[modelCount];
        String[] ids=new String[modelCount];
        int start=data.position()+(int)header;
        int stride=quadBytes/4;
        for (int i=0;i<modelCount;i++) {
            float u=0,v=0;
            for (int k=0;k<4;k++) {
                int p=start+i*quadBytes+k*stride;
                int off=(i*4+k)*WORDS;
                for (int w=0;w<WORDS;w++) corners[off+w]=data.getInt(p+w*4);
                u+=Float.intBitsToFloat(corners[off+3]);
                v+=Float.intBitsToFloat(corners[off+4]);
            }
            ids[i]=atlas.lookup(u*.25f,v*.25f);
            materials[i]=material(base,ids[i],0);
        }
        var layer=new PackedQuads(faces,corners,materials,List.of());
        return new PackedQuads(faces,corners,materials,Geometry.lights(layer,ids));
    }
    @Override public float coordinate(int model,int vertex,int axis) {
        return Float.intBitsToFloat(corners[(model*4+vertex)*WORDS+axis]);
    }
    @Override public void writeQuad(ByteBuffer dst,int number,int order) {
        int i=number*3,pos=faces[i],tint=faces[i+1],model=faces[i+2];
        float x=channel(pos),y=channel(pos>>>8),z=channel(pos>>>16);
        int flags=materials[model];
        for (int k=0;k<4;k++) {
            int off=(model*4+((order>>>(k*2))&3))*WORDS;
            dst.putFloat(x+Float.intBitsToFloat(corners[off]))
               .putFloat(y+Float.intBitsToFloat(corners[off+1]))
               .putFloat(z+Float.intBitsToFloat(corners[off+2]))
               .putInt(corners[off+3]).putInt(corners[off+4])
               .putInt(modulate(tint,corners[off+5])).putInt(flags);
        }
    }
    static int modulate(int a,int b) {
        if (a==-1) return b;
        if (b==-1) return a;
        int color=0;
        for (int shift=0;shift<32;shift+=8) {
            int product=((a>>>shift)&255)*((b>>>shift)&255);
            color|=((product+127)/255)<<shift;
        }
        return color;
    }
}
