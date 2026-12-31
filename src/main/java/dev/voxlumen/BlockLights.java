package dev.voxlumen;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import static dev.voxlumen.Geometry.*;

/** Resolve once on the section worker, using the same immutable block snapshot as the mesh. */
public final class BlockLights {
    static final float LICHEN_COVERAGE=.22f;
    private BlockLights() {}
    public interface Link {
        List<Light> vl$lights();
        void vl$setLights(List<Light> lights);
        LeafFaces vl$leaves();
        void vl$setLeaves(LeafFaces leaves);
    }
    static int cell(int packed) {
        return Math.round(channel(packed)) | Math.round(channel(packed>>>8))<<4 | Math.round(channel(packed>>>16))<<8;
    }
    static String name(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
    }
    static int color(String id) {
        if(id.equals("nether_portal")) return BlockSpriteIndex.current().netherColor();
        if(id.equals("end_portal") || id.equals("end_gateway")) return 0x27beff;
        if(id.contains("soul")) return 0x42ceff;
        if(id.contains("redstone") && !id.contains("lamp")) return 0xff2714;
        if(id.contains("copper") && !id.contains("bulb")) return 0x42ffb8;
        if(id.contains("sea_lantern") || id.contains("beacon") || id.contains("conduit")) return 0xabfaff;
        if(id.equals("glow_lichen")) return 0xb9e5d4;
        if(id.contains("sculk") || id.contains("sea_pickle")) return 0x54ffcd;
        if(id.contains("verdant")) return 0xb6ff99;
        if(id.contains("pearlescent") || id.contains("cherry")) return 0xffaee4;
        if(id.contains("portal") || id.contains("amethyst") || id.contains("obsidian") || id.contains("respawn_anchor")) return 0xb261ff;
        if(id.contains("end_rod") || id.equals("light")) return 0xfff2ff;
        if(id.contains("lava") || id.contains("magma") || id.contains("furnace") || id.contains("fire")) return 0xff6117;
        if(id.contains("glowstone") || id.contains("ochre") || id.contains("lamp")) return 0xffb353;
        // LightSet stores linear energy. Keep the flame core near white in
        // the material, with a warmer spectrum on diffuse receivers.
        if(id.equals("torch") || id.equals("wall_torch")) return 0xff731e;
        if(id.equals("lantern")) return 0xff8a32;
        if(id.contains("candle")) return 0xff6618;
        return 0xff933d;
    }
    static Light source(String name,int level,float x,float y,float z,int mask) {
        int c=color(name);
        // Reduce each portal cell's power because an entire sheet lights
        // the same wall. Preserve the smaller coverage of individual lichens.
        float portalPower=switch(name) {
            case "nether_portal" -> .55f;
            case "end_portal" -> .16f;
            case "end_gateway" -> .45f;
            default -> 0f;
        };
        // Match standing, wall and hand torches without changing block levels,
        // light ownership, or the power of redstone, soul and copper variants.
        float coverage=portalPower>0 ? portalPower : switch(name) {
            case "glow_lichen" -> LICHEN_COVERAGE;
            case "torch", "wall_torch" -> .82f;
            default -> 1f;
        };
        return new Light(x,y,z,level*level*.026f*coverage,(c>>16)/255f,((c>>8)&255)/255f,(c&255)/255f,mask,portalPower>0);
    }
    static final class Emitter {
        final int level;
        final String id;
        final boolean solid;
        float x0=1,y0=1,z0=1,x1,y1,z1;
        int mask;
        List<Light> tips;
        boolean partial, any;
        Emitter(String id,int level,boolean solid) { this.id=id; this.level=level; this.solid=solid; }
        void include(Layer layer,int model) {
            any=true;
            int plane=plane(corners(layer,model));
            if(plane>=0) mask|=1<<plane;
            else partial=true;
            for(int k=0;k<4;k++) {
                float x=layer.coordinate(model,k,0),y=layer.coordinate(model,k,1),z=layer.coordinate(model,k,2);
                x0=Math.min(x0,x); y0=Math.min(y0,y); z0=Math.min(z0,z);
                x1=Math.max(x1,x); y1=Math.max(y1,y); z1=Math.max(z1,z);
            }
        }
        Light finish(int key) {
            // Lava is not a solid block. Interior cells of a lake still report
            // emission 15, but have no faces, and would evict exposed sources
            // from the direct sampler's finite list. Keep invisible light blocks.
            if(!any && (solid || id.equals("lava"))) return null;
            int sides=partial?0:mask;
            float x=.5f,y=.5f,z=.5f;
            if(any && sides==0) {
                x=(x0+x1)*.5f; y=(y0+y1)*.5f; z=(z0+z1)*.5f;
                if(id.endsWith("torch")) y=id.contains("wall")?.91f:.72f;
                else if(id.contains("candle")) y=y1+.045f;
                else if(id.contains("campfire")) y=.48f;
                else if(id.contains("lantern")) y=y0+.32f;
            }
            return source(id,level,(key&15)+Math.clamp(x,.04f,.96f),((key>>4)&15)+Math.clamp(y,.04f,.96f),
                    (key>>8)+Math.clamp(z,.04f,.96f),sides);
        }
    }
    static void bind(Emitter[] emitters,Layer layer) {
        if(layer==null) return;
        var faces=layer.faces();
        for(int i=0;i<faces.length;i+=3) {
            int key=cell(faces[i]);
            var light=key<0 || key>=4096 || emitters==null ? null : emitters[key];
            int model=faces[i+2];
            int flags=layer.materials()[model];
            if((flags&WATER)!=0 || (light!=null && light.id.equals("beacon") &&
                    ((flags&GLASS)!=0 || (flags&(15<<EMISSION))==0))) light=null;
            // Position uses 24 bits. Its remaining byte is per instance, unlike a shared BakedQuad.
            faces[i]=(faces[i]&0xffffff)|0x80000000|((light==null?0:light.level)<<24);
            if(light==null)continue;
            // Tag the block instance even if a resource pack changes its sprite path.
            if(light.id.equals("nether_portal")) faces[i]|=NETHER_PORTAL;
            else if((flags&GLASS)==0 && light.id.equals("glow_lichen")) {
                faces[i]|=LICHEN_INSTANCE;
                var lichen=BlockSpriteIndex.current().lichen();
                if(lichen!=null && lichen.project(light,layer,model,key))continue;
            }
            light.include(layer,model);
        }
        pairCutouts(layer);
    }
    public static List<Light> capture(SectionPos section,RenderSectionRegion region,SectionCompiler.Results results) {
        var blocks=scan(section,region);
        ((Link)(Object)results).vl$setLeaves(blocks.leaves());
        for(var mesh:results.renderedLayers.values()) bind(blocks.emitters(),((LayerLink)mesh).vl$get());
        return finish(blocks.emitters());
    }
    record Blocks(Emitter[] emitters,LeafFaces leaves) {}
    static Blocks scan(SectionPos section,BlockAndTintGetter region) {
        var origin=section.origin();
        var at=new BlockPos.MutableBlockPos();
        Emitter[] emitters=null;
        LeafFaces leaves=null;
        BlockState previous=null;
        boolean isLeaf=false;
        for(int k=0;k<4096;k++) {
            var state=region.getBlockState(at.set(origin.getX()+(k&15),origin.getY()+((k>>4)&15),origin.getZ()+(k>>8)));
            if(state!=previous) {
                isLeaf=LeafFaces.leaf(state);
                previous=state;
            }
            if(isLeaf) {
                if(leaves==null)leaves=new LeafFaces();
                leaves.capture(k,origin,at,region);
            }
            int level=state.getLightEmission();
            if(level<=0) continue;
            if(emitters==null) emitters=new Emitter[4096];
            emitters[k]=new Emitter(name(state),Math.min(15,level),state.isSolidRender());
        }
        return new Blocks(emitters,leaves);
    }
    static List<Light> finish(Emitter[] emitters) {
        if(emitters==null) return List.of();
        var out=new ArrayList<Light>();
        for(int k=0;k<4096;k++) if(emitters[k]!=null) {
            if(emitters[k].tips!=null) {
                out.addAll(emitters[k].tips);
                continue;
            }
            var emitter=emitters[k];
            var light=emitter.finish(k);
            if(light==null)continue;
            if(emitter.partial && (emitter.id.equals("cave_vines") || emitter.id.equals("cave_vines_plant"))) {
                // A point on the shared axis of the crossed quads is tangent
                // to every leaf on the vine. Use the centres of the two halves
                // of the fruit cluster, preserving its power and block owner.
                float dx=Math.min((emitter.x1-emitter.x0)*.25f,.46f-Math.abs(light.x()-(k&15)-.5f));
                if(dx>0) {
                    out.add(new Light(light.x()-dx,light.y(),light.z(),light.intensity()*.5f,light.r(),light.g(),light.b(),0));
                    out.add(new Light(light.x()+dx,light.y(),light.z(),light.intensity()*.5f,light.r(),light.g(),light.b(),0));
                    continue;
                }
            }
            out.add(light);
        }
        return List.copyOf(out);
    }
}
