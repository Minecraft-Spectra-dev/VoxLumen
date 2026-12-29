package dev.voxlumen;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import static dev.voxlumen.Geometry.*;

/** Three depths of emissive targets, a sharp view model and an autofocus pull. */
final class DofProbe {
    static final int GUIDES=7, FRAMES=13;
    private static final int LIGHT=15<<EMISSION;
    private double sharp, round, edge, mild, last;
    private int[] reference;

    static long time(int f) { return 1_000_000_000L+85_000_000L*f; }

    private static void quad(ByteBuffer dst,float x0,float y0,float x1,float y1,float z,int color,int flags) {
        for(int i=0;i<4;i++) {
            float x=i==0 || i==3?x0:x1, y=i<2?y0:y1;
            dst.putFloat((2*x-1)*1.2f*z).putFloat((2*y-1)*.675f*z).putFloat(-z)
                    .putFloat(0).putFloat(0).putInt(color).putInt(flags);
        }
    }

    int mesh(Frame frame,int f,int w,int h) {
        var scene=frame.sceneUpload.mapped;
        var settings=ProbeSettings.baseline();
        settings.setProperty("depthOfField",Boolean.toString(f!=0));
        settings.setProperty("dofStrength",f==1?"0":f==2?"45":"100");
        settings.setProperty("focusDistance",f==6?"24":"2");
        settings.setProperty("autoFocus",Boolean.toString(f>=8));
        settings.setProperty("catEye",Boolean.toString(f==4 || f==5 || f==1));
        settings.setProperty("catEyeStrength",f==4?"50":"100");
        View.writeEffects(scene.position(Frame.EFFECTS),Config.parse(settings));
        scene.putFloat(Frame.SKY_OFFSET+12,0).putInt(Frame.PATH_DEPTH_OFFSET,f>=8?2:1);
        if(f==GUIDES) scene.putFloat(Frame.WEATHER_OFFSET+12,2);
        scene.position(Frame.HEADER);
        var dst=frame.dynamicUpload.mapped.clear();
        float dx=2.5f/w,dy=2.5f/h;
        for(int j=0;j<3;j++) for(int i=-4;i<=4;i++) {
            float x=.5f+i*.11f,y=.5f+(j-1)*.21f;
            float z=j==0?1:j==1?24:2;
            quad(dst,x-dx,y-dy,x+dx,y+dy,z,0xff80c0ff,LIGHT);
        }
        // The center marker sits slightly in front of the distant middle row.
        quad(dst,.48f,.46f,.52f,.54f,f>=9?20:2,0xff60d050,LIGHT|DYNAMIC);
        quad(dst,0,0,1,1,32,0xff000000,0);
        int count=dst.position()/QUAD;
        quad(dst,.81f,.11f,.81f+5f/w,.11f+5f/h,.3f,0xff90c0ff,DYNAMIC|HAND|CUTOUT|LIGHT);
        return count;
    }

    private static void check(boolean valid,String reason) {
        if(!valid) throw new AssertionError("Depth of field: "+reason);
    }

    // Standard deviations measured independently along each sensor axis.
    private record Spot(double x,double y) {}
    private static Spot spot(ByteBuffer pixels,int w,int h,double u,double v) {
        int cx=(int)(w*u),cy=(int)(h*v);
        double n=0,sx=0,sy=0,xx=0,yy=0;
        int span=h>=1080?36:20;
        for(int y=-span;y<=span;y++) for(int x=-span;x<=span;x++) {
            int pixel=pixels.getInt(4*((cy+y)*w+cx+x));
            check((pixel>>>24)==255,"output alpha");
            double a=Math.max(0,(pixel&255)-10);
            n+=a;
            sx+=x*a;
            sy+=y*a;
            xx+=x*x*a;
            yy+=y*y*a;
        }
        check(n>100,"missing light at "+u+", "+v);
        return new Spot(Math.sqrt((xx-sx*sx/n)/n),Math.sqrt((yy-sy*sy/n)/n));
    }

    void pixels(Frame frame,ByteBuffer pixels,int f,int w,int h,boolean sr) throws Exception {
        Spot mid=spot(pixels,w,h,.61,.5),side=spot(pixels,w,h,.94,.5);
        Spot focused=spot(pixels,w,h,.61,.71),near=spot(pixels,w,h,.61,.29);
        Spot hand=spot(pixels,w,h,.81+2.5/w,.11+2.5/h);
        System.out.printf("Lens %d | mid %.2f x %.2f edge %.2f x %.2f | near %.2f focus %.2f hand %.2f%n",
                f,mid.x,mid.y,side.x,side.y,near.x,focused.x,hand.x);
        if(!sr && f<=6) {
            var image=new java.awt.image.BufferedImage(w,h,java.awt.image.BufferedImage.TYPE_INT_RGB);
            for(int y=0;y<h;y++) for(int x=0;x<w;x++)
                image.setRGB(x,y,Integer.reverseBytes(pixels.getInt(4*(y*w+x)))>>>8);
            var dir=Files.createDirectories(Path.of("build","reports",h>=1080?"lens-hd":"lens"));
            javax.imageio.ImageIO.write(image,"png",dir.resolve(f+".png").toFile());
        }
        check(hand.x<2.7 && hand.y<2.7,"view model blurred");
        if(f<=5 || f==GUIDES || f==8) check(focused.x<2.7,"manual/auto focus plane blurred");
        switch(f) {
            case 0 -> {
                reference=new int[w*h];
                pixels.asIntBuffer().get(reference);
                sharp=mid.x;
            }
            case 1 -> {
                if(!sr) for(int i=0;i<reference.length;i++)
                    check(reference[i]==pixels.getInt(4*i),"zero strength changed the scene");
            }
            case 2 -> { mild=mid.x; check(mild>sharp+.8,"weak blur"); }
            case 3 -> {
                round=mid.x;
                edge=side.x;
                check(round>mild+1 && near.x>sharp+2,"strong near/far blur");
                check(Math.abs(side.x-side.y)<1,"circular aperture");
                int lamp=(int)(h*.29)*w+(int)(w*.61);
                int core=pixels.getInt(4*lamp)&255, shoulder=pixels.getInt(4*(lamp+6))&255;
                check(core<shoulder+32,"sharp core in foreground bokeh");
                if(h>=1080) {
                    int low=255,high=0;
                    for(int y=-8;y<=8;y++) for(int x=-8;x<=8;x++) {
                        int value=pixels.getInt(4*((h/2+y)*w+(int)(w*.61)+x))&255;
                        low=Math.min(low,value);
                        high=Math.max(high,value);
                    }
                    check(high-low<12,"lattice in large highlights "+low+".."+high);
                }
            }
            case 4 -> { mild=side.x; check(mild<edge-.4,"partial clipping"); }
            case 5 -> {
                check(side.x<mild-.4 && side.x<.78*side.y,"tangential cat-eye");
                check(Math.abs(round-mid.x)<1,"clipped central highlights");
            }
            case 6 -> check(mid.x<sharp+1 && focused.x>4,"manual refocus");
            case GUIDES,8 -> check(Math.abs(mid.x-round)<1,"native guides or autofocus");
            case 9 -> check(mid.x>sharp+1 && mid.x<last-.4,"smooth autofocus transition");
            case 12 -> check(mid.x<sharp+1 && focused.x>4,"autofocus settled");
        }
        last=mid.x;
    }
}
