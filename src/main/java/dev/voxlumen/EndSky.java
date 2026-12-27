package dev.voxlumen;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType.Skybox;
import net.minecraft.world.phys.Vec3;

/** Dragon tracking is independent of entity frustum culling. */
final class EndSky {
    private EndSky() {}

    static float fight(LevelRenderState state) {
        return state.skyRenderState.skybox==Skybox.END
                ? ((Weather.Link)state.cameraRenderState).vl$weather().endFight : 0;
    }

    static float extract(ClientLevel level,Vec3 eye,float partial) {
        if(level.dimension()!=Level.END || level.dimensionType().skybox()!=Skybox.END) return 0;
        float island=islandWeight(eye.x,eye.z);
        if(island==0) return 0;
        float fight=0;
        for(var part:level.dragonParts()) {
            var dragon=part.parentMob;
            if(part!=dragon.head || dragon.isRemoved()) continue;
            // Ignore dragons on outer islands. Another living dragon still
            // takes precedence over one in the death animation.
            float influence=islandWeight(dragon.getX(),dragon.getZ())*deathWeight(dragon.dragonDeathTime,partial);
            fight=Math.max(fight,influence);
        }
        return island*fight;
    }

    private static float fade(float t) {
        float x=Math.clamp(t,0,1);
        return 1-x*x*(3-2*x);
    }

    static float islandWeight(double x,double z) {
        return fade((float)((x*x+z*z-128*128)/(224*224-128*128)));
    }

    // Vanilla removes the dragon at the end of its 200-tick death sequence.
    static float deathWeight(int ticks,float partial) {
        return ticks==0 ? 1 : fade((ticks+partial)/200f);
    }
}
