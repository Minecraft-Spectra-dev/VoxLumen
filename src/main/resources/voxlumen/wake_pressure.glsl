float hull(vec2 q) {
    float x=max(0.,1.-dot(q,q));
    return x*x;
}
// The analytic displacement also covers a first-person body or culled mesh.
// A moving waterline pushes a crest ahead and leaves a depression behind.
// Rotating in place moves water even if translational velocity is zero.
float bodyPressure(Contact e,vec2 offset) {
    vec2 f=e.shape.xy;
    mat2 frame=mat2(f,vec2(-f.y,f.x));
    vec2 now=offset*frame,old=(offset+e.motion.xy)*frame;
    float turn=e.motion.w;
    old=(old+turn*vec2(-old.y,old.x))*inversesqrt(1.+turn*turn);
    vec2 size=e.shape.zw;
    vec2 d=now/size;
    float r2=dot(d,d);
    float change=hull(d)-hull(old/size);
    float heave=clamp(e.motion.z/size.y,-1.,1.);
    vec2 flow=e.impulse.yz*frame;
    float radial=dot(d,flow);
    float head=radial*exp(-1.25*r2);
    // The two shear layers leaving the aft shoulders carry an outward
    // impulse. Work in track coordinates so reversing and drifting also
    // move the wake to the downstream side of the hull.
    float broad=smoothstep(.28,.59,size.y)*dot(flow,flow);
    vec2 aft=vec2(radial+.64,abs(flow.x*d.y-flow.y*d.x)-.89)*vec2(2.55,2.78);
    float r=dot(aft,aft);
    float split=(r-1.+1.25*aft.y-.61*aft.x)*exp(-r)*broad;
    return e.impulse.w*(1.48*change+heave*(r2-1.)*exp(-r2)) + e.impulse.x*(1.22*head+1.48*split);
}
float wakePressure(Contact e,vec2 xz,float y) {
    vec2 d=(xz-e.site.xy)/e.site.w;
    float r2=dot(d,d);
    bool body=e.impulse.w>0.;
    if(abs(y-e.site.z)>=STEP_HEIGHT || r2>(body?1.:7.84))return 0.;
    if(!connected(xz,e.site.xy,y))return 0.;
    if(body)return bodyPressure(e,xz-e.site.xy);
    // Zero-mean impact profile and a signed dipole along the trajectory.
    return e.impulse.x*(r2-1.-.95*dot(d,e.impulse.yz))*exp(-r2);
}

void advanceWave(inout float h,inout float v,inout float foam,float flux,float foamSum,float foamCount,float d) {
    const float dt=1./60.;
    float damping=1.06+10.*(1.-smoothstep(0.,2.,d));
    // Symplectic Euler. Maximum Courant number 2.2 * 10 / 60 = 0.367.
    v=(v+dt*float(SUB*SUB)*flux)*exp(-dt*damping);
    h+=dt*v;
    // Gently diffuse foam along open water so wakes stay smooth without bloating into a slab.
    float neighborFoam=foamCount>0.?foamSum/foamCount:foam;
    foam=mix(foam,neighborFoam,.07)*exp(-dt*2.35);
    // Aeration on breaking crests and at the moving waterline, never spray.
    foam=max(foam,smoothstep(.08,.46,-flux)*smoothstep(.014,.075,h));
}

uvec2 storeWave(float h,float v,float wet,float foam,float kick,float displaced) {
    h+=.115*displaced;
    foam=max(foam,smoothstep(.38,1.65,abs(kick)+2.2*abs(displaced)));
    return uvec2(packHalf2x16(clamp(vec2(h,v),vec2(-.17,-5.),vec2(.17,5.))),
                 packHalf2x16(vec2(wet,foam)));
}
