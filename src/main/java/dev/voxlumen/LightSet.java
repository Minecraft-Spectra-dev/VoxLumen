package dev.voxlumen;

import java.nio.ByteBuffer;

/** Short camera-local list for explicit next-event samples from emissive blocks. */
final class LightSet {
    private final float[] emitters=new float[Frame.LIGHTS*8];
    private final int[] masks=new int[Frame.LIGHTS];
    private int count, worst;
    private float portalGain=1;
    void reset() { reset(1); }
    void reset(float portalGain) { count=0; worst=0; this.portalGain=portalGain; }
    void add(Geometry.Light light,float x,float y,float z) {
        add(light,x,y,z,-1);
    }
    void add(Geometry.Light light,float x,float y,float z,int instance) {
        if(light.portal() && portalGain==0)return;
        int owner=instance<0 ? 0x3ffffff :
                (instance<<12) | ((int) light.z()<<8) | ((int)light.y()<<4) | (int)light.x();
        x+=light.x(); y+=light.y(); z+=light.z();
        float d=x*x+y*y+z*z;
        if (d>24*24 || count==Frame.LIGHTS && d>=emitters[worst+7]) return;
        int i=count<Frame.LIGHTS ? count++*8 : worst;
        emitters[i]=x; emitters[i+1]=y; emitters[i+2]=z; emitters[i+3]=light.intensity()*(light.portal()?portalGain:1);
        emitters[i+4]=light.r(); emitters[i+5]=light.g(); emitters[i+6]=light.b(); emitters[i+7]=d;
        masks[i/8]=(owner<<6)|light.mask();
        if (i==worst) {
            worst=0;
            for (int k=8;k<count*8;k+=8) if (emitters[k+7]>emitters[worst+7]) worst=k;
        } else if (d>emitters[worst+7]) worst=i;
    }
    static void writeCount(ByteBuffer scene,int count) {
        boolean dense=count>=8 && (scene.getInt(10*16+8)&255)==2 && scene.getFloat(16*16+8)>=.03f;
        scene.putInt(Frame.VIEW_BYTES-8,dense?1:0);
        scene.putFloat(Frame.VIEW_BYTES-4,count);
    }
    void write(ByteBuffer scene) {
        writeCount(scene,count);
        for (int i=0;i<count*8;i+=8) {
            int base=Frame.VIEW_BYTES+4*i;
            for(int k=0;k<7;k++) scene.putFloat(base+4*k,emitters[i+k]);
            scene.putInt(base+28,masks[i/8]);
        }
    }
}
