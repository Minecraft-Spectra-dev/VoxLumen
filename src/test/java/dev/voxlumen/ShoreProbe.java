package dev.voxlumen;

import net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.nio.ByteBuffer;
import static dev.voxlumen.Geometry.*;
import static dev.voxlumen.StormProbe.quad;
import static dev.voxlumen.WaterChecks.require;
import static org.lwjgl.vulkan.VK12.*;

/** Match the full optical path at the same wave phase and random ordinal.
 * Frame two seeds the ordinary refresh list. Other frames form pairs. */
final class ShoreProbe {
    static final int W=383,H=215,LIT=11,WET=LIT+4,SR=WET+4,RR=SR+2,BOUNDS=RR+4,RAIN=BOUNDS+4,OPEN=RAIN+2,HELD=OPEN+2,FRAMES=HELD+2,
            META_BYTES=16*((W+7)/8)*((H+7)/8);
    private static final Vec3 EYE=new Vec3(0,1.25,0);
    private final NativeTiles tiles=new NativeTiles();
    private final int[] reference=new int[W*H];
    private final int[] referenceInput=new int[W*H*8];
    private int completed;

    static boolean submerged(int f) {return f>=WET && f<SR;}
    static boolean holding(int f) {return f==7 || f==8 || (f>=RR+2 && f<BOUNDS) || (f>=BOUNDS+2 && f<RAIN) || f>=HELD;}
    private static boolean optimized(int f) {return f==1 || (f>=4 && (f&1)==0);}

    static void atlas(Gpu gpu,VkCommandBuffer cmd,StorageImage image) {
        var pixels=gpu.upload(16*16*4,Gpu.UPLOAD);
        gpu.later(pixels::close);
        // The two strips straddle the alpha cutoff. Ordinary test surfaces
        // continue sampling the opaque white texel at (0,0).
        for(int y=0;y<16;y++)for(int x=0;x<16;x++) {
            int alpha=x==4?71:x==5?72:x>=9 && x<=12 && y>6?0:255;
            pixels.mapped.putInt(0xffffff|(alpha<<24));
        }
        try(var s=MemoryStack.stackPush()) {
            var region=VkBufferImageCopy.calloc(1,s);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(16,16,1);
            vkCmdCopyBufferToImage(cmd,pixels.handle,image.image,VK_IMAGE_LAYOUT_GENERAL,region);
        }
    }

