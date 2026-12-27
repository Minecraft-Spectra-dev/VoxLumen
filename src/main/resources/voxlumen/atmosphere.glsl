// Altitude and distances in km. Both hemispheres use the clear horizon at
// the edge of the playable world; the orbital shader takes over in space.
float daylight(){return smoothstep(-.155,.29,scene.sun.y);}
float twilight(){
    return smoothstep(-.31,-.045,scene.sun.y)*(1.-smoothstep(.025,.36,scene.sun.y));
}
