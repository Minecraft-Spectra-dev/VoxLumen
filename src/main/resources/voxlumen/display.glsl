// Tone-map only the world. Minecraft draws the unmodified GUI and crosshair afterward.
uint displayPixel(uvec2 p,vec3 linear) {
    vec3 x=clamp(linear,vec3(0),vec3(64))*.96;
    vec3 t=clamp(x*(2.51*x+.03)/(x*(2.43*x+.59)+.14),0,1);
    vec3 rgb=mix(12.92*t,1.055*pow(t,vec3(1.0/2.4))-.055,greaterThan(t,vec3(.0031308)));
    float dither=fract(52.982*(fract(dot(vec2(p),vec2(.06711056,.00583715)))))-.5;
    rgb+=dither/255;
    return packUnorm4x8(vec4(rgb,1));
}
