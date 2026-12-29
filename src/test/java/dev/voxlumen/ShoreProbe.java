package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.quad;
import static dev.voxlumen.WaterChecks.require;

/** Match the full optical path at the same wave phase and random ordinal.
 * Frame two seeds the ordinary refresh list. Other frames form pairs. */
final class ShoreProbe {
    static final int W=383,H=215,FRAMES=13,META_BYTES=16*((W+7)/8)*((H+7)/8);
    private static final Vec3 EYE=new Vec3(0,1.25,0);
    private final NativeTiles tiles=new NativeTiles();
    private final int[] reference=new int[W*H];
    private int completed;

    static boolean holding(int f) {return f==7 || f==8;}
    private static boolean optimized(int f) {return f==1 || (f>=4 && (f&1)==0);}

    int mesh(Frame frame,int f,WaterPass water,RenderSize size) {
        int phase=f<3?0:(f-1)/2;
        var out=frame.dynamicUpload.mapped.clear();
        // A broad water sheet, a diffuse receiver and an object poking
        // out of the water. The submerged pane needs a second interface.
        quad(out,0xff9bc8df,0,-99,-3.25f,-99,-99,-3.25f,4,99,-3.25f,4,99,-3.25f,-99);
        quad(out,0xffe4763f,GLASS|WATER|(240<<12),-96,-1.25f,-96,-96,-1.25f,3,96,-1.25f,3,96,-1.25f,-96);
        quad(out,0xff4a8e69,240<<12,1,-3,-9,4,-3,-9,4,2,-9,1,2,-9);
        quad(out,0xff654abf,GLASS|(15<<GLASS_COLOR),-3,-3.2f,-5,-1,-3.2f,-5,-1,-1.6f,-5,-3,-1.6f,-5);
        int world=out.position()/QUAD;
        // The body is visible only in a secondary ray, the held item only
        // inside its projected first-person rectangle.
        quad(out,0xff4635cf,DYNAMIC|CUTOUT,-2.8f,-1,-7,-.6f,-1,-7,-.6f,1.3f,-7,-2.8f,1.3f,-7);
        if(holding(f))quad(out,0xff142de8,DYNAMIC|HAND|CUTOUT|(15<<EMISSION),
                .10f,-.26f,-.5f,.38f,-.26f,-.5f,.38f,-.075f,-.5f,.10f,-.075f,-.5f);

        var view=frame.sceneUpload.mapped;
        view.putInt(160,17+phase).putFloat(Frame.VIEW_BYTES-56,(float)EYE.y);
        view.putFloat(Volumetrics.LIGHT,1).putFloat(Volumetrics.LIGHT+12,1);
        View.writeShadows(view.position(Frame.SHADOW_OFFSET),67,100);
        view.position(Frame.HEADER);
        boolean changed=water.map.begin(EYE.x,EYE.y,EYE.z);
        if(changed)WaterChecks.patch(water.map,false,false);
        water.prepare(frame,EYE,size,8.+phase*.17,new Config.Water(true,105,100,100,2,100,85,125),
                changed,true,false,null);
        require(water.sun() && water.scatter(),"Inactive shore lighting");
        if(f>=11) {
            // Cut a dry opening through several water tiles, including a
            // mixed edge. The SR pass must agree with full optical clipping.
            int start=out.position();
            quad(out,-1,0,-.85f,-1,-4,-.85f,-1,-3,.85f,-1,-3,.85f,-1,-4);
            var masks=new BoatMasks();
            masks.add(out,start,new org.joml.Matrix4f());
            out.position(start);
            water.clipBoats(frame,masks);
            require((view.getInt(Frame.WATER_OFFSET)&WaterPass.BOATS)!=0,"Missing shore hull");
        }
        frame.worldQuads=0;
        return world;
    }

    void schedule(Frame frame,int f) {
        var view=frame.sceneUpload.mapped;
        if(f>=11) {
            // Compare the SR input before reconstruction. Only advertise
            // the ray mask, with no provider geometry in this water scene.
            view.putFloat(92,1).putInt(Frame.EFFECTS,view.getInt(Frame.EFFECTS)|DistantTerrain.RAY_MESH);
            var lights=new LightSet();
            for(int i=0;i<8;i++)
                lights.add(new Light(i-3.5f,i<4?-2:.6f,-6,2,1,.25f,.1f,0),0,0,0);
            lights.write(view);
            lights.append(view);
            require(view.getInt(Frame.VIEW_BYTES-8)!=0,"Dense shore lighting");
        }
        tiles.plan(view,frame.gpu.maxStorage);
        int flags=view.getInt(Frame.FLAGS_OFFSET);
        int expected=f<2 || f>=11?NativeTiles.AIR_PRIMARY:f==2?NativeTiles.SEED:NativeTiles.REUSE;
        require((flags&expected)!=0 && ((flags&NativeTiles.SHORE)!=0)==(f!=2),"Shore routing "+f);
        // Compare the same resolve and indirect work in both paths, with
        // fresh temporal samples and the same cached tile selection.
        if(!optimized(f))view.putInt(Frame.FLAGS_OFFSET,flags&~(NativeTiles.AIR_PRIMARY|NativeTiles.SHORE));
        view.putFloat(108,0);
        frame.skyPeriod=tiles.skyPeriod();
    }

    void verify(int f,ByteBuffer pixels,ByteBuffer marks) {
        if(f==2)return;
        if(!optimized(f)) {
            pixels.asIntBuffer().get(reference);
            return;
        }
        if(f>=4 && f<11) {
            // Full water hits include a positive depth. Only the specialized
            // path can produce a live water tile with zero depth metadata.
            int fast=0;
            for(int i=4;i<META_BYTES;i+=16)if(marks.getInt(i)==0x40000000)fast++;
            require(fast>32,"No substantial shore work at frame "+f+" ("+fast+" tiles)");
            completed+=fast;
        }
        for(int i=0;i<W*H;i++) {
            int rgb=pixels.getInt(i*4);
            require((rgb>>>24)==255,"Missing shore pixel");
            for(int shift=0;shift<24;shift+=8) {
                int delta=((rgb>>>shift)&255)-((reference[i]>>>shift)&255);
                if(Math.abs(delta)>1)throw new AssertionError("Shore mismatch frame "+f+" at "+i%W+","+i/W+
                        " full "+Integer.toHexString(reference[i])+" split "+Integer.toHexString(rgb));
            }
        }
        if(holding(f)) {
            int color=pixels.getInt(4*((H/4)*W+W*7/10));
            require((color&255)>((color>>>8)&255)+50,"Held item disappeared over water");
        }
        if(f==FRAMES-1)System.out.println("Shore PASS: "+6*W*H+" reference pixels, "+completed+" fully accelerated water tiles");
    }
}