    int mesh(Frame frame,int f,WaterPass water,RenderSize size) {
        // Keep the original wave phase for the following SR and RR comparisons.
        int phase=f<3?0:(f-1-Math.clamp(f-LIT,0,SR-LIT))/2;
        var out=frame.dynamicUpload.mapped.clear();
        // A broad water sheet, a diffuse receiver and an object poking
        // out of the water. The submerged pane needs a second interface.
        boolean deep=f>=RR+2;
        boolean wet=submerged(f);
        Vec3 eye=wet?new Vec3(0,-.75,0):EYE;
        float sheet=-(float)eye.y;
        float floor=deep?-28:-3.25f;
        quad(out,0xff9bc8df,0,-99,floor,-99,-99,floor,4,99,floor,4,99,floor,-99);
        quad(out,0xff4a8e69,240<<12,1,-3,-9,4,-3,-9,4,2,-9,1,2,-9);
        quad(out,0xff654abf,GLASS|(15<<GLASS_COLOR),-3,-3.2f,-5,-1,-3.2f,-5,-1,-1.6f,-5,-3,-1.6f,-5);
        if(f==RR || f==RR+1) {
            // Compare individual shadows and the cached footprint on the
            // same emitter. Flip U and cross the diagonal between triangles.
            int first=out.position();
            quad(out,-1,CUTOUT|(4<<EMISSION)|(7<<12),-4,-3,-6,4,-3,-6,4,-1,-6,-4,-1,-6);
            for(int i=0;i<4;i++)out.putFloat(first+i*STRIDE+12,i==0||i==3?1:0)
                    .putFloat(first+i*STRIDE+16,i<2?0:1);
            // Two windings of a slanted flame. Mirror its atlas holes on the
            // reverse winding so the wrong side cannot silently cast a shadow.
            for(int side=0;side<2;side++)for(int i=0;i<4;i++) {
                int corner=side==0?i:3-i;
                float u=corner==0||corner==3?0:1,v=corner<2?0:1;
                out.putFloat(-2.85f+1.5f*u).putFloat(-2.75f+2.5f*v).putFloat(-4.875f+1.5f*u)
                        .putFloat(side==0?u:1-u).putFloat(v).putInt(-1)
                        .putInt(CUTOUT|FRONT_ONLY|(4<<EMISSION)|(8<<12));
            }
        }
        quad(out,0xffe4763f,GLASS|WATER|(240<<12),-96,sheet,-96,-96,sheet,3,96,sheet,3,96,sheet,-96);
        if(wet)quad(out,0xffede0aa,METAL,.5f,-2,-4,1.6f,-2,-4,1.6f,-.5f,-4,.5f,-.5f,-4);
        if(f>=HELD)quad(out,0xffcccccc,DYNAMIC|CUTOUT,
                -.38f,-.26f,-.5f,-.10f,-.26f,-.5f,-.10f,-.075f,-.5f,-.38f,-.075f,-.5f);
        int world=out.position()/QUAD;
        // The body is visible only in a secondary ray, the held item only
        // inside its projected first-person rectangle.
        // The hidden body blocks the blue lamps behind the camera for
        // the world actor on the left, but not for the item on the right.
        if(f>=HELD)quad(out,-1,DYNAMIC|CUTOUT,-3,-2,.5f,3,-2,.5f,3,2,.5f,-3,2,.5f);
        else quad(out,0xff4635cf,DYNAMIC|CUTOUT,-2.8f,-1,-7,-.6f,-1,-7,-.6f,1.3f,-7,-2.8f,1.3f,-7);
        if(holding(f))quad(out,f>=HELD?0xffcccccc:0xff142de8,DYNAMIC|HAND|CUTOUT|(f>=HELD?0:15<<EMISSION),
                .10f,-.26f,-.5f,.38f,-.26f,-.5f,.38f,-.075f,-.5f,.10f,-.075f,-.5f);

        var view=frame.sceneUpload.mapped;
        view.putInt(160,17+phase).putFloat(Frame.VIEW_BYTES-56,(float)eye.y);
        if(wet)view.putInt(Frame.MEDIUM_OFFSET,CameraMedium.WATER.ordinal());
        view.putFloat(Volumetrics.LIGHT,1).putFloat(Volumetrics.LIGHT+12,deep?0:1);
        if(deep)view.putFloat(Frame.SUN_OFFSET+4,-.48f);
        if(f>=WET+2)view.putFloat(176,.31f).putFloat(180,-.23f);
        if(f>=RAIN) {
            // Wet and sheltered columns share the same water surface.
            var weather=new WeatherRenderState();
            weather.radius=10;
            weather.intensity=1;
            for(int x=-10;x<=10;x++)for(int z=-10;z<=10;z++) {
                if(x>=-1 && x<=1)continue;
                weather.rainColumns.add(new ColumnInstance(x,z,0,11,0,0,0xf00000));
            }
            Weather.writeColumns(view,weather,EYE,40,.5f,0,true);
            frame.puddles=new PuddleMap.Snapshot();
            frame.puddles.radius=1;
        }
        // Preserve the wide-shadow rain pair. Narrow shadows keep the
        // direct light in the two-sample diffuse pass.
        if(f>=OPEN)view.putInt(Frame.FLAGS_OFFSET,(view.getInt(Frame.FLAGS_OFFSET)&~0x7ff)|2|(2<<8));
        View.writeShadows(view.position(Frame.SHADOW_OFFSET),f>=OPEN?4:67,100);
        view.position(Frame.HEADER);
        boolean changed=water.map.begin(eye.x,eye.y,eye.z);
        if(changed)WaterChecks.patch(water.map,false,false);
        water.prepare(frame,eye,size,8.+phase*.17,new Config.Water(true,105,100,100,2,100,85,125),
                changed,true,wet,null);
        if(wet)require(view.getFloat(Frame.WATER_OFFSET+28)==0,"Missing water surface");
        require(water.sun()!=deep && water.scatter()!=deep,"Unexpected shore lighting");
        if(f>=SR) {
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

    void schedule(Frame frame,int f,LightingWork work) {
        var view=frame.sceneUpload.mapped;
        work.enabled=optimized(f);
        if(submerged(f) && f>=WET+2)view.putFloat(92,1);
        if(f>=SR) {
            // Exercise both kinds of frame with the same water geometry:
            // a provider mesh in shallow water, ordinary terrain in deep water.
            view.putFloat(92,1);
            if(f==RR || f==RR+1)view.putInt(Frame.EFFECTS,view.getInt(Frame.EFFECTS)|DistantTerrain.RAY_MESH);
        }
        if(f>=LIT && !submerged(f)) {
            var lights=new LightSet();
            int count=f<LIT+2?1:8;
            for(int i=0;i<count;i++)
                lights.add(new Light(i-3.5f,i<4?-2:.6f,-6,2,1,.25f,.1f,0),0,0,0);
            if(f==RR || f==RR+1) {
                // Compare inline and batched shadows on the same sheet, pane,
                // reflected actor and indexed, coloured volume light field.
                // Simulate an unsubmitted roof on one side of the water.
                var roof=new SkyOcclusion();
                roof.locate(EYE);
                for(int j=0;j<SkyOcclusion.AREA;j++) {
                    roof.lowest[j]=roof.highest[j]=48;
                    if(j%SkyOcclusion.SIDE>=SkyOcclusion.RADIUS)roof.solid[j]=1<<(SkyOcclusion.RADIUS+1);
                }
                frame.skyOcclusion=roof;
                java.util.Arrays.fill(frame.readySections,0);
                view.putFloat(Frame.LENS+12,3);
                for(int i=0;i<64;i++)
                    lights.add(new Light(i%8-3.5f,(i>>3)*.75f-2,-4,.12f,.1f,.4f,1,0),0,0,0);
                view.putFloat(Volumetrics.AIR,.2f).putFloat(Volumetrics.AIR+4,48)
                        .putFloat(Volumetrics.LIGHT+4,1).putInt(Volumetrics.GRID+8,12);
            }
            if(f>=HELD)for(int i=0;i<64;i++)
                lights.add(new Light((i%8-3.5f)*.2f,((i>>3)-3.5f)*.2f,2,.25f,0,0,1,0),0,0,0);
            lights.write(view);
            lights.append(view);
            require(LightingWork.dense(view)==(f==RR || f==RR+1 || f>=HELD),"Shore light density");
            require((view.getInt(Frame.VIEW_BYTES-8)!=0)==(count==8 && f<OPEN),"Shore direct light routing "+f);
        }
        tiles.plan(view,frame.gpu.maxStorage);
        int flags=view.getInt(Frame.FLAGS_OFFSET);
        require(Kernels.openDiffuseRr(view,flags,Kernels.diffuseRr(view,flags))==(f>=OPEN),
                "Open RR shader selection "+f);
        int expected=f<2 || f>=LIT?NativeTiles.AIR_PRIMARY:f==2?NativeTiles.SEED:NativeTiles.REUSE;
        require((flags&expected)!=0 && ((flags&NativeTiles.SHORE)!=0)==(f!=2 && !submerged(f)),"Shore routing "+f);
        if(submerged(f))require(Kernels.diffuseNative(view,flags),"Expected integrated underwater path");
        if(f>=RR)require((flags&View.RR_MODE_BIT)!=0 && (flags&NativeTiles.TRACK)==0,"RR routing "+f);
        // Compare the same resolve and indirect work in both paths, with
        // fresh temporal samples and the same cached tile selection.
        if(f>=BOUNDS && f<RAIN) {
            // Keep the split active on both frames. Enlarge the hand bounds
            // over the whole shore, first with no hand BLAS, then with the item.
            if(optimized(f))view.putInt(Frame.VIEW_BYTES-16,W<<16).putInt(Frame.VIEW_BYTES-12,H<<16);
        } else if(!optimized(f))view.putInt(Frame.FLAGS_OFFSET,flags&~(NativeTiles.AIR_PRIMARY|NativeTiles.SHORE));
        view.putFloat(108,0);
        frame.skyPeriod=tiles.skyPeriod();
    }

    void verify(int f,ByteBuffer pixels,ByteBuffer marks,ByteBuffer inputs) {
        if(f==2)return;
        if(!optimized(f)) {
            pixels.asIntBuffer().get(reference);
            if(f>=RR)inputs.asIntBuffer().get(referenceInput);
            return;
        }
        if(f>=BOUNDS && f<RAIN) {
            require(pixels.asIntBuffer().equals(java.nio.IntBuffer.wrap(reference)),"Hand bounds changed the shore image "+f);
            require(inputs.asIntBuffer().equals(java.nio.IntBuffer.wrap(referenceInput)),"Hand bounds changed RR inputs "+f);
            int flags=inputs.getInt(16*((H/4)*W+W*7/10)+12);
            require(((flags&(1<<27))!=0)==holding(f),"Expected actual hand coverage at the waterline "+f);
        }
        if(submerged(f)) {
            int retries=marks.getInt(12);
            require(retries>0 && retries<META_BYTES/32,"Expected both split and full underwater tiles "+retries);
        }
        if(f>=RR)verifyInput(f,inputs,marks);
        if(f>=4 && f<LIT) {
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
            int channel=f>=HELD?color>>>16:color;
            require((channel&255)>((color>>>8)&255)+50,"Held item disappeared over water "+f+" / "+Integer.toHexString(color));
        }
        if(f==FRAMES-1)System.out.println("Shore PASS: "+(FRAMES/2)*W*H+" reference pixels, "+completed+" fully accelerated water tiles");
    }

    // Capture the two buffer inputs at the actual reconstruction boundary.
    // Return failure to exercise the first-frame fallback as well, without NGX.
    record Input(Kernels.Images image,Gpu.Buffer out) implements Upscaler {
        public RenderSize input(){return image.input;}
        public Backend backend(){return Backend.DLSS_RR;}
        public int jitterPhases(){return 1;}
        public boolean isRayReconstruction(){return true;}
        public boolean available(){return true;}
        public boolean active(){return false;}
        public String label(){return "RR input probe";}
        public StorageImage depthImage(){return null;}
        public StorageImage motionImage(){return null;}
        public void close(){}
        public boolean record(VkCommandBuffer cmd,Frame frame,View view,boolean reset) {
            int bytes=image.guides.bytes;
            Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT);
            Gpu.copy(cmd,image.samples,0,out,0,bytes);
            Gpu.copy(cmd,image.guides,0,out,bytes,bytes);
            Gpu.barrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT);
            return false;
        }
    }

