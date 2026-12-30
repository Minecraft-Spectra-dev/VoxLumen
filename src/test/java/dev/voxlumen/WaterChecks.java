package dev.voxlumen;

import java.nio.*;
import java.util.*;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import static dev.voxlumen.WaterContacts.*;
import static dev.voxlumen.WaterMap.*;

/** Invariants that do not need a running client, GPU or Minecraft registries. */
final class WaterChecks {
    static void require(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    private static List<Kick> pass(Kind kind,Vec3 a,Vec3 b,Surface surface){
        return pass(kind,Pose.walking((float)-Math.PI/2,0,1.57f,false),a,b,surface);
    }
    private static List<Kick> pass(Kind kind,Pose pose,Vec3 a,Vec3 b,Surface surface){
        var queue=new WaterContacts();
        queue.begin(null);
        queue.trail(kind,pose,a,b,kind==Kind.BOAT?1.375f:.6f,kind==Kind.BOAT?.5625f:1.8f,surface);
        queue.publish();
        var list=queue.snapshot().recent();
        return list.isEmpty()?List.of():list.getFirst().kicks();
    }
    private static void contacts(){
        Surface water=(x,z,low,high)->low<=1 && high>=1?1:DRY;
        Vec3 still=new Vec3(.2,.83,1),moving=new Vec3(.45,.83,1);
        for(var kind:Kind.values()){
            require(pass(kind,still,still,water).isEmpty(),"Idle contact "+kind);
            require(pass(kind,still,moving,(x,z,lo,hi)->DRY).isEmpty(),"Dry ground "+kind);
            require(pass(kind,still,new Vec3(240,2,-40),water).isEmpty(),"Teleport trail");
            if(kind!=Kind.PROJECTILE)
                require(pass(kind,still,new Vec3(5,.83,1),water).isEmpty(),"Position correction trail");
            var kicks=pass(kind,new Vec3(0,1.9,0),new Vec3(.17,.93,.01),water);
            require(kicks.stream().anyMatch(k->k.kind()==kind && k.y()==1 && k.force()>0),"Water entry "+kind);
        }
        var projectile=pass(Kind.PROJECTILE,new Vec3(0,3,1),new Vec3(4,-1,1),water);
        require(projectile.size()==1 && Math.abs(projectile.getFirst().x()-2)<.0001,"Swept crossing");
        var wake=pass(Kind.BOAT,still,moving,water);
        WaterBody boat=wake.getFirst().body();
        require(wake.size()==1 && boat.length()>boat.beam() && boat.axisX()>.99 && boat.moveX()==.25f,"Hull direction");
        var turn=pass(Kind.BOAT,new Pose(0,.22f,0,false,2.29f,Float.NaN),still,still,water);
        require(turn.size()==2 && turn.getFirst().body().turn()==.22f && turn.get(1).x()>still.x,"Turn and single left oar");
        for(int axis=0;axis<4;axis++){
            int leftX=new int[]{1,0,-1,0}[axis],leftZ=new int[]{0,1,0,-1}[axis];
            for(int side:new int[]{-1,1}){
                float phase=2.29f;
                var pose=new Pose((float)(axis*Math.PI/2),0,0,false,side>0?phase:Float.NaN,side<0?phase:Float.NaN);
                var paddles=pass(Kind.BOAT,pose,still,still,water);
                require(paddles.size()==1,"Only the loaded paddle should push water");
                var paddle=paddles.getFirst();
                require(side*((paddle.x()-still.x)*leftX+(paddle.z()-still.z)*leftZ)>.9 &&
                        side*(paddle.alongX()*leftX+paddle.alongZ()*leftZ)>.4,"Paddle side "+side+" at yaw "+axis*90);
            }
        }
        var stroke=pass(Kind.BOAT,new Pose(0,0,0,false,2.29f,2.29f),still,still,water);
        require(stroke.size()==2 && stroke.get(0).alongX()*stroke.get(1).alongX()<0,"Separate paddle contacts");
        var lift=pass(Kind.BOAT,new Pose(0,0,0,false,5.45f,5.45f),still,still,water);
        require(lift.isEmpty(),"Dry recovery stroke");
        var player=pass(Kind.PLAYER,still,moving,water);
        var swimmer=pass(Kind.PLAYER,Pose.walking(0,0,-1.57f,true),still,moving,water);
        require(player.size()==3 && player.get(1).force()<player.get(2).force() &&
                swimmer.get(1).force()>swimmer.get(2).force(),"Alternating strokes");
        require(swimmer.getFirst().body().length()>player.getFirst().body().length(),"Horizontal swimmer footprint");
        require(WaterBody.immersion(1,.92,.6f,.6f,false)<WaterBody.immersion(1,.65,.6f,.6f,false) &&
                WaterBody.immersion(1,-.6,.6f,.6f,false)<.02f,"Draft and submerged wake attenuation");
        var exit=pass(Kind.PROJECTILE,new Vec3(0,.5,0),new Vec3(.3,1.7,.1),water);
        require(exit.size()==1 && exit.getFirst().force()<0,"Signed water exit");
        var contacts=new WaterContacts();
        contacts.begin(null);
        for(int i=0;i<120;i++)contacts.trail(Kind.ITEM,Pose.walking(0,0,0,false),new Vec3(i,2,0),new Vec3(i,.98,0),.2f,.2f,water);
        contacts.publish();
        var frozen=contacts.snapshot();
        require(frozen.recent().getFirst().kicks().size()==LIMIT,"Bounded contact queue");
        for(int i=0;i<3;i++){contacts.begin(null);contacts.publish();}
        require(contacts.snapshot().recent().size()==2,"Secondary pressure pulse");
        require(contacts.snapshot().recent().getLast().kicks().getFirst().force()<0,"Refill pulse sign");
        for(int i=0;i<5;i++){contacts.begin(null);contacts.publish();}
        require(contacts.snapshot().recent().isEmpty() && frozen.recent().size()==1,"Batch retirement");
        distantContacts(water);
    }
    private static void distantContacts(Surface water) {
        var contacts=new WaterContacts();
        contacts.camera(new Vec3(0,96,0));
        contacts.begin(null);
        var pose=Pose.walking(0,0,0,false);
        // Strong distant impacts arrive first. Neither band can evict the other.
        for(int x:new int[]{96,0})for(int i=0;i<LIMIT+8;i++){
            double z=i*.1;
            contacts.trail(Kind.ITEM,pose,new Vec3(x,x==0?2:4,z),new Vec3(x,.98,z),.2f,.2f,water);
        }
        contacts.publish();
        var impacts=contacts.snapshot().recent().getLast().kicks();
        require(impacts.size()==2*LIMIT && impacts.get(LIMIT-1).x()==0 && impacts.get(LIMIT).x()==96,
                "Independent near and distant impact budgets");
        contacts.camera(new Vec3(96,96,0));
        for(int i=0;i<3;i++){contacts.begin(null);contacts.publish();}
        var refill=contacts.snapshot().recent().getLast().kicks();
        require(refill.size()==2*LIMIT && refill.getFirst().x()==96 && refill.getLast().x()==0 &&
                refill.stream().allMatch(k->k.force()<0),"Refill follows its original sheet after a camera move");
        contacts.begin(null);
        var boat=new Vec3(0,.83,1);
        contacts.trail(Kind.BOAT,new Pose(0,0,0,false,2.29f,2.29f),boat,boat,1.375f,.5625f,water);
        contacts.publish();
        require(contacts.snapshot().recent().getLast().kicks().size()==2,"Distant stationary rowing");
        contacts.camera(null);
        require(contacts.snapshot().recent().isEmpty(),"Disabled interactions clear both bands");
    }
    static void patch(WaterMap map,boolean wall,boolean two) {
        for(int z=map.z-16;z<=map.z+SIDE;z+=16)for(int x=map.x-16;x<=map.x+SIDE;x+=16){
            float[] cols=new float[256*(two?6:3)];
            int pos=0;
            for(int v=0;v<16;v++)for(int u=0;u<16;u++){
                if(wall && x+u==0)continue;
                cols[pos++]=u+.5f;cols[pos++]=0;cols[pos++]=v+.5f;
                if(two){cols[pos++]=u+.5f;cols[pos++]=-8;cols[pos++]=v+.5f;}
            }
            map.add(new Tile(Arrays.copyOf(cols,pos)),x,0,z);
        }
        map.finish();
    }
    private static void distantPages() {
        var map=new WaterMap();
        float[] tops=new float[64];
        long low=SectionPos.asLong(-2,-1,-1),high=SectionPos.asLong(-2,0,-1);
        int revision=map.revision();
        BitSet ice=new BitSet();
        ice.set(2);
        map.insertTile(low,new Tile(new float[]{
                8.5f,15.875f,.5f, 8.5f,13,.5f,
                9.5f,16,.5f, 9.5f,16,.5f, 7.5f,16,.5f},ice));
        map.insertTile(high,new Tile(new float[]{15.5f,.25f,7.5f}));
        require(map.revision()!=revision && map.page(-3,-2,0,tops) &&
                tops[0]==-.125f && tops[1]==DRY && tops[2]==DRY && tops[63]==.25f,
                "Negative page, vertical seam, frozen duplicate and dry bank");
        require(map.page(-3,-2,-3,tops) && tops[0]==-3 && tops[63]==DRY,"Independent water levels");
        require(map.page(-4,-2,0,tops) && tops[7]==0 && tops[0]==DRY,"Adjacent water page");
        revision=map.revision();
        map.insertTile(low,new Tile(new float[]{9.5f,16,.5f}));
        require(map.revision()!=revision && map.page(-3,-2,0,tops) && tops[0]==DRY && tops[1]==0,
                "Water section replacement");
        revision=map.revision();
        map.remove(low);
        map.remove(high);
        require(map.revision()!=revision && !map.present() && !map.page(-3,-2,0,tops)
                && tops[1]==DRY && tops[63]==DRY,"Removed sections leave no water");
    }
    static void run() {
        contacts();
        distantPages();
        var scene=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        require(!WaterPass.hasWaterPaths(scene,false,false),"Dry scene scheduled scattering");
        require(WaterPass.hasWaterPaths(scene,true,false) && WaterPass.hasWaterPaths(scene,false,true),
                "Distant water or submerged eye must not require local sheets");
        scene.putInt(Frame.EFFECTS,DistantTerrain.ENABLED);
        for(int mode:new int[]{DistantTerrain.DH_MATERIALS,DistantTerrain.SG_MATERIALS,
                DistantTerrain.SG_COLOR,DistantTerrain.SG_TRANSLUCENT}) {
            scene.putInt(Frame.DISTANT+12,mode);
            require(WaterPass.hasWaterPaths(scene,false,false)==
                    (mode==DistantTerrain.DH_MATERIALS || mode==DistantTerrain.SG_MATERIALS),"LOD water mode "+mode);
        }
        require(WaterPass.LIGHT==WindSpectrum.RES && WaterPass.FOCUS<=WaterPass.GRID && WaterPass.FOCUS%8==0,
                "Wind, caustic scatter, clear and filter dispatch extents");
        WaterMap m=new WaterMap();
        require(m.begin(.3,1,0),"Initial grid");patch(m,true,true);
        var camera=new View(new Vec3(.3,1,0),new org.joml.Vector3f(1,0,0),
                new org.joml.Vector3f(0,1,0),new org.joml.Vector3f(0,0,-1),1,.65f,
                0,0,new RenderSize(640,360),CameraMedium.AIR,0);
        require(LightingWork.broadWater(m,camera),"Visible water missed the reflection queue");
        var puddle=new WaterMap();
        puddle.begin(.3,1,0);
        puddle.add(new Tile(new float[]{.5f,0,6.5f}),0,0,-16);
        puddle.finish();
        require(!LightingWork.broadWater(puddle,camera),"Distant single cell started the reflection queue");
        camera.forward().set(0,1,0);
        camera.up().set(0,0,1);
        require(!LightingWork.broadWater(m,camera),"Water behind the camera started the reflection queue");
        int center=16*SIDE+16;
        require(m.layers==2 && m.slot(center,0)<0,"Solid wall");
        require(m.slot(center-1,0)==0 && m.slot(center-1,-8)==1,"Vertical separation");
        require(m.fetch(center-1,0)<.12f && m.fetch(center-9,0)>.95,"Fetch follows shore");
        require(!m.begin(.85,1.2,.3),"Rebuild on every camera move");
        require(m.begin(4,-7,0),"Grid shift");patch(m,true,true);
        require(m.moveX==4 && m.slot(center-5,0)==1 && m.slot(center-5,-8)==0,"Slot reversal");
        require(m.surfaceAbove(-.5,-1,.3)==0 && m.surfaceAbove(-.5,-9,.3)==-8,"Camera sheet selection");
        var bytes=ByteBuffer.allocate(AREA*16).order(ByteOrder.nativeOrder());
        m.write(bytes);
        require((int)(bytes.getFloat((center-5)*16+8)*.5)==2,"Retain lower sheet across relabeling");
        require((int)(bytes.getFloat((center-5)*16+12)*.5)==1,"Retain upper sheet across relabeling");
        require(bytes.getFloat((AREA-1)*16+8)<2,"Newly exposed columns clear");
        var wind=ByteBuffer.allocate(WindSpectrum.BYTES).order(ByteOrder.nativeOrder());
        WindSpectrum.write(wind,29999999.9375,-29999999.625,1200.0,0,Config.defaults().water(),true);
        require(!wind.hasRemaining(),"Spectrum layout");
        for(int i=0;i<wind.capacity();i+=4)require(Float.isFinite(wind.getFloat(i)),"Spectrum at world edge");
        System.out.println("  Water PASS: five contact kinds, sweep, wake, retirement, vertical sheets, shore, scrolling, wind");
    }
}
