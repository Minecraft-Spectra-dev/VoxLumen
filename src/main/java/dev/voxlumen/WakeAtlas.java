package dev.voxlumen;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.lwjgl.vulkan.VK12.*;

/** Sparse, world-anchored copies of the moving water sheets under recent contacts.
 * Slot numbers stay fixed as the camera moves. Only pages reached by a wave run
 * the 60 Hz stencil, with the same ten samples per block as the local grid. */
final class WakeAtlas {
    static final int SLOTS=64, SIDE=8, GRID=80, CELLS=SLOTS*GRID*GRID;
    private static final int EVENTS=2*WaterContacts.LIMIT, LIFETIME=360;
    // Relative byte offsets into WaterField, starting at wakeInfo.
    static final int HASH=32, ACTIVE=HASH+2*SLOTS*4, PAGE=ACTIVE+SLOTS*4, RESET=PAGE+SLOTS*16;
    static final int TOPS=RESET+SLOTS*4, MASKS=TOPS+SLOTS*64*4, KICKS=MASKS+SLOTS*16;
    static final int STATE=KICKS+EVENTS*WaterPass.KICK_BYTES, TILT=STATE+2*CELLS*8, BYTES=TILT+CELLS*4;

    private static final class Page {
        final int x,y,z;
        long start=Long.MAX_VALUE, expires, contact=Long.MIN_VALUE;
        int id=-1;
        Page(int x,int y,int z){this.x=x;this.y=y;this.z=z;}
    }

    private final Long2ObjectOpenHashMap<Page> pages=new Long2ObjectOpenHashMap<>();
    private final Page[] slots=new Page[SLOTS];
    private final ByteBuffer data=ByteBuffer.allocateDirect(STATE).order(ByteOrder.nativeOrder());
    private final float[] tops=new float[64];
    private final WaterContacts.Kick[] events=new WaterContacts.Kick[EVENTS];
    private long occupied;
    private int count,read,steps,passes,active,revision,upload;
    private boolean remap;

    void clear(){
        pages.clear();
        Arrays.fill(slots,null);
        occupied=0;
        active=read=0;
    }

    private static float radius(WaterContacts.Kick k) {
        return k.body()==null?k.radius()*2.8f:k.radius();
    }

