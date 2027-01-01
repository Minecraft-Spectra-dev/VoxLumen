package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** The fixed list is sufficient for sparse scenes. Overflow switches to receiver-local lists. */
final class LightSet {
    private final float[] emitters=new float[Frame.LIGHTS*8];
    private final int[] masks=new int[Frame.LIGHTS];
    private int count, worst, held;
    private final ArrayList<Section> sections = new ArrayList<>();
    private int used, requested;
    private int previousSections, previousWorst;
    private boolean unchanged, reusable;
    private static final class Section {
        List<Geometry.Light> lights;
        float x,y,z;
        int instance;
    }
    private float portalGain=1;
    private LightGrid grid;
    private boolean indexed;
    private float ox,oy,oz;
    void reset() { reset(1); }
    void reset(float portalGain) { reset(portalGain,0,0,0); }
    void reset(float portalGain,double x,double y,double z) {
        // Only retain a complete, immutable section list with no free or held lights.
        float px=(float)(x%1024), py=(float)(y%512), pz=(float)(z%1024);
        unchanged=reusable && used==0 && same(portalGain,this.portalGain)
                && same(px,ox) && same(py,oy) && same(pz,oz);
        reusable=false;
        count=0; worst=0; held=0; used=0; requested=0; indexed=false;
        this.portalGain=portalGain;
        // Anchor cells to the world's section boundaries without losing precision far from spawn.
        ox=px; oy=py; oz=pz;
    }
    private static boolean same(float a, float b) {
        return Float.floatToRawIntBits(a)==Float.floatToRawIntBits(b);
    }
    void hand(Geometry.Light light) {
        add(light,0,0,0);
        held=count;
    }

    void section(List<Geometry.Light> lights,float x,float y,float z,int instance) {
        if (lights.isEmpty()) return;
        if (used==sections.size()) sections.add(new Section());
        Section s=sections.get(used++);
        if (unchanged && (s.lights!=lights || s.instance!=instance ||
                !same(s.x,x) || !same(s.y,y) || !same(s.z,z))) unchanged=false;
        s.lights=lights;
        s.x=x; s.y=y; s.z=z; s.instance=instance;
        requested+=lights.size();
    }

    // Only crowded worlds need a quota. Keep sparse sections intact and sample
    // large sources (e.g. lava lakes) across their full extent, in any draw order.
    private int sectionLimit() {
        if (requested+count<=LightGrid.LIMIT) return Integer.MAX_VALUE;
        int lo=1, hi=4096;
        while (lo<hi) {
            int mid=(lo+hi+1)/2, n=count;
            for (int i=0;i<used;i++) n+=Math.min(mid,sections.get(i).lights.size());
            if (n<=LightGrid.LIMIT) lo=mid;
            else hi=mid-1;
        }
        return lo;
    }

    private void collect() {
        if (unchanged && count==0 && used==previousSections) {
            count=Frame.LIGHTS;
            worst=previousWorst;
            indexed=true;
            reusable=true;
            used=requested=0;
            return;
        }
        boolean cache=count==0 && requested>Frame.LIGHTS;
        int cap=sectionLimit();
        for (int i=0;i<used;i++) {
            Section s=sections.get(i);
            int n=s.lights.size(), keep=Math.min(n,cap);
            for (int k=0;k<keep;k++) {
                int index=keep==n?k:(k*n+n/2)/keep;
                add(s.lights.get(index),s.x,s.y,s.z,s.instance);
            }
            // Already immutable terrain snapshots keep their identity. Copy
            // mutable callers so a later in-place edit cannot look unchanged.
            s.lights=cache ? List.copyOf(s.lights) : null;
        }
        for (int i=used;i<previousSections;i++) sections.get(i).lights=null;
        reusable=cache && indexed;
        previousSections=cache ? used : 0;
        previousWorst=worst;
        used=requested=0;
    }
    void add(Geometry.Light light,float x,float y,float z) {
        add(light,x,y,z,-1);
    }
    void add(Geometry.Light light,float x,float y,float z,int instance) {
        if(light.portal() && portalGain==0)return;
        reusable=false;
        int owner=instance<0 ? 0x3ffffff :
                (instance<<12) | ((int) light.z()<<8) | ((int)light.y()<<4) | (int)light.x();
        x+=light.x(); y+=light.y(); z+=light.z();
        float d=x*x+y*y+z*z;
        float power=light.intensity()*(light.portal()?portalGain:1);
        int tag=(owner<<6)|light.mask();
        if (count==Frame.LIGHTS) {
            if (!indexed) {
                if (grid==null) grid=new LightGrid();
                grid.begin(emitters,masks,held,ox,oy,oz);
                indexed=true;
            }
            grid.add(x,y,z,power,light,tag);
            if (d>=emitters[worst+7]) return;
        }
        int i=count<Frame.LIGHTS ? count++*8 : worst;
        emitters[i]=x; emitters[i+1]=y; emitters[i+2]=z; emitters[i+3]=power;
        emitters[i+4]=light.r(); emitters[i+5]=light.g(); emitters[i+6]=light.b(); emitters[i+7]=d;
        masks[i/8]=tag;
        if (i==worst) {
            worst=0;
            for (int k=8;k<count*8;k+=8) if (emitters[k+7]>emitters[worst+7]) worst=k;
        } else if (d>emitters[worst+7]) worst=i;
    }
    static void writeCount(ByteBuffer scene,int count) {
        boolean dense=count>=8 && (scene.getInt(10*16+8)&255)==2 && scene.getFloat(Frame.SHADOW_OFFSET+12)>=.03f;
        scene.putInt(Frame.VIEW_BYTES-8,dense?1:0);
        scene.putFloat(Frame.VIEW_BYTES-4,count);
    }
    void write(ByteBuffer scene) {
        collect();
        scene.putLong(Frame.LIGHT_GRID,0).putLong(Frame.LIGHT_GRID+8,0);
        writeCount(scene,count);
        for (int i=0;i<count*8;i+=8) {
            int base=Frame.VIEW_BYTES+4*i;
            for(int k=0;k<7;k++) scene.putFloat(base+4*k,emitters[i+k]);
            scene.putInt(base+28,masks[i/8]);
        }
    }
    void append(ByteBuffer scene) {
        if(indexed)grid.append(scene);
    }
}
