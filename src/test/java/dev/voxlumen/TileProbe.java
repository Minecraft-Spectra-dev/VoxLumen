package dev.voxlumen;

import java.nio.ByteBuffer;

import static dev.voxlumen.Geometry.*;

/** A moving colored occluder on a fixed plane. Exercise odd edges, history
 * rotation, motion, disappearance and block replacement without screenshots. */
final class TileProbe {
    static final int PAN=45, PRIMARY=PAN+7, SUBMERGED=PRIMARY+8;
    static final int W=383, H=215, ANIMATED=SUBMERGED+10, DEEP=ANIMATED+7, FULL=DEEP+2, SWING=FULL+3, FRAMES=SWING+9;
    NativeTiles tiles=new NativeTiles();
    private double baseline;
    private int waterPairs;
    private final int[] reference=new int[W*H];

    private static int left(int frame) {
        if (frame<5 || frame>=27) return -100;
        return (frame*29)%(W+53)-53;
    }

    private static void quad(ByteBuffer out,float x0,float x1,float z,int rgba,int flags) {
        for(int i=0;i<4;i++) out.putFloat(i==0 || i==3 ? x0 : x1)
                .putFloat(i<2 ? -5 : 5).putFloat(z)
                .putFloat(0).putFloat(0).putInt(rgba).putInt(flags);
    }

