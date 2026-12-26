package dev.voxlumen;

import java.nio.*;
import java.util.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import javax.imageio.ImageIO;

/** Original off-screen test scene. Static wall edges, indirect light, a shadowed floor, then a known pan. */
final class QualityScene {
    static final int W=960,H=540,STILL=32,FRAMES=48;
    static final double[] right=new double[FRAMES],top=new double[FRAMES];
    static double spatial,temporal,panTemporal,mean,contrast;
    static final double[] last=new double[W*H];
    static int stillCount,panCount;
    static float dx(int f){return f<STILL ? 0:.015f;}
    static float camera(int f){return Math.max(0,f-STILL+1)*.015f;}
    private static void quad(ByteBuffer b,float[] xyz,int abgr,int mat) {
        for(int i=0;i<4;i++) {
            b.putFloat(xyz[i*3]).putFloat(xyz[i*3+1]).putFloat(xyz[i*3+2])
                .putFloat(i==1||i==2?1:0).putFloat(i>=2?1:0).putInt(abgr).putInt(mat);
        }
    }
    private static void wall(ByteBuffer b,float x,float x2,float y,float y2,float z,int c,int m) {
        quad(b,new float[]{x,y,z,x2,y,z,x2,y2,z,x,y2,z},c,m);
    }
    static int mesh(ByteBuffer b) {
        b.clear();
        wall(b,-2.5f,.30f,-1.10f,1.25f,-3,0xff233ad8,0);
        wall(b,.65f,2.6f,-1.10f,.51f,-3.2f,0xff9fb273,0);
        // A neutral backboard supplies contrast independently of the sky palette.
        wall(b,-3.5f,3.5f,-1.1f,3,-4,0xffbcbcbc,0);
        quad(b,new float[]{-6,-1.1f,-5, 6,-1.1f,-5, 6,-1.1f,-.4f, -6,-1.1f,-.4f},0xffacaca8,0);
        wall(b,-1.53f,-1.04f,-1.10f,-.22f,-2.24f,0xffbf6632,0);
        quad(b,new float[]{-1.53f,-.22f,-2.76f, -1.04f,-.22f,-2.76f, -1.04f,-.22f,-2.24f, -1.53f,-.22f,-2.24f},0xffbf6632,0);
        quad(b,new float[]{-1.04f,-1.1f,-2.24f,-1.04f,-1.1f,-2.76f,-1.04f,-.22f,-2.76f,-1.04f,-.22f,-2.24f},0xffbf6632,0);
        // A bright, small emitter provides a difficult low-probability bounce.
        wall(b,-.25f,-.03f,.3f,.53f,-2.1f,0xffbbebff,15<<8);
        return b.position()/Geometry.QUAD;
    }
    static void read(ByteBuffer data,int f) {
        double[] y=new double[W*H];
        int shift=Math.max(0,f-STILL+1)*2;
        int rx=520-shift;
        for (int j=0;j<H;j++) for(int i=0;i<W;i++) {
            int index=j*W+i, c=data.getInt(index*4);
            int red=c&255, green=(c>>>8)&255, blue=(c>>>16)&255;
            y[index]=.2126*red+.7152*green+.0722*blue;
            double mask=Math.clamp((red-blue-25)/85.0,0,1);
            if(i>=rx-9 && i<rx+9 && j>=344 && j<394) right[f]+=mask/50;
            if(j>=428 && j<446 && i>=280-shift && i<330-shift) top[f]+=mask/50;
        }
        if(f>=10) {
            for(int j=245;j<375;j++) for(int i=282;i<411;i++){
                int k=j*W+i-shift;
                if(f<STILL) {
                    stillCount++;
                    mean+=y[k];
                    spatial+=Math.abs(y[k]-.25*(y[k-1]+y[k+1]+y[k-W]+y[k+W]));
                    temporal+=Math.abs(y[k]-last[k]);
                } else {
                    panCount++;
                    panTemporal+=Math.abs(y[k]-last[k+2]);
                }
            }
            if(f<STILL) for(int row=344;row<394;row++)
                contrast+=Math.abs(y[row*W+rx-4]-y[row*W+rx+4])/50;
        }
        System.arraycopy(y,0,last,0,y.length);
        if (f==STILL-1 || f==FRAMES-1) {
            try {
                var img=new BufferedImage(W,H,BufferedImage.TYPE_INT_RGB);
                for(int j=0;j<H;j++) for(int i=0;i<W;i++) {
                    int c=data.getInt((j*W+i)*4);
                    img.setRGB(i,H-j-1,((c&255)<<16)|(c&0xff00)|((c>>>16)&255));
                }
                var dir=Files.createDirectories(Path.of("build/gpu-test"));
                ImageIO.write(img,"png",dir.resolve("quality-"+f+".png").toFile());
            } catch(java.io.IOException e) {throw new java.io.UncheckedIOException(e);}
        }
        if(f==FRAMES-1) {
            System.out.printf(Locale.ROOT,"QUALITY staticSpatial=%.4f staticDelta=%.4f panDelta=%.4f edgeX=%.4f edgeY=%.4f panX=%.4f mean=%.2f contrast=%.2f%n",
                spatial/stillCount,temporal/stillCount,panTemporal/panCount,std(right,10,STILL),std(top,10,STILL),
                std(right,STILL+2,FRAMES),mean/stillCount,contrast/(STILL-10));
            System.out.println("EDGE X "+Arrays.toString(right));
            System.out.println("EDGE Y "+Arrays.toString(top));
            if (contrast/(STILL-10)<28 || mean/stillCount<20 || right[STILL-1]<3 || right[STILL-1]>15)
                throw new AssertionError("Invalid chart contrast or edge mask");
            if(Integer.getInteger("voxlumen.filter",2)==2 && (contrast/(STILL-10)<90 ||
                    temporal/stillCount>.11 || panTemporal/panCount>.4 || std(right,STILL+2,FRAMES)>.35))
                throw new AssertionError("Excessive flicker, soft edges or unstable pan");
        }
    }
    private static double std(double[] a,int start,int end) {
        double sum=0,sq=0;
        for(int i=start;i<end;i++) { sum+=a[i]; sq+=a[i]*a[i]; }
        return Math.sqrt(Math.max(0,sq/(end-start)-Math.pow(sum/(end-start),2)));
    }
}
