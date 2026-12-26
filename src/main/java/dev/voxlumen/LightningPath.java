package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.SplittableRandom;

/** One immutable, world-space discharge per vanilla seed. Coordinates are relative
 * to the strike so even a filament at the world border retains its fine bends. */
final class LightningPath {
    // Up to twelve doubling height intervals, each with a 16-segment trunk,
    // three 16+8+4 segment forks, and five short streamers at ground level.
    // Up to three fine segments on a long span.
    static final int MAX_BYTES=(2*3*(12*100+5*8)-1)*32;
    final byte[] tree;
    final Vec3 crown,lower;
    final long seed;
    final double height;

    private record Line(Vec3 a,Vec3 b,float power,float radius) {
        double center(int axis) { return axis==0?a.x+b.x : axis==1?a.y+b.y : a.z+b.z; }
    }

    LightningPath(long seed,double height) {
        this.seed=seed;
        this.height=Math.clamp(height,128.,4096.);
        var random=new SplittableRandom(seed);
        var lines=new ArrayList<Line>();
        Vec3 foot=Vec3.ZERO,light=foot;
        double bearing=random.nextDouble(2*Math.PI);
        for(int level=2;foot.y<this.height;level*=2) {
            double next=Math.min(level,this.height);
            double dy=next-foot.y;
            bearing+=random.nextDouble(-2.7,2.7);
            double offset=random.nextDouble(.14,.62)*dy;
            var end=new Vec3(foot.x+offset*Math.cos(bearing),next,foot.z+offset*Math.sin(bearing));
            int start=lines.size();
            split(lines,random,foot,end,4,1,1,.183);
            if(level==4)light=end;
            // Side channels leave an actual joint, then fade toward their tips.
            // Each altitude octave gets its own scale of leaders and fine twigs.
            int forks=level<8?2:3;
            for(int k=0;k<forks;k++) {
                Vec3 at=lines.get(start+k*5+random.nextInt(1,6)).a;
                double yaw=bearing+k*2.4+random.nextDouble(-1.,1.);
                double reach=Math.min(174,at.y*random.nextDouble(.26,1.15));
                double drop=Math.min(at.y*.86,reach*random.nextDouble(.26,1.28));
                var tip=at.add(Math.cos(yaw)*reach,-drop,Math.sin(yaw)*reach);
                float power=(float)random.nextDouble(.12,.50);
                int branch=lines.size();
                split(lines,random,at,tip,4,power,.012f,.20);
                Vec3 joint=lines.get(branch+random.nextInt(4,12)).a;
                yaw+=random.nextBoolean()?1.14:-1.14;
                double fork=reach*random.nextDouble(.18,.43);
                var twig=joint.add(Math.cos(yaw)*fork,-Math.min(.67*joint.y,fork*.64),Math.sin(yaw)*fork);
                split(lines,random,joint,twig,3,power*.43f,.006f,.21);
                Vec3 pin=lines.get(branch+random.nextInt(2,15)).a;
                var spur=pin.add(Math.cos(yaw-2)*fork*.59,-Math.min(.49*pin.y,fork*.32),Math.sin(yaw-2)*fork*.59);
                split(lines,random,pin,spur,2,power*.29f,.005f,.23);
            }
            foot=end;
        }
        for(int i=0;i<5;i++) {
            double yaw=i*1.257+random.nextDouble(),r=random.nextDouble(.29,1.18);
            var end=new Vec3(Math.cos(yaw)*r,random.nextDouble(.38,1.9),Math.sin(yaw)*r);
            split(lines,random,Vec3.ZERO,end,3,.245f,.006f,.225);
        }
        lower=light;
        crown=foot;
        // Retain fine kinks on long leaders. Do this after branching so that
        // the large-scale silhouette never depends on the subdivision budget.
        var fine=new ArrayList<Line>(2*lines.size());
        for(var line:lines) {
            double len=line.a.distanceTo(line.b);
            int steps=len<.24?1 : len<.86?2:3;
            Vec3 previous=line.a;
            for(int i=1;i<=steps;i++) {
                double r=.17*len/steps;
                Vec3 next=i==steps ? line.b : line.a.lerp(line.b,i/(double)steps)
                        .add(random.nextDouble(-r,r),random.nextDouble(-r,r),random.nextDouble(-r,r));
                fine.add(new Line(previous,next,line.power,line.radius));
                previous=next;
            }
        }
        tree=new byte[(2*fine.size()-1)*32];
        var out=ByteBuffer.wrap(tree).order(ByteOrder.nativeOrder());
        writeTree(out,fine.toArray(Line[]::new),0,fine.size());
    }

    private static void split(ArrayList<Line> lines,SplittableRandom random,Vec3 a,Vec3 b,
                              int depth,float from,float to,double roughness) {
        float power=(from+to)*.5f;
        if(depth==0) {
            float width=.006f+.039f*power;
            lines.add(new Line(a,b,power*(float)random.nextDouble(.82,1.08),width));
            return;
        }
        double r=a.distanceTo(b)*roughness;
        Vec3 mid=a.lerp(b,.5).add(random.nextDouble(-r,r),random.nextDouble(-r*.45,r*.45),random.nextDouble(-r,r));
        split(lines,random,a,mid,depth-1,from,power,roughness);
        split(lines,random,mid,b,depth-1,power,to,roughness);
    }

    private static void write(ByteBuffer out,Vec3 v,float w) {
        out.putFloat((float)v.x).putFloat((float)v.y).putFloat((float)v.z).putFloat(w);
    }

    // Preorder bounding boxes with a negative skip distance in vec4s. A miss
    // jumps directly to the next sibling, with no traversal stack in the shader.
    private static void writeTree(ByteBuffer out,Line[] lines,int first,int end) {
        if(first+1==end) {
            Line line=lines[first];
            write(out,line.a,line.power);
            write(out,line.b,line.radius);
            return;
        }
        double x=Double.POSITIVE_INFINITY,y=x,z=x,u=-x,v=-x,w=-x;
        float width=0;
        for(int i=first;i<end;i++) {
            Line line=lines[i];
            x=Math.min(x,Math.min(line.a.x,line.b.x)); u=Math.max(u,Math.max(line.a.x,line.b.x));
            y=Math.min(y,Math.min(line.a.y,line.b.y)); v=Math.max(v,Math.max(line.a.y,line.b.y));
            z=Math.min(z,Math.min(line.a.z,line.b.z)); w=Math.max(w,Math.max(line.a.z,line.b.z));
            width=Math.max(width,line.radius);
        }
        write(out,new Vec3(x,y,z),-2*(2*(end-first)-1));
        write(out,new Vec3(u,v,w),width);
        int axis=v-y>=Math.max(u-x,w-z)?1 : u-x>=w-z?0:2;
        int mid=(first+end)/2;
        partition(lines,first,end,mid,axis);
        writeTree(out,lines,first,mid);
        writeTree(out,lines,mid,end);
    }

    // Only the median partition matters. Avoid a full sort and scratch
    // allocations at every node in the first frame of a stroke.
    private static void partition(Line[] lines,int first,int end,int mid,int axis) {
        while(end-first>1) {
            double pivot=lines[(first+end)/2].center(axis);
            int lo=first,hi=end-1;
            while(lo<=hi) {
                while(lines[lo].center(axis)<pivot)lo++;
                while(lines[hi].center(axis)>pivot)hi--;
                if(lo<=hi) {
                    Line tmp=lines[lo];
                    lines[lo++]=lines[hi];
                    lines[hi--]=tmp;
                }
            }
            if(mid<=hi)end=hi+1;
            else if(mid>=lo)first=lo;
            else return;
        }
    }
}
