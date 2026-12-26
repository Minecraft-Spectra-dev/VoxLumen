package dev.voxlumen;

/** Horizontal waterline swept in one tick. Length and beam are half-extents in blocks. */
record WaterBody(float axisX,float axisZ,float length,float beam,float moveX,float moveZ,
                 float rise,float turn,float immersion) {
    static WaterBody of(float yaw,float turn,float length,float beam,double dx,double dz,double dy,float wet) {
        return new WaterBody(-(float)Math.sin(yaw),(float)Math.cos(yaw),length,beam,
                (float)dx,(float)dz,(float)dy,turn,wet);
    }
    float reach(){
        return Math.max(length,beam)*1.35f+(float)Math.hypot(moveX,moveZ)+.25f;
    }
    // A covered swimmer leaves a progressively weaker disturbance at the surface.
    static float immersion(float surface,double feet,float height,float width,boolean boat) {
        float depth=(float)(surface-feet);
        float draft=boat?.26f:Math.clamp(width*.56f,.12f,.62f);
        float submerged=Math.clamp((depth+(boat?.13f:.02f))/draft,0,1);
        float cover=Math.max(0,depth-height);
        return submerged*(float)Math.exp(-cover/Math.max(.1f,width*.36f));
    }
}