    // Start each piece of the sheet just before the front can reach it.
    // A two-block guard keeps the absorbing boundary ahead of the wave.
    private void schedule(WaterContacts.Kick k,long now) {
        int y=Math.round(k.y());
        double r=radius(k),reach=r+2.25+2.2*LIFETIME/60.;
        int x0=(int)Math.floor(k.x()-reach)>>3,x1=(int)Math.floor(k.x()+reach)>>3;
        int z0=(int)Math.floor(k.z()-reach)>>3,z1=(int)Math.floor(k.z()+reach)>>3;
        for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++){
            double dx=Math.max(0,Math.abs(k.x()-(x*8+4))-4),dz=Math.max(0,Math.abs(k.z()-(z*8+4))-4);
            double d=Math.sqrt(dx*dx+dz*dz)-r;
            if(d>=reach-r)continue;
            long key=BlockPos.asLong(x,y,z);
            Page page=pages.get(key);
            if(page==null) {
                // A busy farm cannot enqueue an unbounded number of wavefronts.
                if(pages.size()>=SLOTS*8 && d>0 || pages.size()>=SLOTS*10)continue;
                page=new Page(x,y,z);
                pages.put(key,page);
            }
            if(d<=0)page.contact=now;
            long arrival=now+(long)Math.max(0,(d-2.25)*60/2.2);
            page.start=Math.min(page.start,arrival);
            page.expires=now+LIFETIME;
        }
    }

    private void free(Page page) {
        if(page.id<0)return;
        occupied&=~(1L<<page.id);
        slots[page.id]=null;
        page.id=-1;
        remap=true;
    }

    private boolean assign(Page page,long now) {
        if(occupied==-1L) {
            if(page.contact!=now)return false;
            Page oldest=null;
            for(var p:slots)if(p.contact<now && (oldest==null || p.contact<oldest.contact ||
                    p.contact==oldest.contact && p.expires<oldest.expires))oldest=p;
            if(oldest==null)return false;
            free(oldest);
            oldest.start=now+15;
        }
        page.id=Long.numberOfTrailingZeros(~occupied);
        slots[page.id]=page;
        occupied|=1L<<page.id;
        data.putInt(RESET+4*page.id,1);
        remap=true;
        return true;
    }

    private int link(int x,int y,int z) {
        Page p=pages.get(BlockPos.asLong(x,y,z));
        return p==null?0:p.id+1;
    }

    private void updatePages(WaterMap map,long now){
        boolean terrain=revision!=map.revision();
        revision=map.revision();
        for(int i=0;i<SLOTS;i++)data.putInt(RESET+i*4,0);
        var it=pages.values().iterator();
        while(it.hasNext()){
            Page p=it.next();
            if(now>=p.expires){free(p);it.remove();continue;}
            if(p.start>now || p.id>=0 && !terrain)continue;
            if(!map.page(p.x,p.z,p.y,tops)){
                free(p);
                it.remove();
                continue;
            }
            if(p.id<0 && !assign(p,now)){p.start=now+15;continue;}
            int at=TOPS+p.id*256;
            for(float top:tops){data.putFloat(at,top);at+=4;}
        }
        active=Long.bitCount(occupied);
        if(active==0 || !remap && !terrain)return;
        for(int i=HASH;i<ACTIVE;i+=4)data.putInt(i,0);
        int x0=Integer.MAX_VALUE,z0=x0,x1=Integer.MIN_VALUE,z1=x1,n=0;
        for(long bits=occupied;bits!=0;bits&=bits-1) {
            int id=Long.numberOfTrailingZeros(bits);
            Page p=slots[id];
            int x=p.x,y=p.y,z=p.z;
            x0=Math.min(x0,x);z0=Math.min(z0,z);
            x1=Math.max(x1,x);z1=Math.max(z1,z);
            int slot=(x*73856093^z*19349663)&127;
            while(data.getInt(HASH+slot*4)!=0)slot=(slot+1)&127;
            data.putInt(HASH+slot*4,id+1);
            data.putInt(ACTIVE+4*n++,id);
            int links=link(x-1,y,z)|link(x+1,y,z)<<8|link(x,y,z-1)<<16|link(x,y,z+1)<<24;
            data.position(PAGE+id*16).putInt(x).putInt(z).putInt(y).putInt(links);
        }
        data.position(16).putInt(x0).putInt(z0).putInt(x1).putInt(z1);
        upload=MASKS;
    }

    static void writeContact(ByteBuffer out,WaterContacts.Kick k,WaterMap map){
        var b=k.body();
        out.putFloat((float)(k.x()-map.x)).putFloat((float)(k.z()-map.z)).putFloat(k.y()).putFloat(k.radius())
                .putFloat(k.force()).putFloat(k.alongX()).putFloat(k.alongZ()).putFloat(b==null?0:b.immersion());
        if(b==null)out.position(out.position()+32);
        else out.putFloat(b.axisX()).putFloat(b.axisZ()).putFloat(b.length()).putFloat(b.beam())
                .putFloat(b.moveX()).putFloat(b.moveZ()).putFloat(b.rise()).putFloat(b.turn());
    }

    private void inject(WaterMap map) {
        for(int i=MASKS;i<KICKS;i+=8)data.putLong(i,0);
        data.position(KICKS);
        for(int i=0;i<count;i++) {
            var k=events[i];
            writeContact(data,k,map);
            double r=radius(k);
            int x0=(int)Math.floor(k.x()-r)>>3,x1=(int)Math.floor(k.x()+r)>>3;
            int z0=(int)Math.floor(k.z()-r)>>3,z1=(int)Math.floor(k.z()+r)>>3;
            for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++){
                int id=link(x,Math.round(k.y()),z)-1;
                if(id<0)continue;
                int at=MASKS+16*id+4*(i>>5);
                data.putInt(at,data.getInt(at)|(1<<(i&31)));
            }
        }
        upload=data.position();
    }

    boolean prepare(WaterMap map,WaterContacts.Snapshot snapshot,long consumed,long now,int ticks,
                    boolean enabled,boolean moving,boolean restart) {
        if(!enabled || restart)clear();
        if(!enabled)return false;
        count=0;
        remap=false;
        upload=16;
        if(moving && snapshot!=null && snapshot.tick()>consumed) {
            var batches=snapshot.recent();
            for(int j=batches.size()-1;j>=0 && count<EVENTS;j--) {
                var batch=batches.get(j);
                if(batch.tick()<=consumed)break;
                for(var k:batch.kicks()) {
                    int tx=(int)Math.floor(k.x())>>3,tz=(int)Math.floor(k.z())>>3;
                    if(!map.page(tx,tz,Math.round(k.y()),tops))continue;
                    int cell=((int)Math.floor(k.x())&7)+8*((int)Math.floor(k.z())&7);
                    if(Math.abs(tops[cell]-k.y())>=WaterMap.STEP)continue;
                    schedule(k,now);
                    events[count++]=k;
                    if(count==EVENTS)break;
                }
            }
        }
        if(pages.isEmpty())return false;
        updatePages(map,now);
        if(active==0)return false;
        if(count>0)inject(map);
        steps=ticks;
        passes=Math.max(steps,count>0 || remap?1:0);
        data.position(0).putInt(map.x).putInt(map.z).putInt((read+passes)&1).putInt(active);
        return true;
    }

    void transfer(VkCommandBuffer cmd,Gpu.Buffer field,Gpu.Buffer previous) {
        int base=WaterPass.WAKE_OFFSET;
        if(previous!=null){
            // Retain the live half and slopes across a resize, never dead history.
            int state=base+STATE+read*CELLS*8;
            Gpu.copy(cmd,previous,state,field,state,CELLS*8);
            Gpu.copy(cmd,previous,base+TILT,field,base+TILT,CELLS*4);
            upload=Math.max(upload,MASKS);
        }
        vkCmdUpdateBuffer(cmd,field.handle,base,data.slice(0,upload));
    }

    void record(VkCommandBuffer cmd,WaterPass.Programs programs,long layout) {
        if(passes==0)return;
        try(var stack=MemoryStack.stackPush()){
            var push=stack.callocInt(4);
            for(int i=0;i<passes;i++){
                int mode=i<steps?8:0;
                if(i==0)mode|=(remap?1:0)|(count>0?4:0);
                push.put(0,read).put(1,mode);
                vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
                programs.run(cmd,programs.wake,GRID,active);
                read^=1;
            }
            push.put(0,read).put(1,64);
            vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
            programs.run(cmd,programs.wake,GRID,active);
        }
    }
}
