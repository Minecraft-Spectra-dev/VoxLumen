package dev.voxlumen;

import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;

import static dev.voxlumen.Geometry.*;
import static org.lwjgl.vulkan.VK12.*;

/** Compare an actual ray's FP32 running mean with a CPU sum of all its raw
 * samples. Probe the center ray and a static ray outside a moving occluder. */
final class ProgressiveProbe implements AutoCloseable {
    static final int W=81, H=49, STILL=192, SHADOW=STILL+16, REVEAL=SHADOW+STILL,
            MOVE=REVEAL+STILL, DIRECT=MOVE+4, FRAMES=DIRECT+4;
    private static final int CENTER=(H/2*W+W/2)*16;
    final NativeTiles tiles=new NativeTiles();
    private final Gpu.Buffer read;
    private double sum;
    private float min=Float.POSITIVE_INFINITY,max=0;
    private double partialSum;
    private int darkSamples,litSamples,first,second,frameIndex;

    ProgressiveProbe(Gpu gpu) { read=gpu.upload(80,Gpu.COPY); }

    private static void quad(ByteBuffer out,float x0,float x1,float y,float z,int color,int flags) {
        for(int i=0;i<4;i++)out.putFloat(i==0 || i==3?x0:x1).putFloat(i<2?-y:y).putFloat(z)
                .putFloat(0).putFloat(0).putInt(color).putInt(flags);
    }

    int mesh(Frame frame,int f) {
        frameIndex=f;
        int phase=f-STILL;
        var view=frame.sceneUpload.mapped;
        if(phase!=12 && phase!=13) view.putInt(Frame.EFFECTS,Frame.PROGRESSIVE);
        view.putFloat(Frame.EFFECTS+4,-1).putFloat(Frame.EFFECTS+24,-1).putFloat(Frame.EFFECTS+28,-1);
        if(f>=SHADOW)return shadowScene(frame,f);
        // Sun behind the diffuse receiver, no direct light on the center ray.
        view.putFloat(Frame.SUN_OFFSET+8,-.8f);
        if(phase>=8)view.putFloat(Frame.SUN_OFFSET+4,.15f);
        if(phase==10)view.putFloat(96,.001f);
        if(phase==6)tiles.reset();
        var out=frame.dynamicUpload.mapped.clear();
        quad(out,-9,9,6,-4,phase<4?0xffffffff:0xff0000ff,0);
        quad(out,1.4f,3.5f,1,-2,0xff0000ff,15<<EMISSION);
        if(phase==0 || phase==1)quad(out,-.6f,.6f,.6f,-2,0xff00ff00,DYNAMIC|CUTOUT|(15<<EMISSION));
        return out.position()/QUAD;
    }

    private static boolean exposed(int f) {
        return (f>=REVEAL && f<MOVE) || (f>=MOVE+2 && f<DIRECT) || f>=DIRECT+2;
    }

