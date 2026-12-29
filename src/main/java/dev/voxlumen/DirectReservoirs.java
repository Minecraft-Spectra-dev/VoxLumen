package dev.voxlumen;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import static org.lwjgl.vulkan.VK12.*;

/** One plane and six disjoint light reservoirs per 2x2 receiver, double buffered. */
final class DirectReservoirs implements AutoCloseable {
    private final Gpu gpu;
    private final int bytes;
    private final float[] previous = new float[Frame.LIGHTS*8];
    private final int[] order=new int[Frame.LIGHTS];
    private final float[] hue=new float[Frame.LIGHTS];
    private Gpu.Buffer a, b;
    private int count, idle;
    private boolean failed, valid;
    boolean enabled = true, reuse = true;

    DirectReservoirs(Gpu gpu, RenderSize size) {
        this.gpu=gpu;
        bytes=Math.multiplyExact(Math.ceilDiv(size.width(),2)*Math.ceilDiv(size.height(),2),28);
    }

    // Indices only survive if all emitters remain in the same world position
    // and order. Hand motion and replacements invalidate the proposals.
    private boolean matches(ByteBuffer view, int lights) {
        boolean same=lights==count;
        count=lights;
        for(int i=0;i<lights*8;i++) {
            int field=i&7;
            float cur=view.getFloat(Frame.VIEW_BYTES+4*i);
            if(field<3) same &= Math.abs(cur+view.getFloat(96+4*field)-previous[i])<.001f;
            else same &= Float.floatToRawIntBits(cur)==Float.floatToRawIntBits(previous[i]);
            previous[i]=cur;
        }
        return same;
    }

    private static boolean denseFaces(ByteBuffer view,int lights) {
        int faces=0;
        for(int i=0;i<lights;i++)
            if((view.getInt(Frame.VIEW_BYTES+32*i+28)&63)!=0) faces++;
        return faces>=16;
    }

    // Sort just the candidate indices by hue. Keep scene order intact for
    // volumetric lighting, non-planar receivers and the adaptive tile cache.
    private void stratify(ByteBuffer view,int lights) {
        for(int i=0;i<lights;i++) {
            int p=Frame.VIEW_BYTES+32*i+16;
            float r=view.getFloat(p),g=view.getFloat(p+4),b=view.getFloat(p+8);
            hue[i]=(float)Math.atan2(1.73205f*(g-b),2*r-g-b);
            int j=i;
            while(j>0 && hue[order[j-1]]>hue[i]) {
                order[j]=order[j-1];
                j--;
            }
            order[j]=i;
        }
    }

    void plan(ByteBuffer view,boolean reset) {
        int flags=view.getInt(Frame.FLAGS_OFFSET);
        int lights=(int)view.getFloat(Frame.VIEW_BYTES-4);
        if(!enabled || failed || lights<24 || (flags&255)<2 || (flags&View.RR_MODE_BIT)!=0 ||
                view.getInt(Frame.PATH_DEPTH_OFFSET)<2 || (view.getInt(Frame.EFFECTS)&Frame.PROGRESSIVE)!=0 ||
                view.getFloat(Frame.SHADOW_OFFSET+8)<.03f || !denseFaces(view,lights)) {
            count=0;
            if(a!=null && ++idle>=64) retire();
            return;
        }
        if(a==null) {
            try {
                a=gpu.buffer(bytes+Frame.LIGHTS*4,Gpu.STORAGE|Gpu.COPY);
                b=gpu.buffer(bytes+Frame.LIGHTS*4,Gpu.STORAGE|Gpu.COPY);
            } catch(RuntimeException ex) {
                retire();
                failed=true;
                Config.LOG.warn("Direct light reuse unavailable, keeping existing sampler",ex);
                return;
            }
        }
        idle=0;
        valid=matches(view,lights) && reuse && !reset && view.getFloat(108)>0;
        if(!valid)stratify(view,lights);
        view.putInt(Frame.VIEW_BYTES-8,2);
    }

    void bind(VkCommandBuffer cmd,long layout,boolean active) {
        try(var s=MemoryStack.stackPush()) {
            if(!active) {
                vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,s.ints(0,0,0,0));
                return;
            }
            Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdUpdateBuffer(cmd,b.handle,0,s.ints(order));
            Gpu.barrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT);
            long read=valid?a.address:0, write=b.address;
            vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,
                    s.ints((int)read,(int)(read>>>32),(int)write,(int)(write>>>32)));
        }
        var old=a;
        a=b;
        b=old;
    }

    private void retire() {
        if(a!=null) gpu.later(a::close);
        if(b!=null) gpu.later(b::close);
        a=b=null;
    }

    @Override public void close() {
        if(a!=null) a.close();
        if(b!=null) b.close();
    }
}
