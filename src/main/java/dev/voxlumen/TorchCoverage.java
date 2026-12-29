package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/** Enumerate pixels where the primary ray can miss a distant torch.
 * The shader tests the actual mesh and occluders before contributing any light. */
final class TorchCoverage {
    private static final int LIMIT=8192;
    static final int MAX_BYTES=LIMIT*16;
    private final int[] slots=new int[2*LIMIT], pixels=new int[LIMIT], owners=new int[LIMIT];
    private final float[] depths=new float[LIMIT], weights=new float[LIMIT];
    private int count, width, height;
    private View view;
    private float focalX, focalY, centerX, centerY, radiusSquared;

    void begin(View view,float limit) {
        if(count!=0)Arrays.fill(slots,0);
        count=0;
        this.view=view;
        width=view.size().width();
        height=view.size().height();
        focalX=width*.5f/view.tanX();
        focalY=height*.5f/view.tanY();
        centerX=width*.5f-view.jx();
        centerY=height*.5f-view.jy();
        radiusSquared=(limit+1)*(limit+1);
    }

    void section(List<FireVolume> fires,float x,float y,float z,int instance) {
        for(int i=0;i<fires.size();i++) {
            var fire=fires.get(i);
            // FireVolume.extract uses a smaller wick for candles.
            if((fire.flags()&Geometry.FIRE_KIND)!=Geometry.WICK || fire.rx()!=FireVolume.TORCH_RADIUS ||
                    (fire.flags()&(15<<Geometry.EMISSION))==0)continue;
            int owner=(instance<<12)|((fire.flags()>>>12)&4095);
            project(x+fire.x(),y+fire.y(),z+fire.z(),fire.ry(),owner);
        }
    }

    private void project(float x,float y,float z,float ry,int owner) {
        float d2=x*x+y*y+z*z;
        if(d2>radiusSquared)return;
        float front=view.forward().dot(x,y,z);
        if(front<=0)return;
        float span=.125f*focalX/front;
        if(span>=1.4f)return;

        // Include the full 10/16 shaft. A wall torch leans by 22.5 degrees,
        // so its base can be .24 blocks off the wick axis.
        float left=width,right=0,bottom=height,top=0;
        for(int k=0;k<8;k++) {
            float radius=(k&4)==0?.32f:FireVolume.TORCH_RADIUS;
            float px=x+((k&1)==0?-radius:radius), pz=z+((k&2)==0?-radius:radius);
            float py=y+((k&4)==0?-ry-.625f:ry);
            float depth=view.forward().dot(px,py,pz);
            if(depth<=View.NEAR)return;
            float u=centerX+focalX*view.right().dot(px,py,pz)/depth;
            float v=centerY+focalY*view.up().dot(px,py,pz)/depth;
            left=Math.min(left,u); right=Math.max(right,u);
            bottom=Math.min(bottom,v); top=Math.max(top,v);
        }
        int x0=Math.max(0,(int)left),x1=Math.min(width,(int)Math.ceil(right));
        int y0=Math.max(0,(int)bottom),y1=Math.min(height,(int)Math.ceil(top));
        if(x0>=x1 || y0>=y1)return;
        float t=Math.min(1,(1.4f-span)*2.5f);
        float weight=t*t*(3-2*t), depth=(float)Math.sqrt(d2);
        for(int row=y0;row<y1;row++)for(int col=x0;col<x1;col++)
            add(row*width+col,owner,depth,weight);
    }

    private void add(int pixel,int owner,float depth,float weight) {
        // One shader invocation owns each pixel, even across section boundaries.
        int hash=pixel*0x9e3779b9, slot=(hash^(hash>>>16))&(slots.length-1);
        while(slots[slot]!=0 && pixels[slots[slot]-1]!=pixel)slot=(slot+1)&(slots.length-1);
        int i=slots[slot]-1;
        if(i<0) {
            if(count==LIMIT)return;
            i=count++;
            slots[slot]=i+1;
            pixels[i]=pixel;
        } else if(depth>=depths[i])return;
        owners[i]=owner;
        depths[i]=depth;
        weights[i]=weight;
    }

    int append(ByteBuffer data) {
        for(int i=0;i<count;i++)
            data.putInt(pixels[i]).putInt(owners[i]).putFloat(depths[i]).putFloat(weights[i]);
        return count;
    }
}
