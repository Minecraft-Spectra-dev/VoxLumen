package dev.voxlumen;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.material.FluidIds;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** Game-thread contact extraction. Only immutable, bounded batches cross into the renderer. */
public final class WaterContacts {
    public interface Source { WaterContacts vl$contacts(); }
    enum Kind { PLAYER, MOB, BOAT, ITEM, PROJECTILE }
    record Kick(Kind kind,double x,double z,float y,float radius,float force,float alongX,float alongZ) {}
    record Batch(long tick,List<Kick> kicks) {}
    record Snapshot(long tick,List<Batch> recent) {}
    @FunctionalInterface interface Surface { float at(double x,double z,double min,double max); }
    static final int LIMIT=64;
    static final float DRY=-65536f;
    private final ArrayList<Kick> pending=new ArrayList<>();
    private record Recoil(long at,Kick kick) {}
    private final ArrayList<Recoil> recoils=new ArrayList<>();
    private final BlockPos.MutableBlockPos cell=new BlockPos.MutableBlockPos();
    private final Surface lookup=this::surface;
    private IdentityHashMap<Player,Vec3> lastPlayers=new IdentityHashMap<>(), nextPlayers=new IdentityHashMap<>();
    private ClientLevel level;
    private Vec3 focus;
    private long tick;
    private volatile Snapshot latest=new Snapshot(0,List.of());

    public void camera(Vec3 eye) {
        if (eye==null && focus!=null) {
            pending.clear();recoils.clear();lastPlayers.clear();nextPlayers.clear();
            latest=new Snapshot(tick,List.of());
        }
        focus=eye;
    }
    Snapshot snapshot() {return latest;}
    public void begin(ClientLevel world) {
        level=world;pending.clear();tick++;
        for (int i=recoils.size()-1;i>=0;i--) {
            var r=recoils.get(i);
            if (r.at<=tick) {
                pending.add(r.kick);
                recoils.remove(i);
            }
        }
    }
    public void publish() {
        // Corrections and remote interpolation can move a player before Entity.tick.
        // Compare completed ticks and forget removed players without retaining their world.
        if(level!=null && focus!=null) {
            for(Player player:level.players()) {
                Vec3 old=lastPlayers.get(player);
                nextPlayers.put(player,player.position());
                if(old!=null)moved(player,old);
            }
            var swap=lastPlayers;lastPlayers=nextPlayers;nextPlayers=swap;
            nextPlayers.clear();
        }
        if (!pending.isEmpty() || !latest.recent.isEmpty()) {
            var batches=new ArrayList<Batch>(4);
            for (var batch:latest.recent) if (tick-batch.tick<4) batches.add(batch);
            if (!pending.isEmpty()) batches.add(new Batch(tick,List.copyOf(pending)));
            latest=new Snapshot(tick,List.copyOf(batches));
        }
    }

    private float surface(double x,double z,double min,double max) {
        int bx=(int)Math.floor(x),bz=(int)Math.floor(z);
        var chunk=level.getChunkSource().getChunkNow(bx>>4,bz>>4);
        if (chunk==null) return DRY;
        for (int by=(int)Math.floor(max);by>=(int)Math.floor(min);by--) {
            cell.set(bx,by,bz);
            var fluid=chunk.getFluidState(cell);
            if (!fluid.is(FluidIds.WATER)) continue;
            if (chunk.getFluidState(cell.set(bx,by+1,bz)).is(FluidIds.WATER)) continue;
            float y=by+fluid.getOwnHeight();
            if (y>=min && y<=max) return y;
        }
        return DRY;
    }

    public void moved(Entity e,Vec3 from) {
        if (level==null || focus==null || e.isPassenger() || e.isSpectator()) return;
        var to=e.position();
        if (Math.abs(to.x-focus.x)>36 || Math.abs(to.z-focus.z)>36 || Math.abs(to.y-focus.y)>64) return;
        Kind kind=e instanceof Player ? Kind.PLAYER : e instanceof AbstractBoat ? Kind.BOAT :
            e instanceof ItemEntity ? Kind.ITEM : e instanceof Projectile ? Kind.PROJECTILE :
            e instanceof LivingEntity ? Kind.MOB : null;
        if(kind==null || from.distanceToSqr(to)<=1e-6)return;
        float stride=e instanceof LivingEntity living?living.walkAnimation.position()*.6662f:0;
        trail(kind,stride,from,to,e.getBbWidth(),e.getBbHeight(),lookup);
    }

