package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.SplittableRandom;

/** One periodic lattice. Red retains the original shared value noise, GBA store
 * distance to jittered nuclei for the cloud lobes and two erosion scales. */
final class CloudNoise {
    static final int SIZE=64, BYTES=SIZE*SIZE*SIZE*4;

    static void fill(ByteBuffer out) {
        var random=new SplittableRandom(0x56b10c);
        for(int i=0;i<BYTES;i+=16) {
            int v=random.nextInt();
            for(int c=0;c<4;c++) out.put(i+4*c,(byte)(v>>>(8*c)));
        }
        cells(out,random,1,5);
        cells(out,random,2,11);
        cells(out,random,3,23);
    }

    private static void cells(ByteBuffer out,SplittableRandom random,int channel,int count) {
        // A one-cell apron lets the distance search cross faces without branching.
        int pitch=count+2;
        float[] features=new float[pitch*pitch*pitch*3];
        for(int z=0;z<pitch;z++) for(int y=0;y<pitch;y++) for(int x=0;x<pitch;x++) {
            int p=3*((z*pitch+y)*pitch+x);
            if(x*y*z==0 || x>count || y>count || z>count) continue;
            for(int k=0;k<3;k++) features[p+k]=.08f+.84f*random.nextFloat();
        }
        for(int z=0;z<pitch;z++) for(int y=0;y<pitch;y++) for(int x=0;x<pitch;x++) {
            int p=3*((z*pitch+y)*pitch+x);
            int q=3*((((z+count-1)%count+1)*pitch+(y+count-1)%count+1)*pitch+(x+count-1)%count+1);
            if(p!=q) System.arraycopy(features,q,features,p,3);
        }
        for(int z=0;z<SIZE;z++) for(int y=0;y<SIZE;y++) for(int x=0;x<SIZE;x++) {
            float a=(x+.5f)*count/SIZE,b=(y+.5f)*count/SIZE,c=(z+.5f)*count/SIZE;
            int origin=3*(((int)c*pitch+(int)b)*pitch+(int)a);
            a+=1-(int)a; b+=1-(int)b; c+=1-(int)c;
            float best=1;
            for(int k=0;k<3;k++) for(int j=0;j<3;j++) for(int i=0;i<3;i++) {
                int p=origin+3*((k*pitch+j)*pitch+i);
                float dx=a-i-features[p],dy=b-j-features[p+1],dz=c-k-features[p+2];
                best=Math.min(best,dx*dx+dy*dy+dz*dz);
            }
            out.put(4*((z*SIZE+y)*SIZE+x)+channel,(byte)Math.round(255*(1-Math.sqrt(best))));
        }
    }
}
