package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import java.util.Arrays;

/** Short-lived hits at the exact collision/fluid heights selected by vanilla.
 * No block scans or additional particles on the game thread. */
public final class RainImpacts {
    public interface Source { RainImpacts vl$rainImpacts(); }
    // At radius 10 vanilla attempts at most floor(441 * .225) hits per tick.
    private static final int CAPACITY=512, LIFE=4;
    private final int[] ticks=new int[CAPACITY],xs=new int[CAPACITY],zs=new int[CAPACITY];
    private final int[] heights=new int[CAPACITY],fractions=new int[CAPACITY];
    private int tick,next,count;

    public void advance() {
        tick++;
        while(count>0 && tick-ticks[(next-count)&(CAPACITY-1)]>=LIFE)count--;
    }
    public void drop(double x,double y,double z) {
        int i=next;
        next=(i+1)&(CAPACITY-1);
        count=Math.min(count+1,CAPACITY);
        ticks[i]=tick;
        xs[i]=(int)Math.floor(x);
        zs[i]=(int)Math.floor(z);
        heights[i]=(int)Math.round(y*128);
        fractions[i]=(int)((x-xs[i])*256) | (int)((z-zs[i])*256)<<8;
    }
    void capture(int[] out,Vec3 eye) {
        Arrays.fill(out,0);
        int x=(int)Math.floor(eye.x),y=(int)Math.floor(eye.y),z=(int)Math.floor(eye.z);
        // If hits overlap in one column keep the newest crown.
        for(int n=count;n>0;n--) {
            int i=(next-n)&(CAPACITY-1);
            int dx=xs[i]-x,dz=zs[i]-z,dy=heights[i]-128*y;
            if(Math.abs(dx)>Weather.RADIUS || Math.abs(dz)>Weather.RADIUS || dy< -2048 || dy>=2048)continue;
            int cell=(dz+Weather.RADIUS)*Weather.SIDE+dx+Weather.RADIUS;
            out[cell]=fractions[i] | (dy&4095)<<16 | (tick-ticks[i]+1)<<28;
        }
    }
}
