package dev.voxlumen;

import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;

/** Extract real client strikes independently of vanilla's short entity draw distance. */
public final class Lightning {
    public interface Source { Tracker vl$lightning(); }
    public interface Pulse { int vl$life(); }
    static final int LIMIT=4, COUNT=Weather.END-8, SIGNATURE=COUNT+4, STRIDE=48;
    private final Stroke[] strokes=new Stroke[LIMIT];
    private int count;

    private record Stroke(LightningPath path,Vec3 foot,float power) {}
    private static final class Tracked {
        final LightningBolt bolt;
        LightningPath path;
        Tracked(LightningBolt bolt) {this.bolt=bolt;}
    }
    public static final class Tracker {
        private final ArrayList<Tracked> active=new ArrayList<>();
        public void add(LightningBolt bolt) {active.add(new Tracked(bolt));}

        void extract(Lightning frame,Vec3 eye,float partial,Config.Clouds clouds,boolean hideFlash) {
            frame.count=0;
            if(active.isEmpty())return;
            active.removeIf(t->t.bolt.isRemoved());
            if(active.size()>LIMIT)active.sort(Comparator.comparingDouble(t->t.bolt.position().distanceToSqr(eye)));
            for(var tracked:active) {
                var bolt=tracked.bolt;
                float power=pulse(((Pulse)bolt).vl$life(),partial,hideFlash);
                if(power==0)continue;
                // The server supplies the strike point. The client changes seed on
                // each return stroke. A muted flash retains one quiet silhouette.
                long seed=hideFlash ? bolt.getId() : bolt.seed;
                double height=Math.clamp(clouds.height()+clouds.layerDepth()*.24-bolt.getY(),128.,4096.);
                if(tracked.path==null || tracked.path.seed!=seed || tracked.path.height!=height)
                    tracked.path=new LightningPath(seed,height);
                frame.add(tracked.path,bolt.position().subtract(eye),power);
                if(frame.count==LIMIT)break;
            }
        }
    }

    static float pulse(int life,float partial,boolean hideFlash) {
        if(hideFlash)return -1;
        float t=Math.clamp(partial,0,1);
        if(life>=2)return 1;
        if(life==1)return 1-.23f*t;
        if(life==0)return .77f-.62f*t;
        return life==-1 ? .15f*(1-t)*(1-t) : 0;
    }

    void add(LightningPath path,Vec3 foot,float power) {
        if(count<LIMIT)strokes[count++]=new Stroke(path,foot,power);
    }
    private static void point(ByteBuffer out,int offset,Vec3 p) {
        out.putFloat(offset,(float)p.x).putFloat(offset+4,(float)p.y).putFloat(offset+8,(float)p.z);
    }
    // Nodes follow the *used* instance records. Frames without lightning only
    // upload the small header and do not pay the worst-case tree transfer cost.
    void write(ByteBuffer out) {
        int signature=0;
        for(int i=0;i<count;i++) {
            Stroke s=strokes[i];
            int head=Weather.END+i*STRIDE;
            point(out,head,s.foot);
            out.putFloat(head+12,s.power);
            point(out,head+16,s.foot.add(s.path.crown));
            point(out,head+32,s.foot.add(s.path.lower));
            out.putInt(head+28,(out.position()-Frame.HEADER)/16);
            out.put(s.path.tree);
            out.putInt(head+44,(out.position()-Frame.HEADER)/16);
            signature=31*signature+Long.hashCode(s.path.seed);
        }
        out.putInt(COUNT,count).putInt(SIGNATURE,count==0?0:signature|1);
    }
}