    // Sweep the old-to-new segment. A fast arrow can pass entirely through a shallow layer in one tick.
    void trail(Kind kind,float gait,Vec3 a,Vec3 b,float width,float height,Surface surface) {
        double dx=b.x-a.x, dy=b.y-a.y, dz=b.z-a.z;
        double length2=dx*dx+dy*dy+dz*dz;
        if (!(length2>1e-6 && length2<=24*24)) return;
        boolean projectile=kind==Kind.PROJECTILE,boat=kind==Kind.BOAT,item=kind==Kind.ITEM;
        float speed=(float)Math.hypot(dx,dz);
        if (!projectile && (speed>3.5f || Math.abs(dy)>5.))return; // correction/teleport, not a wake
        float ux=speed>.0001f?(float)dx/speed:0, uz=speed>.0001f?(float)dz/speed:0;
        double lip=boat?.15:item?.075:.045;
        double reach=boat?.72:projectile?.08:Math.min(height+.06,2.6);
        int count=Math.clamp((int)Math.ceil(Math.sqrt(length2)/(projectile?.26:.42)),1,96);
        for (int i=1;i<=count;i++) {
            double t=(double)i/count, x=a.x+dx*t, z=a.z+dz*t, y=a.y+dy*t, prev=y-dy/count;
            float top=surface.at(x,z,Math.min(prev,y)-lip,Math.max(prev,y)+reach);
            if (top==DRY) continue;
            boolean crossing=(prev>top && y<=top)||(prev<top && y>=top);
            boolean touch=y<=top+lip && y+reach>=top;
            if (!touch && !crossing) continue;
            if (crossing && Math.abs(dy)>(projectile?.012:.045)) {
                double f=(top-a.y)/dy;
                float size=projectile?Math.clamp(.14f+.065f*width,.15f,.24f):item?.18f:boat?.42f:Math.clamp(width*.43f,.18f,.48f);
                float impact=(projectile?3.4f:item?2.48f:1.95f)*(float)Math.sqrt(Math.min(2.4,Math.abs(dy)))+.28f;
                float glide=Math.min(.85f,speed/(float)(Math.abs(dy)+.2));
                double cx=a.x+dx*f,cz=a.z+dz*f;
                kick(kind,cx,cz,top,size,impact,ux*glide,uz*glide);
                // A collapsing entry depression launches a smaller wave train behind
                // the first ring. It lives on the same sheet; there is no spray pass.
                if(dy<-.14 && recoils.size()<LIMIT && (focus==null ||
                        Math.abs(cx-focus.x)<18 && Math.abs(cz-focus.z)<18)) {
                    int delay=Math.clamp(Math.round(size*19),3,6);
                    recoils.add(new Recoil(tick+delay,new Kick(kind,cx,cz,top,size*.87f,impact*.44f,0,0)));
                }
                if (item || projectile) return;
            }
            if (!touch || speed<.008) continue;
            if (boat) {
                // Separate bow pressure and two outward stern waves form a wake along the actual track.
                float half=Math.clamp(width*.36f,.3f,.82f);
                float force=Math.min(1.22f,3.05f*speed)/count;
                kick(kind,x+ux*.52,z+uz*.52,top,half*.64f,force,ux,uz);
                for (int side=-1;side<=1;side+=2) {
                    kick(kind,x-ux*.46-uz*half*side,z-uz*.46+ux*half*side,top,half*.47f,
                         force*.72f,ux*.38f-uz*side,uz*.38f+ux*side);
                }
            } else if (projectile || item) {
                if (Math.abs(top-y)<.15 && (projectile || speed>.024))
                    kick(kind,x,z,top,item?.105f:.115f,Math.min(.24f,speed*.85f)/count,ux,uz);
            } else {
                float stride=Math.clamp(width*.31f,.065f,.29f);
                float swing=top-y<height*.69?(float)Math.sin(gait):0;
                double side=swing*stride;
                float force=Math.min(.95f,speed*(1.56f+3.14f*swing*swing))*Math.clamp(width/.6f,.53f,1.55f);
                kick(kind,x-uz*side,z+ux*side,top,Math.clamp(width*.31f,.116f,.38f),force/count,ux*.6f,uz*.6f);
            }
        }
    }

    private void kick(Kind kind,double x,double z,float y,float radius,float force,float ux,float uz) {
        if (force<.004f || (focus!=null && (Math.abs(x-focus.x)>19 || Math.abs(z-focus.z)>19))) return;
        var next=new Kick(kind,x,z,y,radius,force,ux,uz);
        if (pending.size()<LIMIT) {pending.add(next);return;}
        int weakest=0;
        for (int i=1;i<LIMIT;i++) if (pending.get(i).force<pending.get(weakest).force) weakest=i;
        if (force>pending.get(weakest).force) pending.set(weakest,next);
    }
}
