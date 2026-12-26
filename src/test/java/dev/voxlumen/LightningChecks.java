package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

final class LightningChecks {
    private static void require(boolean ok,String problem) { if(!ok)throw new AssertionError(problem); }

    private static int node(ByteBuffer tree,int at,int parent) {
        for(int i=0;i<32;i+=4)require(Float.isFinite(tree.getFloat(at+i)),"Non-finite lightning node");
        float power=tree.getFloat(at+12),width=tree.getFloat(at+28);
        require(width>0 && width<.1 && power!=0,"Channel radius or power");
        for(int i=0;i<12;i+=4) {
            float a=tree.getFloat(at+i),b=tree.getFloat(at+i+16);
            if(power<0)require(b>=a,"Inverted bounding box");
            if(parent>=0)require(tree.getFloat(parent+i)<=Math.min(a,b) &&
                    tree.getFloat(parent+i+16)>=Math.max(a,b) && tree.getFloat(parent+28)>=width,
                    "Channel escaped parent bounds");
        }
        if(power>0)return at+32;
        int sibling=node(tree,at+32,at);
        int end=node(tree,sibling,at);
        require(end==at-16*power,"Invalid subtree skip distance");
        return end;
    }
    static void run() {
        var a=new LightningPath(345,500);
        require(Arrays.equals(a.tree,new LightningPath(345,500).tree),"Fixed-seed lightning changed");
        require(!Arrays.equals(a.tree,new LightningPath(346,500).tree),"Lightning ignores return stroke seed");
        for(int i=0;i<16;i++) {
            var arc=new LightningPath(i,i%2==0?10000:96);
            var tree=ByteBuffer.wrap(arc.tree).order(ByteOrder.nativeOrder());
            require(arc.crown.y==(i%2==0?4096.:128.) && tree.capacity()<=LightningPath.MAX_BYTES &&
                    node(tree,0,-1)==tree.capacity(),"Lightning height or byte budget");
        }
        var scene=ByteBuffer.allocate(Frame.SCENE_BYTES).order(ByteOrder.nativeOrder());
        int end=Frame.HEADER+16*Frame.MAX_INSTANCES;
        scene.position(end).putLong(end-8,1234567L);
        var strikes=new Lightning();
        for(int i=0;i<Lightning.LIMIT+2;i++)strikes.add(a,new Vec3(i+.125,-4,-200),.7f);
        strikes.write(scene);
        require(scene.getInt(Lightning.COUNT)==Lightning.LIMIT && scene.getLong(end-8)==1234567L &&
                scene.position()==end+a.tree.length*Lightning.LIMIT,"Instance or lightning range overlap");
        for(int i=0;i<Lightning.LIMIT;i++) {
            int head=Weather.END+i*Lightning.STRIDE;
            int first=Frame.HEADER+scene.getInt(head+28)*16;
            int last=Frame.HEADER+scene.getInt(head+44)*16;
            require(first==end+i*a.tree.length && last-first==a.tree.length &&
                    scene.getFloat(head)==i+.125f && scene.getFloat(head+12)==.7f &&
                    scene.getFloat(head+20)==496 && scene.getFloat(head+36)==0,"Strike header");
        }
        new Lightning().write(scene.position(Frame.HEADER));
        require(scene.getLong(Lightning.COUNT)==0 && scene.position()==Frame.HEADER,"Stale bolt after despawn");
        require(Lightning.pulse(1,0,false)==1 && Lightning.pulse(-2,0,false)==0,"Lightning timing");
        float previous=1;
        for(int life=2;life>=-4;life--)for(int i=0;i<40;i++) {
            float value=Lightning.pulse(life,i/40f,false);
            require(value>=0 && value<=previous+.0001f && Lightning.pulse(life,i/40f,true)==-1,"Flash envelope");
            previous=value;
        }
        System.out.println("  Lightning PASS: hierarchy, bounds, return strokes, fade, accessibility and upload limits");
    }
}
