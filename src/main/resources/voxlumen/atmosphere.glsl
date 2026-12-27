// Altitude and distances in km. Both hemispheres use the clear horizon at
// the edge of the playable world; the orbital shader takes over in space.
const ivec2 SKY_RES=ivec2(128,80);
const int SKY_BASE=2*704*704; // after both cloud maps (Volumetrics.CLOUD_PIXELS)
float daylight(){return smoothstep(-.155,.29,scene.sun.y);}
float twilight(){
    return smoothstep(-.31,-.045,scene.sun.y)*(1.-smoothstep(.025,.36,scene.sun.y));
}
