package dev.voxlumen;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.material.FluidIds;
import static dev.voxlumen.Geometry.*;

/** Mark shared ice/liquid faces while the section worker still has the one-block halo.
 * Water has an inset of about 0.001 blocks. Tracing it as an extra air gap depends on
 * the triangle, slope and ray bias. The ice face owns that interface in both directions. */
public final class IceBoundary {
    private IceBoundary() {}
    static final int JOIN=1<<30;
    private static final Direction[] SIDE={Direction.WEST,Direction.EAST,Direction.DOWN,
            Direction.UP,Direction.NORTH,Direction.SOUTH};

    static int planeOf(Layer layer,int model) {
        for(int axis=0;axis<3;axis++){
            float low=2,high=-1;
            for(int k=0;k<4;k++){
                float c=layer.coordinate(model,k,axis);
                low=Math.min(low,c);high=Math.max(high,c);
            }
            if(high<.01f)return 2*axis;
            if(low>.99f)return 2*axis+1;
        }
        return 3; // Non-planar liquid top.
    }

    static int mark(int pos,float waterHeight){
        // The position word belongs to this instance, unlike the shared baked material.
        return 0x80000000|JOIN|(pos&0xffffff)|(Math.clamp(Math.round(waterHeight*63),0,63)<<24);
    }

    public static void bind(SectionPos section,RenderSectionRegion region,SectionCompiler.Results results) {
        var mesh=results.renderedLayers.get(ChunkSectionLayer.TRANSLUCENT);
        if(mesh==null)return;
        Layer layer=((LayerLink)mesh).vl$get();
        if(layer==null)return;
        var at=new BlockPos.MutableBlockPos();
        var origin=section.origin();
        bind(layer,(x,y,z)->{
            var state=region.getBlockState(at.setWithOffset(origin,x,y,z));
            if(state.getBlock() instanceof IceBlock)return ICE;
            var water=state.getFluidState();
            return water.is(FluidIds.WATER)?Math.round(9*water.getHeight(region,at)):0;
        });
    }

    // Section-local coordinates include a one-block halo. Values are ICE,
    // zero for dry cells, or the water height in ninths.
    @FunctionalInterface interface Cells { int get(int x,int y,int z); }

    static void bind(Layer layer,Cells cells) {
        int[] faces=layer.faces(),materials=layer.materials();
        for(int i=0;i<faces.length;i+=3) {
            int model=faces[i+2],flags=materials[model];
            int position=faces[i],cell=BlockLights.cell(position);
            int x=cell&15,y=(cell>>4)&15,z=cell>>8;
            // Resource packs may give an ice block a different sprite.
            boolean liquid=(flags&WATER)!=0;
            if(!liquid && cells.get(x,y,z)!=ICE)continue;
            var side=SIDE[planeOf(layer,model)];
            int neighbor=cells.get(x+side.getStepX(),y+side.getStepY(),z+side.getStepZ());
            if(liquid){
                // Keep the free surface in a real gap above a shallow stream.
                if(neighbor==ICE && (side!=Direction.UP || cells.get(x,y,z)>=8))faces[i]=mark(position,1);
            } else {
                boolean wet=neighbor!=ICE && neighbor>0 && (side!=Direction.DOWN || neighbor>=8);
                float fill=wet?(side.getAxis().isVertical()?1:neighbor/9f):0;
                faces[i]=mark(position,fill);
            }
        }
    }
}
