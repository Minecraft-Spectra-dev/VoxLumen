package dev.voxlumen;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import static org.lwjgl.vulkan.VK12.*;

/** One plane and six disjoint light reservoirs per 2x2 receiver, double buffered. */
final class DirectReservoirs implements AutoCloseable {
    private static final int MIN_LIGHTS=24; // Match the per-receiver gate in local.comp.
    private final Gpu gpu;
    private final int bytes;
    private ByteBuffer previous;
    private final int[] order=new int[Frame.LIGHTS];
    private final float[] hue=new float[Frame.LIGHTS];
    private Gpu.Buffer a, b;
    private int count, idle;
    private boolean failed, valid, indexed;
    boolean enabled = true, reuse = true;

    DirectReservoirs(Gpu gpu, RenderSize size) {
        this.gpu=gpu;
        bytes=Math.multiplyExact(Math.ceilDiv(size.width(),2)*Math.ceilDiv(size.height(),2),28);
    }

    // Indices only survive if all emitters remain in the same world position
    // and order. Hand motion and replacements invalidate the proposals.
    private boolean matches(ByteBuffer view, int base, int lights) {
        int bytes=lights*32;
        boolean same=lights==count;
        count=lights;
        if(previous==null || previous.capacity()<bytes)
            previous=ByteBuffer.allocate(Integer.highestOneBit(bytes-1)<<1).order(view.order());
        previous.limit(bytes);
        float dx=view.getFloat(96), dy=view.getFloat(100), dz=view.getFloat(104);
        // A stationary camera can compare the contiguous source table directly.
        // No walk over the section index or copy of unchanged emitters is needed.
        if(same && dx==0 && dy==0 && dz==0 && previous.mismatch(view.slice(base,bytes))<0)return true;
        for(int i=0;same && i<bytes;i+=32) {
            int p=base+i;
            same=Math.abs(view.getFloat(p)+dx-previous.getFloat(i))<.001f &&
                    Math.abs(view.getFloat(p+4)+dy-previous.getFloat(i+4))<.001f &&
                    Math.abs(view.getFloat(p+8)+dz-previous.getFloat(i+8))<.001f &&
                    view.getLong(p+12)==previous.getLong(i+12) &&
                    view.getLong(p+20)==previous.getLong(i+20) && view.getInt(p+28)==previous.getInt(i+28);
        }
        previous.put(0,view,base,bytes);
        return same;
    }

    private static boolean denseFaces(ByteBuffer view,int base,int lights) {
        int faces=0;
        for(int i=0;i<lights;i++)
            if((view.getInt(base+32*i+28)&63)!=0 && ++faces>=16)return true;
        return false;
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

    private void skip() {
        count=0;
        if(a!=null && ++idle>=64) retire();
    }

    void plan(ByteBuffer view,boolean reset) {
        int flags=view.getInt(Frame.FLAGS_OFFSET);
        // LightGrid stores every source before the phase vector and section table.
        // Its IDs differ from the nearest 64 entries in the fixed light list.
        int table=view.getInt(Frame.LIGHT_GRID), start=view.getInt(Frame.LIGHT_GRID+4);
        indexed=table!=0;
        int base=indexed?Frame.HEADER+16*start:Frame.VIEW_BYTES;
        int lights=indexed?(table-start-1)/2:(int)view.getFloat(Frame.VIEW_BYTES-4);
        if(!enabled || failed || lights<MIN_LIGHTS || (indexed?lights<=Frame.LIGHTS || lights>LightGrid.LIMIT:lights>Frame.LIGHTS) ||
                (flags&255)<2 || (flags&View.RR_MODE_BIT)!=0 ||
                view.getInt(Frame.PATH_DEPTH_OFFSET)<2 || (view.getInt(Frame.EFFECTS)&Frame.PROGRESSIVE)!=0 ||
                view.getFloat(Frame.SHADOW_OFFSET+8)<.03f || !denseFaces(view,base,lights)) {
            skip();
            return;
        }
        if(indexed && LightGrid.largestCell(view)<MIN_LIGHTS) {
            // Every receiver would take the ordinary local pass, including NRD.
            view.putInt(Frame.VIEW_BYTES-8,1);
            skip();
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
        valid=matches(view,base,lights) && reuse && !reset && view.getFloat(108)>0;
        if(!indexed && !valid)stratify(view,lights);
        view.putInt(Frame.VIEW_BYTES-8,2);
    }

    void bind(VkCommandBuffer cmd,long layout,boolean active) {
        try(var s=MemoryStack.stackPush()) {
            if(!active) {
                vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,s.ints(0,0,0,0));
                return;
            }
            if(!indexed) {
                Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT);
                vkCmdUpdateBuffer(cmd,b.handle,0,s.ints(order));
                Gpu.barrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT);
            }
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
        previous=null;
    }

    @Override public void close() {
        if(a!=null) a.close();
        if(b!=null) b.close();
    }
}
