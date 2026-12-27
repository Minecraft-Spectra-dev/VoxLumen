package dev.voxlumen;

import java.nio.ByteBuffer;
import static dev.voxlumen.Geometry.*;

/** A lamp or the real sky seen through an aperture in an otherwise black scene.
 * The off-axis image, rim and occluder exercise different display tiles. */
final class GlareProbe {
    static final int W=959,H=539,FRAMES=13;
    private static final float X=.71f,Y=.69f;
    private static final int BLACK=0xff000000;

    private static void quad(ByteBuffer dst,float x0,float y0,float x1,float y1,float depth,int color,int flags) {
        for(int i=0;i<4;i++) {
            float x=i==0 || i==3 ? x0:x1, y=i<2 ? y0:y1;
            dst.putFloat((2*x-1)*1.2f*depth).putFloat((2*y-1)*.675f*depth).putFloat(-depth)
                    .putFloat(0).putFloat(0).putInt(color).putInt(flags);
        }
    }

    static int mesh(Frame frame,int f,boolean sr) {
        var scene=frame.sceneUpload.mapped;
        boolean sun=f==9 || f==10,blocked=f==6 || f==10;
        boolean cache=!sr && f>=3 && f<=7;
        scene.putFloat(108,cache && f>3?1:0).putInt(Frame.PATH_DEPTH_OFFSET,cache?2:1);
        scene.putFloat(Frame.EFFECTS+24,f==0 || f==2?-1:0).putFloat(Frame.EFFECTS+28,f<2?-1:0);
        scene.putFloat(Frame.SKY_OFFSET+12,sun?1:0);
        if(f==8) scene.putFloat(Frame.WEATHER_OFFSET+12,2); // reserve the rain plane, no rainy columns
        var dst=frame.dynamicUpload.mapped.clear();
        if(blocked) quad(dst,X-.05f,Y-.075f,X+.05f,Y+.075f,1,BLACK,DYNAMIC);
        if(!sun) {
            float dx=f==12?.082f:.013f,dy=f==12?.145f:.023f;
            quad(dst,X-dx,Y-dy,X+dx,Y+dy,2,0xff6090ff,DYNAMIC|((f==11?4:15)<<EMISSION));
        }
        frame.worldQuads=dst.position()/QUAD;
        if(!sun) quad(dst,-1,-1,2,2,4,BLACK,0);
        else {
            float x=(2*X-1)*1.2f,y=(2*Y-1)*.675f,z=(float)(1/Math.sqrt(1+x*x+y*y));
            scene.putFloat(Frame.SUN_OFFSET,x*z).putFloat(Frame.SUN_OFFSET+4,y*z).putFloat(Frame.SUN_OFFSET+8,-z);
            quad(dst,-1,-1,X-.035f,2,4,BLACK,0);
            quad(dst,X+.035f,-1,2,2,4,BLACK,0);
            quad(dst,X-.035f,-1,X+.035f,Y-.055f,4,BLACK,0);
            quad(dst,X-.035f,Y+.055f,X+.035f,2,4,BLACK,0);
        }
        return dst.position()/QUAD;
    }

    private static int peak(ByteBuffer pixels,int w,int x,int y,int radius) {
        int result=0;
        for(int j=-radius;j<=radius;j++) for(int i=-radius;i<=radius;i++) {
            int pixel=pixels.getInt(4*((y+j)*w+x+i));
            if((pixel>>>24)!=255) throw new AssertionError("Lens layer changed alpha");
            result=Math.max(result,pixel&255);
        }
        return result;
    }

    static void pixels(Frame frame,ByteBuffer pixels,int f,int w,int h,boolean sr) {
        int center=peak(pixels,w,(int)(X*w),(int)(Y*h),1);
        int rim=peak(pixels,w,(int)(X*w),(int)(Y*h)+19,1);
        int ghost=peak(pixels,w,(int)((.5-(X-.5)/1.75)*w),(int)((.5-(Y-.5)/1.75)*h),5);
        System.out.printf("Lens %d | source %d rim %d reflection %d%n",f,center,rim,ghost);
        if(!sr && (f==6 || f==7) && (frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)==0)
            throw new AssertionError("Did not exercise retained display tiles");
        if(f==6 || f==10) {
            if(Math.max(center,Math.max(rim,ghost))>3) throw new AssertionError("Lens light through an opaque cover");
            return;
        }
        if(f==11) {
            if(center<110 || rim>3 || ghost>2) throw new AssertionError("Dim source generated lens light");
            return;
        }
        if(center<205) throw new AssertionError("Missing visible HDR source");
        if(f==12) {
            if(ghost>2) throw new AssertionError("Mirrored an entire bright window");
            return;
        }
        if(f<=2 && !sr && (f==2 ? rim<12 : rim>2)) throw new AssertionError("Bloom control");
        if(f==0 || f==2 ? ghost>2 : ghost<5) throw new AssertionError("Missing or unexpected lens reflection");
    }
}