    private void verifyInput(int f,ByteBuffer input,ByteBuffer marks) {
        int retry=marks.getInt(12),shore=marks.getInt(28);
        require(shore>128 && retry<shore,"No substantial RR water work "+shore+" / "+retry);
        int beds=0,longBeds=0,sky=0,wall=0,reflections=0,hands=0,actors=0;
        for(int p=0;p<W*H;p++) {
            int tag=input.getInt((W*H+p)*16+12),age=input.getInt(p*16+4)>>>16;
            int packed=input.getInt(p*16+12);
            if(f>=HELD && (packed&(1<<25))!=0) {
                float blue=Float.float16ToFloat(input.getShort((W*H+p)*16+4));
                if((packed&(1<<27))!=0 && blue>.4f)hands++;
                if((packed&(1<<27))==0 && blue<.2f)actors++;
            }
            if((tag>>>30)==3) {
                if((age&0x8000)!=0) {
                    beds++;
                    if((tag&16383)>24*512)longBeds++;
                }
                if((age&32767)==(Float.floatToFloat16(65000)&65535))reflections++;
            } else if((packed&(1<<24))!=0 && tag==0x3c000000 && age==0)sky++;
            else if(tag==(Float.floatToFloat16(.9f)<<16) && age==0)wall++;
            for(int lane=0;lane<8;lane++) {
                int index=p*4+(lane&3)+(lane<4?0:W*H*4);
                int a=referenceInput[index],b=input.getInt(index*4);
                if(a==b)continue;
                // A refracted distance can straddle a 1/512 block rounding boundary.
                // Keep the guide type, upper fields and long-range encoding exact.
                if(lane==7 && (a>>>30)==3 && (a>>>14)==(b>>>14)
                        && Math.max(a&16383,b&16383)<=24*512 && Math.abs((a&16383)-(b&16383))==1)continue;
                // Allow one FP16 step in light values, never in signed reflection age.
                if((lane<2 || (lane>=4 && lane<=6)) && Math.abs((a&65535)-(b&65535))<=1
                        && Math.abs((a>>>16)-(b>>>16))<=(lane==1?0:1))continue;
                throw new AssertionError("RR input "+f+" at "+p%W+","+p/W+" lane "+lane+
                        " full "+Integer.toHexString(a)+" split "+Integer.toHexString(b));
            }
        }
        if(f>=HELD)require(hands>1000 && actors>1000,"Missing lit hand or shadowed actor "+hands+" / "+actors);
        require(beds>1000 && reflections>1000 && sky>1000 && wall>100 && (f<RR+2 || longBeds>1000),
                "Missing RR guides "+beds+" / "+reflections+" / "+sky+" / "+wall+" / "+longBeds);
        System.out.printf("Shore RR %d: %d water tiles, %d retries, %d beds, %d long beds%n",f,shore,retry,beds,longBeds);
    }
}
