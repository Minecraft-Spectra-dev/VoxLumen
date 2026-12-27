package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Locale;
import static dev.voxlumen.Geometry.*;

/** Compare actual linear-light path tracing after reconstruction and display mapping. */
final class IceProbe {
    static final int W=640,H=360,STILL=96,FRAMES=STILL+17;
    private static final int DRY=GLASS|ICE,WET=DRY|(56<<12),FROST=0xbeffb992;
    private static final int RED=0xff0000ff, GREEN=0xff00ff00, LIT=10<<EMISSION;
    private static final double[] last=new double[W*H];
    private static final double[] early=new double[2],late=new double[2],mean=new double[2];
    private static final int[] stillBottom=new int[W*H];
    private static double dry,shore;
    private static final int[] throughGlass=new int[3];

    private static void wall(ByteBuffer b,float left,float right,float y,float z,int color,int flags) {
        for(int k=0;k<4;k++) b.putFloat(k==0||k==3?left:right).putFloat(k<2?-y:y).putFloat(z)
                .putFloat(0).putFloat(0).putInt(color).putInt(flags);
    }
    private static void horizontal(ByteBuffer b,float y,float front,int flags) {
        for(int k=0;k<4;k++) b.putFloat(k==0||k==3?-40:40).putFloat(y).putFloat(k<2?front:-40)
                .putFloat(0).putFloat(0).putInt(FROST).putInt(flags);
    }
    static int mesh(Frame frame,int f,WaterPass water,RenderSize size) {
        var s=frame.sceneUpload.mapped;
        var b=frame.dynamicUpload.mapped.clear();
        s.putFloat(96,0).putFloat(108,f>0 && f<STILL?1:0);
        if(f<STILL) {
            // A snow wall lit by rare secondary hits. The left half is seen through
            // one block of ice. No moving lights, direct shadows or animated textures.
            s.putFloat(140,0).putFloat(128,.205f).putFloat(132,.205f).putFloat(136,.205f);
            wall(b,-6,6,4,-3,0xfff9f5f0,0);
            wall(b,-6,0,4,-.65f,FROST,DRY);
            wall(b,-6,0,4,-1.65f,FROST,DRY);
            wall(b,-.52f,.52f,.52f,.6f,0xffb0d4ff,LIT);
        } else {
            int i=f-STILL;
            s.putInt(164,1).putInt(172,(i<2?CameraMedium.ICE:CameraMedium.WATER).ordinal());
            if(i<2) {
                // Looking out from inside ice. Only the wet exit attenuates the red wall.
                wall(b,-5,5,.5f,-.4f,FROST,i==0?DRY:WET);
                wall(b,-30,30,30,-13,RED,LIT);
            } else if(i<4) {
                // Horizontal path from a one-block opening into a long frozen lake.
                wall(b,-5,5,.5f,-.5f,FROST,WET);
                horizontal(b,.5f,-.5f,DRY);
                horizontal(b,-.5f,-.5f,WET);
                wall(b,-40,40,5,-22,i==2?RED:GREEN,LIT);
            } else if(i<8) {
                // Only exposed water may follow the wave phase. The two bottom
                // faces below are two alternatives for the same location.
                var eye=net.minecraft.world.phys.Vec3.ZERO;
                var cfg=Config.parse(ProbeSettings.baseline());
                double time=i%2==0?0:3.75;
                View.writeAtmosphere(s.duplicate().order(s.order()).position(13*16),eye,time,cfg,false);
                water.prepare(frame,eye,size,time,cfg.water(),false,true,true,null);
                horizontal(b,.5f,0,i<6?WET:WATER|GLASS);
                if(i<6) horizontal(b,1.5f,0,DRY);
                wall(b,-20,0,20,-8,RED,LIT);
                wall(b,0,20,20,-8,GREEN,LIT);
            } else if(i<16) {
                // A red wall behind a window. Change the two media independently.
                int glass=GLASS|FULL_GLASS,wetGlass=glass|(63<<12);
                if(i==11)s.putInt(172,CameraMedium.AIR.ordinal());
                if(i==12||i==13)s.putInt(172,CameraMedium.GLASS.ordinal());
                if(i==14){
                    wall(b,-5,5,.5f,-.45f,FROST,WET);
                    wall(b,-5,5,.5f,-.85f,FROST,DRY|ICE_GLASS);
                }else if(i!=12 && i!=13)
                    wall(b,-5,5,.5f,-.65f,-1,i==11?glass:i==15?GLASS:wetGlass);
                wall(b,-5,5,.5f,-1.65f,-1,i==10||i==13?glass:i==15?GLASS:wetGlass);
                if(i==9){
                    int skin=GLASS|WATER|SEALED;
                    wall(b,-5,5,.5f,-.649f,-1,skin);
                    wall(b,-5,5,.5f,-1.651f,-1,skin);
                }
                wall(b,-30,30,30,-13,RED,LIT);
            } else {
                // Glass-water 90-degree corner seam: rays hitting just above the bottom glass face
                // must cross into underwater instead of skipping the bottom face inside BIAS.
                s.putInt(172,CameraMedium.AIR.ordinal());
                int glass=GLASS|FULL_GLASS,wetGlass=glass|(63<<12);
                // Vertical dry glass face z=-1, y in [-0.25, +1.0]
                for(int k=0;k<4;k++) b.putFloat(k==0||k==3?-5:5).putFloat(k<2?-.25f:1f).putFloat(-1f)
                        .putFloat(0).putFloat(0).putInt(-1).putInt(glass);
                // Wet bottom glass face y=-0.25, z in [-2.0, -1.0]
                for(int k=0;k<4;k++) b.putFloat(k==0||k==3?-5:5).putFloat(-.25f).putFloat(k<2?-1f:-2f)
                        .putFloat(0).putFloat(0).putInt(-1).putInt(wetGlass);
                // Wet back glass face z=-2, y in [-0.25, +1.0]
                for(int k=0;k<4;k++) b.putFloat(k==0||k==3?-5:5).putFloat(k<2?-.25f:1f).putFloat(-2f)
                        .putFloat(0).putFloat(0).putInt(-1).putInt(wetGlass);
                // Sealing vertical water lip z=-1, y in [-0.36, -0.25]
                for(int k=0;k<4;k++) b.putFloat(k==0||k==3?-5:5).putFloat(k<2?-.36f:-.25f).putFloat(-1f)
                        .putFloat(0).putFloat(0).putInt(-1).putInt(WATER|GLASS);
                // Water surface inside well y=-0.36, z in [-1.0, 0.0]
                for(int k=0;k<4;k++) b.putFloat(k==0||k==3?-5:5).putFloat(-.36f).putFloat(k<2?0f:-1f)
                        .putFloat(0).putFloat(0).putInt(-1).putInt(WATER|GLASS);
                // Underwater red backdrop behind the glass and water
                wall(b,-30,30,30,-13,RED,LIT);
            }
        }
        return b.position()/QUAD;
    }
    private static double luma(int p) {
        return .2126*(p&255)+.7152*(p>>8&255)+.0722*(p>>16&255);
    }
    private static void check(boolean ok,String message) {
        if(!ok) throw new AssertionError(message);
    }
    static void pixels(ByteBuffer b,int f,boolean sr) {
        if(f<STILL) {
            for(int side=0;side<2;side++) {
                int x0=112+side*272;
                double delta=0,energy=0;
                for(int y=120;y<240;y++) for(int x=x0;x<x0+144;x++) {
                    int k=y*W+x;
                    double value=luma(b.getInt(k*4));
                    delta+=Math.abs(value-last[k]);
                    last[k]=value;
                    energy+=value;
                }
                if(f>=4 && f<12) early[side]+=delta/(144*120*8);
                if(f>=STILL-32) {
                    late[side]+=delta/(144*120*32);
                    mean[side]+=energy/(144*120*32);
                }
                if(f==STILL-1) {
                    System.out.printf(Locale.ROOT,"%s mean=%.3f early=%.3f late=%.3f%n",
                            side==0?"ICE":"SNOW",mean[side],early[side],late[side]);
                    if(Integer.getInteger("voxlumen.filter",2)==2 && Integer.getInteger("voxlumen.paths",1)==1) {
                        if(side==0) {
                            check(mean[side]>15 && mean[side]<20,"Thin ice too opaque or washed out");
                            check(early[side]<1 && late[side]<.2,"Persistent noise behind ice");
                        } else {
                            check(mean[side]>45 && mean[side]<60,"Snow brightness");
                            check(early[side]<3.3 && late[side]<.30,"Slow snow convergence");
                        }
                    }
                }
            }
            return;
        }
        int i=f-STILL;
        int center=b.getInt(4*(W*H/2+W/2));
        System.out.printf("ICE scene %d center %08x%n",i,center);
        if(i==0) dry=center&255;
        if(i==1) check(dry>130 && (center&255)<dry-55,"Lost the medium at the wet exit");
        if(i==2) shore=luma(center);
        if(i==3) check(shore>35 && Math.abs(luma(center)-shore)<3,"Dark tunnel or repeated shore through thick ice");
        if(i==16) {
            int maxRed=0;
            for(int y=H/4;y<H*3/4;y++) maxRed=Math.max(maxRed,b.getInt(4*(W*y+W/2))&255);
            System.out.printf("ICE seam corner | max centerline red %d%n",maxRed);
            check(maxRed<145,"Glass-water corner seam leaked unabsorbed light (maxRed="+maxRed+")");
            return;
        }
        if(i>=8){
            for(int k=0;k<3;k++) {
                int red=b.getInt(4*(W*H/2+W/2+(k-1)*183))&255;
                if(i==8)throughGlass[k]=red;
                if(i==9)check(Math.abs(red-throughGlass[k])<4,"Duplicate layer changed submerged glass");
                if(i==10 || i==13)check(red>throughGlass[k]+55,"Dry side of the window remained underwater");
                else check(red<145,"Underwater transmission lost absorption at "+i+" column "+k);
            }
        }
        if(i>=4 && i<8 && !sr) {
            int changed=0;
            for(int k=0;k<W*H;k++) {
                int p=b.getInt(4*k);
                if(i%2==0) stillBottom[k]=p;
                else if(stillBottom[k]!=p) changed++;
            }
            if(i==5 || i==7) System.out.printf("ICE phase change: %d changed pixels (%s)%n",
                    changed,i==5?"ice":"water");
            if(i==5) check(changed==0,"Waves under the ice");
            if(i==7) check(changed>W,"The open-water control lost its waves");
        }
    }
}
