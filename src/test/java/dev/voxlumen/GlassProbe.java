package dev.voxlumen;

import java.nio.ByteBuffer;
import static dev.voxlumen.Geometry.*;

/** Except for the split view, only the light-to-wall path crosses glass. */
final class GlassProbe {
    private enum Shot { OPEN, CLEAR, RED, PANE_PCF, OFF, STACK, SOLID, TINTED, POINT, FACE,
                        JOIN_RED, JOIN_TINTED, JOIN_PAIR, SPLIT_VIEW,
                        BOUNCE_CLEAR, BOUNCE_RED, BOUNCE_TINTED, BOUNCE_JOIN }
    static final int FRAMES=Shot.values().length;
    private static double red,green,blue;

    private static void wall(ByteBuffer b,float z,float left,int color,int material) {
        wall(b,z,left,5,color,material);
    }
    private static void wall(ByteBuffer b,float z,float left,float right,int color,int material) {
        for(int i=0;i<4;i++)b.putFloat(i==0 || i==3?left:right).putFloat(i<2?-4:4).putFloat(z)
                .putFloat(0).putFloat(0).putInt(color).putInt(material);
    }
    private static void behindEye(ByteBuffer b,float z,int color,int material) {
        for(int i=0;i<4;i++)b.putFloat(i==0 || i==3?-96:96).putFloat(i<2?-96:96).putFloat(z)
                .putFloat(0).putFloat(0).putInt(color).putInt(material);
    }
    static int mesh(Frame frame,int index) {
        Shot shot=Shot.values()[index];
        boolean lamp=shot==Shot.POINT || shot==Shot.FACE;
        boolean soft=shot==Shot.PANE_PCF || lamp;
        ByteBuffer s=frame.sceneUpload.mapped;
        s.putFloat(108,0).putFloat(112,.6f).putFloat(116,(float)Math.sqrt(.28)).putFloat(120,.6f)
                .putFloat(124,1).putFloat(140,lamp?0:1).putInt(164,1)
                .putInt(Frame.FLAGS_OFFSET,(1<<8)|(lamp?1<<16:0))
                .putFloat(13*16,Config.ToneMap.LINEAR.ordinal())
                .putFloat(Frame.EFFECTS+44,shot==Shot.OFF?-1:0);
        View.writeShadows(s.duplicate().order(s.order()).position(Frame.SHADOW_OFFSET),soft?100:0,soft?100:0);
        var b=frame.dynamicUpload.mapped.clear();
        wall(b,-4,-5,shot==Shot.SPLIT_VIEW?0xff000000:0xff969696,0);
        if(shot==Shot.SPLIT_VIEW) {
            // The same optical thickness: continuous red on the left,
            // clear-red-clear on the right. The two edges should align.
            s.putFloat(140,0);
            wall(b,-3.9f,-5,-.85f,0xff888888,10<<EMISSION);
            wall(b,-3.9f,.85f,0xff888888,10<<EMISSION);
            wall(b,.5f,-5,0xff000000,0);
            int red=FULL_GLASS|glass("red_stained_glass");
            wall(b,-3.5f,-5,0,-1,red);
            wall(b,-.5f,-5,0,-1,red);
            var stack=TerrainProbe.glassStack(true,"glass","red_stained_glass","glass");
            for(int i=0;i<stack.length;i++)wall(b,-3.5f+(i+1)/2,0,-1,stack[i]);
        } else if(shot==Shot.JOIN_RED || shot==Shot.JOIN_TINTED || shot==Shot.JOIN_PAIR) {
            var stack=shot==Shot.JOIN_PAIR?TerrainProbe.glassStack(true,"blue_stained_glass","red_stained_glass"):
                    TerrainProbe.glassStack(false,"glass",shot==Shot.JOIN_RED?"red_stained_glass":"tinted_glass","glass");
            for(int i=0;i<stack.length;i++)wall(b,-3.5f+(i+1)/2,.25f,-1,stack[i]);
        } else if(shot.ordinal()>=Shot.BOUNCE_CLEAR.ordinal()) {
            // A uniform emitter behind the eye can be reached only by the
            // diffuse paths. The synthetic atlas is white even for red glass.
            s.putInt(160,0).putInt(164,2).putInt(Frame.FLAGS_OFFSET,(4<<8)|(1<<16)).putFloat(140,0);
            int flags=FULL_GLASS|switch(shot) {
                case BOUNCE_RED -> glass("block/red_stained_glass");
                case BOUNCE_TINTED -> glass("block/tinted_glass");
                default -> GLASS;
            };
            if(shot==Shot.BOUNCE_JOIN) {
                var stack=TerrainProbe.glassStack(false,"glass","red_stained_glass","glass");
                for(int i=0;i<stack.length;i++)behindEye(b,.5f+(i+1)/2,-1,stack[i]);
            } else {
                behindEye(b,.5f,-1,flags);
                behindEye(b,1.5f,-1,flags);
            }
            behindEye(b,4,0xff888888,10<<EMISSION);
        } else if(shot!=Shot.OPEN) {
            int flags=switch(shot) {
                case CLEAR -> GLASS|FULL_GLASS;
                case TINTED -> glass("block/tinted_glass")|FULL_GLASS;
                case PANE_PCF -> glass("block/red_stained_glass_pane_top");
                case POINT, FACE -> glass("block/blue_stained_glass");
                default -> glass("block/red_stained_glass")|FULL_GLASS;
            };
            float span=(flags&FULL_GLASS)==0?.125f:1;
            wall(b,-2-span/2,.5f,-1,flags);
            wall(b,-2+span/2,.5f,-1,flags);
            if(shot==Shot.STACK) {
                int second=glass("block/blue_stained_glass");
                wall(b,-1.25f,.5f,-1,second);
                wall(b,-1.125f,.5f,-1,second);
            }
            if(shot==Shot.SOLID)wall(b,-1.25f,.5f,-1,CUTOUT);
        }
        var lights=new LightSet();
        if(lamp)lights.add(new Light(3.5f,.5f,.5f,28,1,1,1,shot==Shot.FACE?16:0),0,0,-1.5f,0);
        lights.write(s);
        return b.position()/QUAD;
    }
    private static double linear(int channel) {
        double v=(channel&255)/255.;
        return v<=.04045?v/12.92:Math.pow((v+.055)/1.055,2.4);
    }
    static void pixels(ByteBuffer image,int index) {
        Shot shot=Shot.values()[index];
        int pixel=image.getInt(4*(108*384+192));
        double r=linear(pixel),g=linear(pixel>>8),b=linear(pixel>>16);
        System.out.printf("Glass %-10s | linear RGB %.5f %.5f %.5f%n",shot,r,g,b);
        boolean ok=switch(shot) {
            case OPEN, BOUNCE_CLEAR -> {
                red=r;green=g;blue=b;
                yield Math.min(r,Math.min(g,b))>.1;
            }
            case CLEAR, OFF -> Math.max(Math.abs(r-red),Math.max(Math.abs(g-green),Math.abs(b-blue)))<.01;
            case RED, PANE_PCF, JOIN_RED, BOUNCE_RED, BOUNCE_JOIN -> Math.abs(r/red-.85*.85)<.045 && Math.abs(g/green-.18*.18)<.012
                    && Math.abs(b/blue-.15*.15)<.012;
            case STACK, JOIN_PAIR -> Math.abs(r/red-.0416)<.008 && g/green<.009 && Math.abs(b/blue-.0163)<.006;
            case SOLID, TINTED, JOIN_TINTED, BOUNCE_TINTED -> Math.max(r,Math.max(g,b))<.001;
            case POINT, FACE -> b>.02 && b>g*4 && b>r*7;
            case SPLIT_VIEW -> {
                int edgeL=-1,edgeR=-1;
                for(int i=0;i<96;i++) {
                    int left=image.getInt(4*(108*384+191-i)),right=image.getInt(4*(108*384+192+i));
                    if(edgeL<0 && (left&255)>100)edgeL=i;
                    if(edgeR<0 && (right&255)>100)edgeR=i;
                    if(i==72 && ((right&255)<(right>>8&255)+20 || Math.abs((right&255)-(left&255))>3))
                        throw new AssertionError("Lost window dye or reflected twice");
                }
                yield edgeL>20 && Math.abs(edgeL-edgeR)<=1;
            }
        };
        if(!ok)throw new AssertionError("Glass shadow transmission: "+shot);
    }
}
