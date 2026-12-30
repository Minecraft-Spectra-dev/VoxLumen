package dev.voxlumen;

import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import org.joml.Vector3f;
import java.nio.ByteBuffer;
import static dev.voxlumen.Geometry.*;

final class HeldLights {
    private final Hand left=new Hand(),right=new Hand();
    Hand get(boolean isLeft) { return isLeft?left:right; }
    void update(LevelRenderState level,boolean enabled) {
        left.clear(); right.clear();
        var player=level.playerRenderState;
        var camera=level.cameraRenderState;
        if(!enabled || !player.hasPlayer || camera.isPanoramicMode || camera.entityRenderState.isSleeping) return;
        var avatar=player.avatarRenderState;
        var hands=player.firstPersonHandsAndItems;
        boolean mainLeft=avatar!=null && avatar.mainArm==HumanoidArm.LEFT;
        for(int side=-1;side<=1;side+=2) {
            var hand=get(side<0);
            boolean main=(side<0)==mainLeft;
            if(camera.isFirstPerson) {
                hand.read(main?hands.mainHandItem:hands.offHandItem);
                camera.orientation.transform(hand.center.set(side*.31f,-.26f,-.44f));
                hand.clampToEye();
            } else if(avatar!=null) {
                hand.read(side<0?avatar.leftHandItemStack:avatar.rightHandItemStack);
                float a=(float)Math.toRadians(avatar.bodyRot);
                hand.center.set((float)(avatar.x-camera.pos.x),(float)(avatar.y-camera.pos.y)+avatar.eyeHeight*.65f,
                        (float)(avatar.z-camera.pos.z)).add(new Vector3f(-side*.4f,0,.26f).rotateY(-a));
            }
        }
    }
    void addTo(LightSet lights) { left.addTo(lights); right.addTo(lights); }
    static final class Hand {
        final Vector3f center=new Vector3f();
        String name="";
        int level,glass;
        void clear() { name=""; level=glass=0; center.zero(); }
        void read(ItemStack stack) {
            if(stack==null || stack.isEmpty()) return;
            // Glow berries place cave vines whose default state has no fruit.
            if(stack.is(net.minecraft.world.item.Items.GLOW_BERRIES)) {
                name="glow_berries";
                level=8;
                return;
            }
            if(stack.getItem() instanceof BlockItem block) {
                var state=block.getBlock().defaultBlockState();
                var props=stack.get(DataComponents.BLOCK_STATE);
                if(props!=null) state=props.apply(state);
                name=BlockLights.name(state);
                glass=Geometry.glass(name);
                // The item has no attached side, so the default lichen state reports zero.
                if (stack.is(net.minecraft.world.item.Items.GLOW_LICHEN))
                    state=state.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.DOWN,true);
                level=state.getLightEmission();
            } else {
                name=BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
                level=switch(name) {
                    case "lava_bucket","glowstone_dust","blaze_rod","blaze_powder","fire_charge" -> 12;
                    case "glow_ink_sac","magma_cream","prismarine_crystals" -> 8;
                    default -> 0;
                };
            }
        }
        void locate(ByteBuffer mesh,int start) {
            if(level==0 || start>=mesh.position()) return;
            float x0=Float.MAX_VALUE,y0=x0,z0=x0,x1=-x0,y1=x1,z1=x1;
            for(int i=start;i+STRIDE<=mesh.position();i+=STRIDE) {
                float x=mesh.getFloat(i),y=mesh.getFloat(i+4),z=mesh.getFloat(i+8);
                x0=Math.min(x,x0); y0=Math.min(y,y0); z0=Math.min(z,z0);
                x1=Math.max(x,x1); y1=Math.max(y,y1); z1=Math.max(z,z1);
            }
            center.set((x0+x1)*.5f,(y0+y1)*.5f,(z0+z1)*.5f);
            clampToEye();
        }
        void clampToEye() {
            // First-person models are overlays and can extend beyond a wall. Keep the
            // physical light inside the player's 0.3-block collision radius.
            if(center.lengthSquared()>.25f*.25f) center.normalize(.25f);
        }
        void addTo(LightSet lights) {
            if(level>0) lights.hand(BlockLights.source(name,level,center.x,center.y,center.z,0));
        }
    }
}
