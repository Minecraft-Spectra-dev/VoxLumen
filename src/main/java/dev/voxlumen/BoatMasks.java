package dev.voxlumen;

import org.joml.Matrix4fc;
import java.nio.ByteBuffer;
import java.util.Arrays;
import static dev.voxlumen.WaterMap.*;

/** Camera-relative water exclusions from the renderer's posed boat patches.
 * They clip a liquid candidate, never enter the world BLAS or cast a shadow. */
final class BoatMasks {
    static final int LIMIT=32, BYTES=AREA*4+LIMIT*32;
    private final float[] boxes=new float[LIMIT*8];
    private final int[] tiles=new int[AREA];
    private int count;

    void clear(){count=0;}
    void add(ByteBuffer data,int start,Matrix4fc pose){
        if(count==LIMIT || data.position()-start<Geometry.QUAD)return;
        float len=(float)Math.hypot(pose.m00(),pose.m02());
        if(len<.01f)return;
        float ux=pose.m00()/len,uz=pose.m02()/len;
        float minU=Float.POSITIVE_INFINITY,minV=minU,low=minU;
        float maxU=-minU,maxV=-minU,high=-minU;
        for(int i=start;i<data.position();i+=Geometry.STRIDE){
            float x=data.getFloat(i),y=data.getFloat(i+4),z=data.getFloat(i+8);
            float u=ux*x+uz*z,v=ux*z-uz*x;
            minU=Math.min(minU,u);maxU=Math.max(maxU,u);
            minV=Math.min(minV,v);maxV=Math.max(maxV,v);
            low=Math.min(low,y);high=Math.max(high,y);
        }
        float u=.5f*(minU+maxU),v=.5f*(minV+maxV);
        float x=ux*u-uz*v,z=uz*u+ux*v;
        if(Math.abs(x)>20 || Math.abs(z)>20)return;
        int index=8*count++;
        boxes[index]=x;boxes[index+1]=z;
        boxes[index+2]=ux;boxes[index+3]=uz;
        boxes[index+4]=.5f*(maxU-minU);boxes[index+5]=.5f*(maxV-minV);
        // The vanilla patch spans the gunwales above the water. Extend it
        // down to the keel, without cutting the next sheet below the boat.
        boxes[index+6]=low-.72f;boxes[index+7]=high+.025f;
    }
    int write(ByteBuffer dst,float eyeX,float eyeZ){
        if(count==0)return 0;
        Arrays.fill(tiles,0);
        for(int i=0;i<count;i++){
            int b=8*i;
            float x=eyeX+boxes[b],z=eyeZ+boxes[b+1];
            float r=(float)Math.hypot(boxes[b+4],boxes[b+5]);
            for(int v=Math.max(0,(int)(z-r));v<SIDE && v<=z+r;v++)
                for(int u=Math.max(0,(int)(x-r));u<SIDE && u<=x+r;u++)
                    tiles[v*SIDE+u]|=1<<i;
        }
        for(int bits:tiles)dst.putInt(bits);
        for(int i=0;i<count*8;i++)dst.putFloat(boxes[i]);
        return AREA*4+count*32;
    }
}
