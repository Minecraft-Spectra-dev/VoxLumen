package dev.voxlumen;

import java.nio.ByteBuffer;

/** Short camera-local list for explicit next-event samples from emissive blocks. */
final class LightSet {
    private final float[] emitters=new float[Frame.LIGHTS*8];
    private final int[] masks=new int[Frame.LIGHTS];
    private int count, worst;
    void reset() { count=0; worst=0; }
    void visit(Geometry.Layer layer,float x,float y,float z) {
        if (layer==null) return;
        for (var light:layer.lights()) add(light,x,y,z);
    }
    void add(Geometry.Light light,float x,float y,float z) {
        x+=light.x(); y+=light.y(); z+=light.z();
        float d=x*x+y*y+z*z;
        if (d>24*24 || count==Frame.LIGHTS && d>=emitters[worst+7]) return;
        int i=count<Frame.LIGHTS ? count++*8 : worst;
        emitters[i]=x; emitters[i+1]=y; emitters[i+2]=z; emitters[i+3]=light.intensity();
        emitters[i+4]=light.r(); emitters[i+5]=light.g(); emitters[i+6]=light.b(); emitters[i+7]=d;
        masks[i/8]=light.mask();
        if (i==worst) {
            worst=0;
            for (int k=8;k<count*8;k+=8) if (emitters[k+7]>emitters[worst+7]) worst=k;
        } else if (d>emitters[worst+7]) worst=i;
    }
    void write(ByteBuffer scene) {
        scene.putFloat(Frame.VIEW_BYTES-4,count);
        for (int i=0;i<count*8;i++) scene.putFloat(Frame.VIEW_BYTES+4*i,(i&7)==7?masks[i/8]:emitters[i]);
    }
}
