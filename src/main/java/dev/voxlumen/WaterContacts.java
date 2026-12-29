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
    record Kick(Kind kind,double x,double z,float y,float radius,float force,float alongX,float alongZ,WaterBody body) {
        Kick(Kind kind,double x,double z,float y,float radius,float force,float alongX,float alongZ) {
            this(kind,x,z,y,radius,force,alongX,alongZ,null);
        }
    }
    // Yaw and turn in radians. NaN denotes a paddle out of use.
    record Pose(float yaw,float turn,float gait,boolean swimming,float left,float right) {
        static Pose walking(float yaw,float turn,float gait,boolean swimming) {
            return new Pose(yaw,turn,gait,swimming,Float.NaN,Float.NaN);
        }
        boolean rowing(){return Float.isFinite(left)||Float.isFinite(right);}
    }
    record Batch(long tick,List<Kick> kicks) {}
    record Snapshot(long tick,List<Batch> recent) {}
    @FunctionalInterface interface Surface { float at(double x,double z,double min,double max); }
    static final int LIMIT=64;
    static final float DRY=-65536f;
    private final ArrayList<Kick> pending=new ArrayList<>(), distant=new ArrayList<>();
    private record Recoil(long at,Kick kick) {}
    private final ArrayList<Recoil> recoils=new ArrayList<>(), distantRecoils=new ArrayList<>();
    private final BlockPos.MutableBlockPos cell=new BlockPos.MutableBlockPos();
    private final Surface lookup=this::surface;
    private IdentityHashMap<Player,Vec3> lastPlayers=new IdentityHashMap<>(), nextPlayers=new IdentityHashMap<>();
    private ClientLevel level;
    private Vec3 focus;
    private long tick;
    private volatile Snapshot latest=new Snapshot(0,List.of());

    public void camera(Vec3 eye) {
        if (eye==null && focus!=null) {
            pending.clear();distant.clear();recoils.clear();distantRecoils.clear();
            lastPlayers.clear();nextPlayers.clear();
            latest=new Snapshot(tick,List.of());
        }
        focus=eye;
    }
    Snapshot snapshot() {return latest;}
    public void begin(ClientLevel world) {
        level=world;pending.clear();distant.clear();tick++;
        refill(recoils);
        refill(distantRecoils);
    }
    private void refill(ArrayList<Recoil> queue) {
        for (int i=queue.size()-1;i>=0;i--) {
            var r=queue.get(i);
            if (r.at<=tick) {
                var k=r.kick;
                // The camera can move or the original water can disappear before refill.
                if(level==null || surface(k.x,k.z,k.y-.04,k.y+.04)!=DRY)kick(k);
                queue.remove(i);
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
        if (!distant.isEmpty())pending.addAll(distant);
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
        Kind kind=e instanceof Player ? Kind.PLAYER : e instanceof AbstractBoat ? Kind.BOAT :
            e instanceof ItemEntity ? Kind.ITEM : e instanceof Projectile ? Kind.PROJECTILE :
            e instanceof LivingEntity ? Kind.MOB : null;
        if(kind==null)return;
        boolean idle=from.distanceToSqr(to)<=1e-6;
        if(idle && (kind==Kind.ITEM || kind==Kind.PROJECTILE))return;
        float yaw=e instanceof LivingEntity living?living.yBodyRot:e.getYRot();
        float delta=yaw-(e instanceof LivingEntity living?living.yBodyRotO:e.yRotO);
        float turn=delta==0?0:Math.clamp((float)Math.toRadians(Math.IEEEremainder(delta,360)),-.65f,.65f);
        // Skip idle entities before animation, pose allocation or loaded-chunk queries.
        if(idle && Math.abs(turn)<.025f && !(e instanceof AbstractBoat boat &&
                (boat.getPaddleState(AbstractBoat.PADDLE_LEFT) || boat.getPaddleState(AbstractBoat.PADDLE_RIGHT))))return;
        float gait=e instanceof LivingEntity living?living.walkAnimation.position()*.6662f:0;
        float heading=(float)Math.toRadians(yaw);
        var pose=e instanceof AbstractBoat boat
                ?new Pose(heading,turn,0,false,paddle(boat,AbstractBoat.PADDLE_LEFT),paddle(boat,AbstractBoat.PADDLE_RIGHT))
                :Pose.walking(heading,turn,gait,e.isVisuallySwimming());
        trail(kind,pose,from,to,e.getBbWidth(),e.getBbHeight(),lookup);
    }
    private static float paddle(AbstractBoat boat,int side) {
        return boat.getPaddleState(side)?boat.getRowingTime(side,1):Float.NaN;
    }

    // Sweep the old-to-new segment. A fast arrow can pass entirely through a shallow layer in one tick.
    void trail(Kind kind,Pose pose,Vec3 a,Vec3 b,float width,float height,Surface surface) {
        double dx=b.x-a.x, dy=b.y-a.y, dz=b.z-a.z;
        double length2=dx*dx+dy*dy+dz*dz;
        if (!(length2<=24*24) || length2<=1e-6 && Math.abs(pose.turn)<.025f && !pose.rowing())return;
        boolean projectile=kind==Kind.PROJECTILE,boat=kind==Kind.BOAT,item=kind==Kind.ITEM;
        float speed=(float)Math.hypot(dx,dz);
        if (!projectile && (speed>3.5f || Math.abs(dy)>5.))return; // correction/teleport, not a wake
        float ux=speed>.0001f?(float)dx/speed:0, uz=speed>.0001f?(float)dz/speed:0;
        double lip=boat?.15:item?.075:.045;
        double reach=boat?.82:projectile?.08:Math.min(height+.35,2.95);
        int count=Math.clamp((int)Math.ceil(Math.sqrt(length2)/(projectile?.26:.42)),1,96);
        for (int i=1;i<=count;i++) {
            double t=(double)i/count, x=a.x+dx*t, z=a.z+dz*t, y=a.y+dy*t, prev=y-dy/count;
            float top=surface.at(x,z,Math.min(prev,y)-lip,Math.max(prev,y)+reach);
            if (top==DRY) continue;
            boolean crossing=(prev>top && y<=top)||(prev<top && y>=top);
            boolean touch=y<=top+lip && y+reach>=top;
            if (crossing && Math.abs(dy)>(projectile?.012:.045)) {
                double f=(top-a.y)/dy;
                double cx=a.x+dx*f,cz=a.z+dz*f;
                if(surface.at(cx,cz,top-.04,top+.04)!=DRY){
                    float size=projectile?Math.clamp(.16f+.075f*width,.17f,.27f):
                            item?.205f:boat?.49f:Math.clamp(width*.44f,.21f,.53f);
                    float impact=(projectile?4.55f:item?3.65f:2.95f)*(float)Math.sqrt(Math.min(2.,Math.abs(dy)))+.32f;
                    float glide=Math.min(.9f,speed/(float)(Math.abs(dy)+.2));
                    impact=dy<0?impact:-impact*.59f;
                    kick(new Kick(kind,cx,cz,top,size,impact,ux*glide,uz*glide));
                    // The displaced column refills a few ticks after entry. Keep the
                    // delayed pulse on its original sheet and never emit spray.
                    var queue=near(cx,cz)?recoils:distantRecoils;
                    if(dy<-.14 && queue.size()<LIMIT) {
                        int delay=Math.clamp(Math.round(size*16),3,6);
                        queue.add(new Recoil(tick+delay,new Kick(kind,cx,cz,top,size*.83f,-impact*.48f,0,0)));
                    }
                    if (item || projectile) return;
                }
            }
            if(!touch)continue;
            if(projectile || item) {
                // A steep entry/exit already has a crossing impulse. Only
                // generate a skim trail for predominantly horizontal travel.
                if(Math.abs(top-y)<.15 && speed>1.5*Math.abs(dy) && speed>(projectile?.008f:.024f))
                    kick(new Kick(kind,x,z,top,item?.14f:.16f,Math.min(.54f,speed*1.55f)/count,ux,uz));
                continue;
            }
            float wet=WaterBody.immersion(top,y,height,width,boat);
            if(wet<.015f)continue;
            float beam=Math.clamp(width*(boat?.45f:.46f),.12f,1.18f);
            float halfLength=boat?width*.70f:pose.swimming?.83f:width*(kind==Kind.PLAYER?.37f:.61f);
            halfLength=Math.clamp(halfLength,.12f,1.65f);
            float angular=Math.abs(pose.turn)*halfLength;
            float drive=(float)(speed+Math.min(Math.abs(dy),.22)*.65+angular*.85);
            float force=wet*Math.min(1.95f,drive*(boat?5.3f:4.2f))*Math.clamp(width/.68f,.48f,1.28f)/count;
            var body=WaterBody.of(pose.yaw-pose.turn*(float)(1-t),pose.turn/count,halfLength,beam,
                    dx/count,dz/count,dy/count,wet);
            if(drive>.005f)kick(new Kick(kind,x,z,top,body.reach(),force,ux,uz,body));
            if(boat) {
                if(i==count && pose.rowing()) {
                    stroke(body,pose.left,1,x,z,top,surface);
                    stroke(body,pose.right,-1,x,z,top,surface);
                }
            } else if(speed>.009f) {
                // Alternate weight-bearing feet. With a horizontal torso the same
                // stroke moves out to the shoulders and pulls water backwards.
                boolean swim=pose.swimming || top-y>height*.72;
                float swing=(float)Math.sin(pose.gait);
                float spread=beam*(swim?1.45f:.63f);
                for(int side=-1;side<=1;side+=2){
                    float load=.5f+.48f*side*swing;
                    float fore=(swim?.52f:.46f*side*(float)Math.cos(pose.gait))*halfLength;
                    double fx=x+body.axisX()*fore-body.axisZ()*side*spread;
                    double fz=z+body.axisZ()*fore+body.axisX()*side*spread;
                    float radius=Math.clamp(beam*(swim?.61f:.56f),.115f,.32f);
                    kick(new Kick(kind,fx,fz,top,radius,force*load*(swim?1.27f:1.59f),
                            ux*.76f-body.axisZ()*side*.55f,uz*.76f+body.axisX()*side*.55f));
                }
            }
        }
    }

    private void stroke(WaterBody body,float phase,int side,double x,double z,float y,Surface water) {
        if(!Float.isFinite(phase))return;
        double angle=phase-AbstractBoat.PADDLE_SOUND_TIME;
        float load=(float)Math.sin(angle);
        if(load<=0)return; // Recovery stroke above water.
        float fore=(float)Math.cos(angle)*.60f-.13f;
        float out=(body.beam()+.31f+.17f*load)*side;
        float ax=body.axisX(),az=body.axisZ();
        // Match the boat's paddle sound and model. Facing +Z, the port
        // paddle is on +X, so the left vector in the XZ plane is (az,-ax).
        float leftX=az,leftZ=-ax;
        double px=x+ax*fore+leftX*out,pz=z+az*fore+leftZ*out;
        if(water.at(px,pz,y-.23,y+.23)==DRY)return;
        kick(new Kick(Kind.BOAT,px,pz,y,.178f,body.immersion()*load*1.22f,
                -ax*.92f+leftX*side*.48f,-az*.92f+leftZ*side*.48f));
    }

    // WaterMap snaps its centre every four blocks. Reserve the entire local
    // budget across that shift, independent of the strength of distant wakes.
    private boolean near(double x,double z) {
        int radius=WaterMap.SIDE/2+2;
        return focus==null || Math.abs(x-focus.x)<=radius && Math.abs(z-focus.z)<=radius;
    }
    private void kick(Kick next) {
        float force=Math.abs(next.force);
        if (force<.004f) return;
        var queue=near(next.x,next.z)?pending:distant;
        if (queue.size()<LIMIT) {queue.add(next);return;}
        int weakest=0;
        for (int i=1;i<LIMIT;i++) if (Math.abs(queue.get(i).force)<Math.abs(queue.get(weakest).force)) weakest=i;
        if (force>Math.abs(queue.get(weakest).force)) queue.set(weakest,next);
    }
}
