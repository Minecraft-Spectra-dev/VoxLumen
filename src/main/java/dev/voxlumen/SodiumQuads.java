package dev.voxlumen;

import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import static dev.voxlumen.Geometry.*;

/** Decode Sodium 0.9.4's CompactChunkVertex before the build output releases its native buffers. */
final class SodiumQuads {
    static final int VERTEX=20;
    private static final int QUAD_BYTES=4*VERTEX, WORDS=24, UNIT=1<<15;

    private SodiumQuads() {}

    static PackedQuads decode(ByteBuffer source,int base,BlockSpriteIndex atlas) {
        if(source.remaining()%QUAD_BYTES!=0)throw new IllegalArgumentException("Incomplete Sodium section mesh");
        var data=source.duplicate().order(ByteOrder.nativeOrder());
        int count=data.remaining()/QUAD_BYTES;
        int[] faces=new int[count*3],corners=new int[Math.multiplyExact(count,WORDS)],materials=new int[count];
        int[] sky=null;
        short[] shade=null;
        int[] xyz=new int[12],table=new int[Integer.highestOneBit(Math.max(1,count))*4];
        int models=0;
        for(int i=0,p=data.position();i<count;i++,p+=QUAD_BYTES) {
            int offset=models*WORDS,light=0,ambient=0;
            float u=0,v=0;
            for(int k=0;k<4;k++) {
                int src=p+k*VERTEX,dst=offset+6*k;
                int hi=data.getInt(src),lo=data.getInt(src+4);
                for(int axis=0;axis<3;axis++) {
                    int shift=axis*10;
                    xyz[k*3+axis]=(((hi>>>shift&1023)<<10)|(lo>>>shift&1023))-8*UNIT;
                }
                int uv=data.getInt(src+12);
                float s=texture(uv),t=texture(uv>>>16);
                u+=s; v+=t;
                corners[dst+3]=Float.floatToRawIntBits(s);
                corners[dst+4]=Float.floatToRawIntBits(t);
                // Sodium folds directional shading and AO into ABGR. For untinted faces
                // recover white albedo and move the baked brightness into the cave term.
                int color=data.getInt(src+8),r=color&255;
                boolean gray=r!=0 && (color&0xffffff)==r*0x010101;
                corners[dst+5]=gray ? color|0xffffff : color;
                int access=Math.clamp((data.get(src+17)&255)-8,0,240);
                light|=access<<(8*k);
                if(base!=GLASS && access<64)
                    ambient|=Geometry.shade(gray?r:255,access)<<(4*k);
            }
            if(light!=0) {
                if(sky==null)sky=new int[count];
                sky[i]=light;
            }
            if(ambient!=0) {
                if(shade==null)shade=new short[count];
                shade[i]=(short)ambient;
            }
            int pos=0;
            for(int axis=0;axis<3;axis++) {
                int cell=owner(xyz,axis,atlas,u*.25f,v*.25f);
                pos|=SectionBufferBuilder.packPositionChannel(cell)<<(8*axis);
                for(int k=0;k<4;k++) {
                    float local=(xyz[k*3+axis]-cell*UNIT)*(1f/UNIT);
                    corners[offset+k*6+axis]=Float.floatToRawIntBits(local);
                }
            }
            // Repeated cube faces share their model, but not their owner or corner lighting.
            int hash=1;
            for(int j=offset;j<offset+WORDS;j++)hash=31*hash+corners[j];
            int slot=(hash^(hash>>>16))&(table.length-1);
            while(table[slot]!=0) {
                int start=(table[slot]-1)*WORDS;
                if(Arrays.equals(corners,offset,offset+WORDS,corners,start,start+WORDS))break;
                slot=(slot+1)&(table.length-1);
            }
            if(table[slot]==0) {
                materials[models]=material(base,atlas.lookup(u*.25f,v*.25f),0);
                table[slot]=++models;
            }
            faces[3*i]=pos;
            faces[3*i+1]=-1;
            faces[3*i+2]=table[slot]-1;
        }
        if(models!=count) {
            corners=Arrays.copyOf(corners,models*WORDS);
            materials=Arrays.copyOf(materials,models);
        }
        return new PackedQuads(faces,corners,materials,sky,shade);
    }

    // The high bit records the direction of Sodium's one-unit inset toward the UV centroid.
    private static float texture(int bits) {
        int value=(bits&32767)+((bits&32768)==0?-1:1);
        return Math.max(0,value)*(1f/32768);
    }

    // Positions are section-relative, without a block id. On an integer boundary,
    // winding selects the cell behind the face. Cross the diagonals so split quads
    // with two consecutive identical corners retain their surface orientation.
    private static int owner(int[] p,int axis,BlockSpriteIndex atlas,float s,float t) {
        int a=p[axis],b=p[axis+3],c=p[axis+6],d=p[axis+9];
        int sum=a+b+c+d;
        int cell=sum>>17;
        boolean boundary=(a&(UNIT-1))==0 && a==b && a==c && a==d;
        // A wall torch's tilted bottom straddles its support. Compact positions
        // truncate by less than one unit, putting the centroid inside the wall.
        // Recover the boundary before applying the usual winding test.
        if(!boundary && axis!=1 && (a!=c || b!=d) && ((sum+3)&(4*UNIT-1))<4
                && atlas.lookup(s,t).endsWith("torch")) {
            cell=(sum+3)>>17;
            boundary=true;
        }
        if(boundary) {
            int u=(axis+1)%3,v=(axis+2)%3;
            if((long)(p[u+6]-p[u])*(p[v+9]-p[v+3])>(long)(p[v+6]-p[v])*(p[u+9]-p[u+3]))cell--;
        }
        return Math.clamp(cell,0,15);
    }
}