    int mesh(Frame frame,int f) {
        var out=frame.dynamicUpload.mapped.clear();
        if(f>=SWING) {
            int step=f-SWING;
            if(step==0)tiles.reset();
            frame.worldQuads=0;
            var view=frame.sceneUpload.mapped;
            view.putFloat(108,step==0?0:1).putFloat(112,0).putFloat(116,0).putFloat(120,1);
            view.putFloat(Frame.SHADOW_OFFSET+12,1);
            quad(out,-9,9,-4,-1,0);
            // This occluder is deliberately absent from the primary mask.
            float x=(step&1)==0?-.56f:.08f;
            quad(out,x,x+.48f,-.4f,-1,DYNAMIC|CUTOUT);
            return 1;
        }
        if(f>=FULL) {
            frame.sceneUpload.mapped.putInt(Frame.FLAGS_OFFSET,2|((f==FULL?4:1)<<8))
                    .putInt(172,CameraMedium.WATER.ordinal()).putFloat(Frame.WATER_OFFSET+28,WaterContacts.DRY)
                    .putFloat(108,1).putFloat(124,0);
            frame.worldQuads=0;
            if(f==FULL+2) {
                // Distant sun-facing receivers can share a full 2x2 footprint.
                frame.sceneUpload.mapped.putFloat(124,1);
                quad(out,-9,9,-7,-1,0);
            } else quad(out,-9,9,-4,-1,f==FULL?0:METAL);
            return 1;
        }
        if(f>=DEEP) {
            // Valid history isolates the adaptive toggle from the first-frame fallback.
            frame.sceneUpload.mapped.putInt(Frame.EFFECTS,Frame.NO_ADAPTIVE)
                    .putInt(Frame.FLAGS_OFFSET,2|(1<<8)).putInt(172,CameraMedium.WATER.ordinal())
                    .putFloat(Frame.WATER_OFFSET+28,WaterContacts.DRY).putFloat(108,1).putFloat(124,0);
            frame.worldQuads=0;
            if(f==DEEP) {
                // Beyond the 88-block adaptive horizon even blue is below
                // the response threshold. A nearby emitter is still visible.
                quad(out,-120,120,-96,-1,0);
                quad(out,.1f,96,-90,-1,15<<EMISSION);
            } else {
                // Every diffuse ray that reaches the panel travels over 48
                // blocks, but the centre of the panel is inside the 72-block limit.
                quad(out,-9,9,-4,-1,0);
                quad(out,-96,96,52,-1,15<<EMISSION);
            }
            return 2;
        }
        if(f>=ANIMATED) {
            // Change only the material sample. Neither the light list nor the
            // geometry can tell the cache that the next atlas frame is visible.
            int phase=f-ANIMATED;
            if(phase==0) tiles.reset();
            frame.worldQuads=0;
            var view=frame.sceneUpload.mapped;
            view.putFloat(108,phase==0?0:1).putFloat(124,0);
            view.putInt(Frame.FLAGS_OFFSET,2|(1<<8)|Frame.VANILLA_FIRE|Frame.VANILLA_LAVA);
            int rgb=(phase&1)==0 ? 0xff0000ff : 0xff00ff00;
            quad(out,-4,-.8f,-2,rgb,CUTOUT|NETHER_PORTAL|(15<<EMISSION));
            quad(out,-.8f,.8f,-2,rgb,LAVA|(15<<EMISSION));
            quad(out,.8f,4,-2,rgb,CUTOUT|FLAME|(15<<EMISSION));
            quad(out,-7,7,-4,0xff000000,0);
            return 4;
        }
        boolean wet=f>=SUBMERGED;
        if(f>=PRIMARY && !wet)return primaryScene(frame,out,f-PRIMARY);
        frame.worldQuads=1;
        if(f>=PAN) {
            // All illumination on the back wall comes from behind the eye.
            // Translate by two near-plane pixels per frame. Include a cut
            // and a two-sample frame with a fresh set of directions.
            int step=f-(wet?SUBMERGED:PAN);
            var data=frame.sceneUpload.mapped;
            data.putFloat(96,2*4.8f/W).putFloat(108,step==0 || step==5?0:1).putFloat(124,0);
            if(step==6) data.putInt(Frame.FLAGS_OFFSET,2|(2<<8));
            if(wet) {
                // No surface above the camera. This isolates the attenuated
                // diffuse return from wave motion, the sun and the sky.
                data.putInt(172,CameraMedium.WATER.ordinal()).putFloat(Frame.WATER_OFFSET+28,WaterContacts.DRY);
                if(step<3)data.putFloat(96,0);
                if(step==7)data.putInt(Frame.EFFECTS,Frame.NO_ADAPTIVE);
                if(step==8)data.putInt(Frame.FLAGS_OFFSET,1|(1<<8));
                if(step==9) {
                    var lights=new LightSet();
                    lights.add(new Light(0,0,-7,1,1,1,1,0),0,0,0);
                    lights.write(data);
                }
            }
            int l=61-2*step;
            quad(out,(2f*l/W-1)*2.4f,(2f*(l+33)/W-1)*2.4f,-2,0xff0000ff,DYNAMIC|CUTOUT);
            // The odd edge splits a pair of parallel, but not coplanar, faces.
            quad(out,(2f*117/W-1)*3.6f,(2f*145/W-1)*3.6f,-3,0xff00ff00,0);
            quad(out,-9,9,-4,0xffff0000,0);
            quad(out,-96,96,.1f,0xffcccccc,9<<EMISSION);
            return 4;
        }
        frame.sceneUpload.mapped.putFloat(108,f==0 || f==35 ? 0:1);
        if (f==31) tiles.reset();
        int l=left(f);
        quad(out,(2f*l/W-1)*2.4f,(2f*(l+53)/W-1)*2.4f,-2,0xff0000ff,DYNAMIC|CUTOUT|(15<<EMISSION));
        quad(out,-9,9,-4,f<31?0xffff0000:0xff00ff00,15<<EMISSION);
        return 2;
    }

    private static int channel(int x,int step) {
        int l=61-2*step;
        return x>=l && x<l+33?0:x>=117 && x<145?8:16;
    }

