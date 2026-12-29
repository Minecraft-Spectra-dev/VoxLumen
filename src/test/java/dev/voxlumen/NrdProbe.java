package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.vulkan.VK12.*;

/** Matched rare-bounce paths, material edges, camera pans and an emitter switch. */
final class NrdProbe {
    private static final int W=DenoiseProbe.W, H=DenoiseProbe.H;
    private static final int STILL=48, PAN=STILL+32, OFF=PAN+32, END=OFF+12;
    private static final int[] MODES={0,2,3,4};
    static final int FRAMES=END*MODES.length+3;
    private final double[] last=new double[W*H], times=new double[24];
    private double mean,delta,spatial,edge,lit,rawNoise,panDelta,linearNoise,rawDelta;
    private int requested;

    int mesh(Frame frame,int f) {
        int t=f%END;
        requested=f>=FRAMES-3 ? 3 : MODES[f/END];
        var view=frame.sceneUpload.mapped;
        int seq=t<STILL?t:t<PAN?DenoiseProbe.ENTITY_MOVE+t-STILL:
                t<OFF?DenoiseProbe.NOISY+t-PAN:DenoiseProbe.DARK+t-OFF;
        int quads=DenoiseProbe.mesh(frame,seq);
        view.putInt(160,t).putInt(Frame.FLAGS_OFFSET,(view.getInt(Frame.FLAGS_OFFSET)&~255)|requested);
        if(t==0 || t==STILL || t==PAN) view.putFloat(108,0);
        if(f==FRAMES-3) view.putInt(Frame.PATH_DEPTH_OFFSET,1);
        if(f==FRAMES-2) view.putInt(Frame.EFFECTS,view.getInt(Frame.EFFECTS)|Frame.PROGRESSIVE);
        return quads;
    }

    static double millis(Frame frame,FrameStats.Stage stage) {
        if(frame.timestamps==0) return Double.NaN;
        try(var s=MemoryStack.stackPush()) {
            var q=s.callocLong(2);
            Gpu.check(vkGetQueryPoolResults(frame.gpu.d,frame.timestamps,stage.ordinal(),2,q,8,
                    VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT),"probe timestamp");
            return ((q.get(1)-q.get(0))&(-1L >>> (64-frame.gpu.timeBits))) * frame.gpu.nsPerTick * 1e-6;
        }
    }

    private static void require(boolean ok,String message) {
        if(!ok) throw new AssertionError(message);
    }

    void verify(Frame frame,Kernels.Images image,ByteBuffer rgb,ByteBuffer irradiance,int f,boolean sr) {
        int t=f%END;
        boolean rr=image.isRayReconstruction();
        int expected=(rr && requested>=3 || f==FRAMES-3 || f==FRAMES-2)?2:requested;
        require(image.denoiser()==expected && (frame.sceneUpload.mapped.getInt(Frame.FLAGS_OFFSET)&255)==expected,
                "Expected "+expected+", got "+image.denoiserName()+" at frame "+f);
        if(f>=FRAMES-3) return;
        if(t==0) mean=delta=spatial=edge=lit=panDelta=linearNoise=0;
        double[] y=new double[W*H];
        for(int k=0;k<y.length;k++) {
            int c=rgb.getInt(4*k);
            y[k]=.2126*(c&255)+.7152*(c>>>8&255)+.0722*(c>>>16&255);
        }
        double avg=0;
        for(int j=H/2-48;j<H/2+48;j++) for(int i=W/2-60;i<W/2+60;i++) {
            int k=j*W+i;
            avg+=y[k]/(96*120);
            if(t>=24 && t<STILL) {
                spatial+=Math.abs(y[k]-.25*(y[k+1]+y[k-1]+y[k-W]+y[k+W]))/(96*120*24);
                delta+=Math.abs(y[k]-last[k])/(96*120*24);
            }
            if(t>=PAN-12 && t<PAN && Math.abs(i-W/2)<30 && Math.abs(j-H/2)<30)
                panDelta+=Math.abs(y[k]-last[k+1])/(59*59*12);
        }
        if(t>=24 && t<STILL) {
            mean+=avg/24;
            times[t-24]=millis(frame,FrameStats.Stage.RESOLVE);
            // Compare the same signal before temporal upscalers apply their
            // own filtering, tone mapping and 8-bit quantization.
            if(irradiance!=null) {
                int w=image.input.width(), h=image.input.height();
                for(int j=h/2-32;j<h/2+32;j++) for(int i=w/2-40;i<w/2+40;i++) {
                    int k=16*(j*w+i);
                    double v=Float.float16ToFloat(irradiance.getShort(k));
                    double adjacent=Float.float16ToFloat(irradiance.getShort(k+16));
                    require(Double.isFinite(v) && v>=0,"Invalid HDR irradiance");
                    linearNoise+=Math.abs(v-adjacent)/(64*80*24);
                }
            }
            for(int x=170;x<200;x++) edge+=Math.abs(y[W*180+x+1]-y[W*180+x])/(30*24);
        }
        if(t==OFF-1) lit=avg;
        if(t==END-1) {
            Arrays.sort(times);
            System.out.printf(Locale.ROOT,"DENOISER %s requested=%d mean=%.3f spatial=%.4f delta=%.4f edge=%.2f pan=%.3f light=%.2f -> %.2f resolveMedian=%.4f ms%n",
                    image.denoiserName(),requested,mean,spatial,delta,edge,panDelta,lit,avg,times[12]);
            if(!rr) System.out.printf(Locale.ROOT,"Linear irradiance noise %.6f%n",linearNoise);
            if(requested==0) { rawNoise=linearNoise; rawDelta=delta; }
            require(mean>1 && mean<200 && edge>1,"Empty output or missing albedo edges");
            require(lit>avg+2,"Light persisted after switch");
            if(!rr && requested>=3) {
                require(linearNoise<rawNoise*.2 && delta<rawDelta*.8,"No reduction in diffuse noise");
                if(!sr) require(Math.abs(avg-mean)<4,"Stale local illumination");
                require(panDelta<8,"Unstable motion");
            }
        }
        System.arraycopy(y,0,last,0,y.length);
    }
}
