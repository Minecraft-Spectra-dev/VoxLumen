// Sun height is measured after applying the player's orbit tilt. Cloud tops
// keep receiving sunlight after the sun has set for a ground-level observer.
float daylight() { return smoothstep(-.155,.29,scene.sun.y); }
float twilight() {
    return smoothstep(-.31,-.045,scene.sun.y)*(1-smoothstep(.025,.36,scene.sun.y));
}
vec3 skyRadiance(vec3 d) {
    float day=daylight(), dusk=twilight();
    float mu=clamp(dot(scene.sun.xyz,d),-1,1);
    float y=max(d.y,0);
    float haze=exp2(-5.1*y);
    vec3 night=mix(vec3(.010,.019,.052),vec3(.027,.049,.097),haze);
    vec3 blue=mix(vec3(.033,.061,.169),vec3(.205,.325,.565),haze);
    // Retain a little biome tint while keeping the deep blue zenith in clear air.
    blue*=.91+.13*scene.sky.rgb;
    vec3 color=mix(night,blue,day);
    float toward=max(mu,0);
    float forward=toward*toward;
    forward*=forward;
    // The low broad rose band outlasts the narrow gold band near the sun.
    float horizon=exp2(-9.0*y);
    vec3 rose=vec3(.63,.117,.092)*exp2(-4.0*y)*(.18+.82*forward);
    vec3 gold=vec3(1.65,.38,.032)*horizon*(.06+.94*forward)*smoothstep(-.20,.018,scene.sun.y);
    color=mix(color,vec3(.055,.044,.146)*(.43+.57*day)+night*.35,dusk*(.35+.65*haze));
    color.b*=1-.51*dusk*exp2(-3*y)*(.45+.55*forward);
    color+=(rose+gold)*dusk;
    // Smooth light around each disc is also part of fog and diffuse skylight.
    float halo=exp2(26*(mu-1))+.65*exp2(175*(mu-1));
    color+=mix(vec3(.28,.24,.205),vec3(.94,.194,.036),dusk)*halo*smoothstep(-.15,.12,scene.sun.y);
    color+=vec3(.032,.056,.119)*exp2(-57*(1+mu))*(1-smoothstep(-.28,-.04,scene.sun.y));
    vec3 overcast=mix(vec3(.009,.014,.027),vec3(.23,.272,.332),day)*(.66+.34*haze);
    vec3 storm=mix(vec3(.004,.007,.017),vec3(.075,.103,.15),day)*(.46+.54*haze);
    return mix(mix(overcast,color,scene.sun.w),storm,scene.weather.y);
}