    private void verifyMotion(int f,ByteBuffer pixels,ByteBuffer samples) {
        boolean wet=f>=SUBMERGED;
        int step=f-(wet?SUBMERGED:PAN);
        int skipped=0,lit=0,count=0;
        for(int y=0;y<H;y++)for(int x=0;x<W;x++) {
            int i=y*W+x, shift=channel(x,step), rgb=pixels.getInt(i*4)&0xffffff;
            if((rgb&~(255<<shift))!=0)throw new AssertionError("Pan silhouette "+f+" at "+x+","+y);
            if(x>=W*3/4) {
                lit+=rgb>>>16;
                count++;
            }
            if(samples.getInt(i*16)!=0xbc00)continue; // Half precision (-1, 0).
            skipped++;
            int dx=(x&~1)|(((y>>1)^f)&1),dy=(y&~1)|(((x>>1)^(f>>1))&1);
            if(shift==0 || dx>=W || dy>=H || shift!=channel(dx,step) || samples.getInt((dy*W+dx)*16)==0xbc00)
                throw new AssertionError("Invalid motion partner "+f+" at "+x+","+y);
        }
        double brightness=(double)lit/count;
        if(step==0)baseline=brightness;
        if(brightness<(wet?130:180) || ((!wet || step<=4) && Math.abs(brightness-baseline)>5))
            throw new AssertionError("Motion bounce brightness "+f+" "+brightness+" vs "+baseline);
        boolean adaptive=(step>0 && step<=4) || step==6;
        if(adaptive ? skipped<W*H*.4 || skipped>W*H*.5 : skipped!=0)
            throw new AssertionError("Unexpected motion irradiance count "+f+" "+skipped);
        if(wet)waterPairs+=skipped;
        if(f==ANIMATED-1)System.out.println("Submerged diffuse PASS: "+waterPairs+" of "+(5*W*H)+
                " shared receivers, cuts, 1/2 spp, disabled adaptive, standard filter and local lighting");
        if(f==PRIMARY-1)System.out.println("Native motion PASS: cuts, silhouettes, odd edges and 1/2 spp");
    }

