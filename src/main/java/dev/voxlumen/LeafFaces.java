package dev.voxlumen;

import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import java.util.BitSet;
import static dev.voxlumen.Geometry.*;

/** Worker-only occupancy, including a one-block border from the same snapshot as the mesh. */
public final class LeafFaces {
    private static final int SIDE=18;
    private static final int[] STEP={-1,1,-SIDE,SIDE,-SIDE*SIDE,SIDE*SIDE};
    private final BitSet cells=new BitSet(SIDE*SIDE*SIDE);

    static boolean leaf(BlockState state) {
        return state.getBlock() instanceof LeavesBlock || (!state.isAir() && state.is(BlockTags.LEAVES));
    }
    private static int index(int x,int y,int z) { return x+1+SIDE*(y+1+SIDE*(z+1)); }
    void add(int x,int y,int z) { cells.set(index(x,y,z)); }
    void capture(int cell,BlockPos origin,BlockPos.MutableBlockPos at,RenderSectionRegion region) {
        int x=cell&15,y=(cell>>4)&15,z=cell>>8;
        add(x,y,z);
        // Only look outside the section for leaves on its boundary.
        if(x==0 && leaf(region.getBlockState(at.setWithOffset(origin,-1,y,z))))add(-1,y,z);
        if(x==15 && leaf(region.getBlockState(at.setWithOffset(origin,16,y,z))))add(16,y,z);
        if(y==0 && leaf(region.getBlockState(at.setWithOffset(origin,x,-1,z))))add(x,-1,z);
        if(y==15 && leaf(region.getBlockState(at.setWithOffset(origin,x,16,z))))add(x,16,z);
        if(z==0 && leaf(region.getBlockState(at.setWithOffset(origin,x,y,-1))))add(x,y,-1);
        if(z==15 && leaf(region.getBlockState(at.setWithOffset(origin,x,y,16))))add(x,y,16);
    }

    /** Keep the atlas, models, water joins and original layout available for live toggling. */
    public Terrain cull(Terrain terrain) {
        var raw=terrain.forFire(false);
        var solid=cull(raw.solid());
        var cutout=cull(raw.cutout());
        var translucent=cull(raw.translucent());
        if(solid==raw.solid() && cutout==raw.cutout() && translucent==raw.translucent())return terrain;
        return new Terrain(solid,cutout,translucent,raw.lights());
    }

    private Layer cull(Layer layer) {
        if(layer==null)return null;
        int[] faces=layer.faces(),steps=null;
        BitSet hidden=null;
        for(int i=0;i<faces.length;i+=3) {
            int pos=faces[i],model=faces[i+2];
            if((layer.materials()[model]&WATER)!=0)continue;
            float x=channel(pos),y=channel(pos>>>8),z=channel(pos>>>16);
            // Leave offset models, crossed foliage and partial faces untouched.
            if(x!=(int)x || y!=(int)y || z!=(int)z || (((int)x|(int)y|(int)z)&~15)!=0)continue;
            int cell=index((int)x,(int)y,(int)z);
            if(!cells.get(cell))continue;
            // One baked cube face can occur thousands of times in the same canopy.
            if(steps==null)steps=new int[layer.materials().length];
            if(steps[model]==0) {
                int side=plane(corners(layer,model));
                steps[model]=side<0?Integer.MIN_VALUE:STEP[side];
            }
            if(steps[model]==Integer.MIN_VALUE || !cells.get(cell+steps[model]))continue;
            if(hidden==null)hidden=new BitSet(layer.count());
            hidden.set(i/3);
        }
        return hidden==null?layer:layer.without(hidden);
    }
}