    // Neither blocker ever covers the primary rays. On the center ray an
    // actor hides the whole torch for 192 frames and then moves away. On
    // the left ray the disk always straddles the edge of a static blocker.
    private static int shadowScene(Frame frame,int f) {
        var view=frame.sceneUpload.mapped;
        view.putLong(Frame.SKY_OFFSET,0).putLong(Frame.SKY_OFFSET+8,0);
        view.putFloat(Frame.SUN_OFFSET+12,0).putFloat(96,f==MOVE?.01f:0);
        View.writeShadows(view.duplicate().order(view.order()).position(Frame.SHADOW_OFFSET),100,100);
        if(f>=DIRECT) {
            view.putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET,1<<8);
            if(f==DIRECT)view.putFloat(108,0);
        }
        float eye=f>=MOVE?.01f:0;
        var lights=new LightSet();
        lights.add(new Geometry.Light(1.5f-eye,0,-1,3,1,.72f,.46f,0),0,0,0);
        lights.write(view);
        var out=frame.dynamicUpload.mapped.clear();
        quad(out,-9-eye,9-eye,6,-4,-1,0);
        float edge=.5f*(1.5f-24*2*1.2f*4/W);
        quad(out,edge-eye,-.22f-eye,1.5f,-2.5f,0xff000000,0);
        float dx=exposed(f)?2.5f-eye:-eye;
        quad(out,.3f+dx,1.2f+dx,1.5f,-2.5f,0xff000000,DYNAMIC);
        return out.position()/QUAD;
    }

    void copy(VkCommandBuffer cmd,Kernels.Images image) {
        if(image.means==null)return;
        Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT);
        Gpu.copy(cmd,image.means,CENTER,read,0,16);
        Gpu.copy(cmd,image.means,CENTER-24*16,read,16,16);
        Gpu.copy(cmd,image.samples,CENTER,read,32,16);
        if(frameIndex>=SHADOW) {
            Gpu.copy(cmd,image.samples,CENTER-24*16,read,48,16);
            Gpu.copy(cmd,(frameIndex&1)!=0?image.historyA:image.historyB,CENTER,read,64,16);
        }
    }

    void verify(Frame frame,Kernels.Images image,int f,ByteBuffer pixels) {
        int phase=f-STILL;
        boolean off=phase==12 || phase==13;
        if((image.means==null)!=off)throw new AssertionError("Progressive allocation at "+f);
        if(off)return;
        if((frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET)&(NativeTiles.TRACK|NativeTiles.REUSE|NativeTiles.SEED))!=0)
            throw new AssertionError("Progressive sample reused a tile");
        var b=read.mapped;
        if(f>=SHADOW) {
            verifyShadows(f,b,pixels.getInt(0)&255);
            return;
        }
        int age=b.getInt(12)&0xffffff, expected=phase<0?f+1:phase<2?0:(phase&1)+1;
        if(age!=expected)throw new AssertionError("Progressive age "+age+" expected "+expected+" at "+f);
        if(phase<4 && (b.getInt(28)&0xffffff)!=f+1)throw new AssertionError("Unaffected pixel reset at "+f);
        if(phase<0) {
            float x=Float.float16ToFloat(b.getShort(32));
            sum+=x;
            max=Math.max(max,x);
            min=Math.min(min,x);
            if(!(Math.abs(b.getFloat(0)-sum/age)<.00002))
                throw new AssertionError("Incorrect progressive mean at "+f+": "+b.getFloat(0)+" expected "+sum/age);
            if(f==STILL-1) {
                if(!(max-min>.03))throw new AssertionError("Progressive rays repeated a fixed sample");
                double y=.96*sum/age;
                y=Math.min(1,y*(2.51*y+.03)/(y*(2.43*y+.59)+.14));
                double red=255*(y<.0031308?12.92*y:1.055*Math.pow(y,1/2.4)-.055);
                if(Math.abs((pixels.getInt(0)&255)-red)>2)throw new AssertionError("Output did not use progressive mean");
            }
        }
    }

    private void verifyShadows(int f,ByteBuffer b,int red) {
        int count=b.getInt(12)&0xffffff;
        int expected=f<REVEAL?f-SHADOW+1:f<MOVE?f-REVEAL+1:1+((f-MOVE)&1);
        if(count!=expected)throw new AssertionError("Shadow history "+count+" expected "+expected+" at "+f);
        if(count>=32) {
            int metadata=b.getInt(68)>>>16;
            if(metadata!=Math.min(127,count))throw new AssertionError("Invalid converged age or variance at "+f+": "+metadata);
        }
        if(f<MOVE) {
            int n=f-SHADOW+1;
            float x=Float.float16ToFloat(b.getShort(48));
            partialSum+=x;
            if(x<.01f)darkSamples++;
            if(x>.025f)litSamples++;
            if((b.getInt(28)&0xffffff)!=n || !(Math.abs(b.getFloat(16)-partialSum/n)<.00002))
                throw new AssertionError("Unstable accumulation at a stationary penumbra, frame "+f);
        }
        // Check the rendered result as well as the isolated FP32 mean.
        // The return to shadow at MOVE coincides with a small camera motion.
        if(exposed(f)?red<120:red>18)throw new AssertionError("Shadow lag at "+f+" red="+red);
        if(f==REVEAL)first=red;
        if(f==REVEAL+1)second=red;
        if(f==MOVE-1 && (Math.abs(red-first)>6 || Math.abs(red-second)>6 || darkSamples<32 || litSamples<32))
            throw new AssertionError("Fading shadow or missing penumbra: "+first+", "+second+", "+red+" / "+darkSamples+", "+litSamples);
        if(f==FRAMES-1)System.out.println("Progressive PASS: FP32 mean, skyless history, material, motion, lamp occlusion, static penumbra and mode changes");
    }

    @Override public void close() { read.close(); }
}