    void verify(Frame frame,int f,ByteBuffer pixels,ByteBuffer samples) {
        if(f>=SWING) {
            int step=f-SWING;
            if(step>=3 && (frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)==0)
                throw new AssertionError("Self shadow did not exercise tile reuse");
            for(int y=H/2-12;y<=H/2+12;y++)for(int x=W/2-18;x<=W/2+18;x++) {
                if(Math.abs(x-W/2)<5)continue;
                boolean shadow=(x<W/2)==((step&1)==0);
                float visibility=Float.float16ToFloat(samples.getShort(16*(y*W+x)+6));
                if(visibility!=(shadow?0:1))throw new AssertionError("Player shadow at "+x+","+y+
                        " frame "+step+" visibility "+visibility);
            }
            if(f==FRAMES-1)System.out.println("First-person shadow PASS: moving and uncovered receivers");
            return;
        }
        if(f>=FULL) {
            int skipped=0;
            for(int i=0;i<W*H;i++)if(samples.getInt(i*16)==0xbc00)skipped++;
            if(f==FULL+2 ? skipped<W*H*.70 || skipped>W*H*.75 : skipped!=0)
                throw new AssertionError("Wrong full-rate or distant receiver count "+skipped+" at "+f);
            if(f==SWING-1)System.out.println("Submerged diffuse PASS: full-rate 4 spp, specular and distant receivers");
            return;
        }
        if(f>=DEEP) {
            int lit=0;
            int radius=f==DEEP?6:64;
            for(int y=H/2-radius;y<=H/2;y++)for(int x=W/2-radius;x<=W/2;x++) {
                int base=(y*W+x)*16;
                float depth=samples.getFloat(base+8);
                if(f==DEEP && !(depth>95 && depth<97))
                    throw new AssertionError("Truncated full-rate underwater primary "+depth);
                if((samples.getInt(base+4)&0x7fff)>0)lit++;
            }
            if(lit==0)throw new AssertionError("Missing full-rate submerged diffuse paths at "+f);
            if(f==FULL-1)System.out.println("Water range PASS: deep receivers and distant indirect emission");
            return;
        }
        if(f>=ANIMATED) {
            int step=f-ANIMATED, shift=(step&1)*8;
            if(step>=3 && (frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)==0)
                throw new AssertionError("Did not exercise animated tiles");
            for(int i=0;i<W*H;i++) {
                int rgb=pixels.getInt(i*4)&0xffffff;
                if(((rgb>>>shift)&255)<150 || (rgb&~(255<<shift))!=0)
                    throw new AssertionError("Stale animated tile at "+step+" pixel "+i%W+","+i/W+" rgb "+Integer.toHexString(rgb));
            }
            if(f==DEEP-1)System.out.println("Animated tiles PASS: Nether portal and vanilla fire/lava");
            return;
        }
        if((f>=PAN && f<PRIMARY) || f>=SUBMERGED){verifyMotion(f,pixels,samples);return;}
        int flags=frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET);
        if(f>=PRIMARY) {
            comparePrimary(flags,pixels,f-PRIMARY);
            return;
        }
        if((flags&NativeTiles.TRACK)==0 || ((flags&NativeTiles.REUSE)!=0)!=(f>=3 && (f<31 || f==34 || f>=38)))
            throw new AssertionError("Native cache invalidation at "+f+" flags "+flags);
        int l=left(f);
        for(int y=0;y<H;y++)for(int x=0;x<W;x++) {
            int c=pixels.getInt(4*(y*W+x));
            int channel=x>=l && x<l+53 ? 0 : f<31 ? 16:8;
            if(((c>>>channel)&255)<210 || (c&0xffffff&~(255<<channel))!=0)
                throw new AssertionError("Stale native tile frame "+f+" pixel "+x+","+y+" color "+Integer.toHexString(c));
        }
        if(f==PAN-1) System.out.println("Native cache PASS: "+(W*H*PAN)+" moving, uncovered and reset pixels");
    }

    private static void panel(ByteBuffer out,float x0,float x1,float z,int rgba,int flags) {
        for(int i=0;i<4;i++)out.putFloat(i==0 || i==3 ? x0 : x1)
                .putFloat(i<2?-5:5).putFloat(z).putFloat(0).putFloat(0)
                .putInt(rgba).putInt(cornerMaterial(flags,0xf0f04040,i));
    }

    // Render the exact same camera, random sequence and fresh history twice.
    // Exercise zero queued tiles, mixed optics and a completely full queue
    // with both a partial last 8x8 tile and a partial last dispatch batch.
    private int primaryScene(Frame frame,ByteBuffer out,int step) {
        tiles=(step&1)==0?null:new NativeTiles();
        var view=frame.sceneUpload.mapped;
        view.putFloat(108,0).putInt(160,17).putFloat(Frame.SHADOW_OFFSET+12,1);
        view.putFloat(Frame.VIEW_BYTES-56,70);
        frame.worldQuads=0;
        switch(step/2) {
            case 0 -> {
                panel(out,-3,2,-4,0xff70a3d4,0);
                panel(out,2,3,-4,0xffdfe95c,GLOW);
            }
            case 1 -> {
                panel(out,-9,9,-6,0xffb0beb0,0);
                panel(out,-2.1f,-.82f,-3,0xffa3abcd,GLASS|(15<<GLASS_COLOR));
                panel(out,-.36f,.47f,-3,0xff9a8f85,METAL);
                panel(out,.74f,1.38f,-2,0xff4aacf0,DYNAMIC|CUTOUT|(12<<EMISSION));
                panel(out,1.45f,1.8f,-2,0x00ffffff,DYNAMIC|CUTOUT);
            }
            case 2 -> panel(out,-6,6,-4,0xff8474e0,DYNAMIC|CUTOUT);
            case 3 -> {
                var lights=new LightSet();
                lights.add(new Light(-1,.5f,-1,4,1,.65f,.3f,0),0,0,0);
                lights.add(new Light(1,-1,-1,3,.25f,.7f,1,0),0,0,0);
                lights.write(view);
                panel(out,-7,7,-5,0xff979797,0);
                panel(out,-.9f,.9f,-2.5f,0xffe87f47,GLASS|(12<<GLASS_COLOR));
            }
            default -> throw new AssertionError("Unexpected primary probe step "+step);
        }
        return out.position()/QUAD;
    }

    private void comparePrimary(int flags,ByteBuffer pixels,int step) {
        boolean split=(step&1)!=0;
        if(((flags&NativeTiles.AIR_PRIMARY)!=0)!=split)
            throw new AssertionError("Primary shader selection at step "+step+" flags "+flags);
        for(int i=0;i<W*H;i++) {
            int c=pixels.getInt(4*i);
            if((c>>>24)!=255)throw new AssertionError("Missing primary pixel "+i);
            if(!split)reference[i]=c;
            else for(int s=0;s<24;s+=8) {
                int diff=((c>>>s)&255)-((reference[i]>>>s)&255);
                if(Math.abs(diff)>1)throw new AssertionError("Primary mismatch step "+step+
                        " pixel "+i%W+","+i/W+" expected "+Integer.toHexString(reference[i])+" got "+Integer.toHexString(c));
            }
        }
        if(step==7)System.out.println("Primary split PASS: "+(W*H*4)+" reference pixels, empty, mixed, full and locally lit");
    }
}
