// One bank per 4x4 patch. The 64-patch period matches the wrapped camera
// coordinates. Local axes are horizontal xz followed by height.
struct BlockBank {
    vec2 center, halfSize;
    float wing, opacity;
    vec2 flip;
    bool swapAxes;
};
BlockBank blockBank(vec2 cell,float cover) {
    uvec2 id=uvec2(ivec2(cell)&63);
    uint bits=(id.x+64u*id.y+713u)*747796405u+2891336453u;
    bits=((bits>>((bits>>28u)+4u))^bits)*277803737u;
    bits^=bits>>22u;
    vec4 seed=unpackUnorm4x8(bits);
    float occupancy=smoothstep(seed.x*.94,seed.x*.94+.06,cover*(1.85-.85*cover));
    float len=1.+floor(seed.y*2.98);
    float wing=seed.z<.66 && len>1.?1.:0.;
    vec2 span=vec2(len,1.+wing);
    bool swapAxes=(bits&1u)!=0u;
    vec2 size=swapAxes?span.yx:span;
    vec2 center=.5*size+.17+(3.66-size)*vec2(seed.w,fract(seed.z*8.31));
    return BlockBank(center,.5*span,wing,occupancy,
                     vec2((bits&2u)==0u?1.:-1.,(bits&4u)==0u?1.:-1.),swapAxes);
}
float blockRect(vec2 q,vec2 halfSize) {
    vec2 v=abs(q)-halfSize;
    return length(max(v,0.))+min(max(v.x,v.y),0.);
}
float blockDistance(vec3 q,BlockBank bank,float depth) {
    vec2 p=(q.xy-bank.center)*bank.flip;
    if(bank.swapAxes) p=p.yx;
    float r=min(.125,depth*.39);
    float plane=blockRect(p+vec2(0.,bank.wing*.5),vec2(bank.halfSize.x,.5)-r);
    if(bank.wing>0.) {
        float elbow=blockRect(p-vec2(bank.halfSize.x-.5,0.),vec2(.5,1.)-r);
        float join=max(.0,.095-abs(plane-elbow));
        plane=min(plane,elbow)-join*join*(.25/.095);
    }
    // Extrude the footprint after joining its arms. No seam in the lit bevel.
    vec2 edge=vec2(plane,abs(q.z)-.5*depth+r);
    return length(max(edge,0.))+min(max(edge.x,edge.y),0.)-r;
}
