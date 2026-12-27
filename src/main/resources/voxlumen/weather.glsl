// Never interpolate precipitation type or the top of a roof across block edges.
uint weatherCell(ivec2 c) {
    if(any(greaterThan(abs(c),ivec2(10)))) return 0u;
    return scene.columns[(c.y+10)*21+c.x+10];
}
uint weatherColumn(vec2 p) {return weatherCell(ivec2(floor(p+scene.weatherOffset)));}
vec2 weatherHeights(uint column) {
    return vec2(bitfieldExtract(int(column),16,8),bitfieldExtract(int(column),24,8))-fract(scene.cloudOrigin.z);
}
float weatherFade(vec3 p) {
    float r=scene.weather.w;
    return 1.-smoothstep(.64*r,r,length(p));
}
uint weatherHash(uint x) {
    x^=x>>16;
    x*=0x7feb352du;
    x^=x>>15;
    x*=0x846ca68bu;
    return x^(x>>16);
}
float rainExposure(vec3 p) {
    if(scene.weather.w==0.)return 0.;
    uint c=weatherColumn(p.xz);
    if((c&3u)!=1u || abs(weatherHeights(c).x-p.y)>.56)return 0.;
    return scene.weather.x*weatherFade(p);
}
// Puddles use the actual rain-receiving height, even outside the vanilla
// particle radius. Each chunk stores 16x16 signed heights, eight per vec4.
float puddleExposure(vec3 p) {
    float range=min(scene.forwardFar.w,16.*float(scene.puddleRadius));
    float d=length(p);
    if(d>=range)return 0.;
    ivec2 block=scene.weatherOrigin+ivec2(floor(scene.weatherOffset+p.xz));
    ivec2 chunk=(block>>4)-(scene.weatherOrigin>>4);
    int r=int(scene.puddleRadius);
    if(any(greaterThan(abs(chunk),ivec2(r))))return 0.;
    int tile=(chunk.y+r)*(2*r+1)+chunk.x+r;
    int cell=(block.y&15)*16+(block.x&15);
    uvec4 row=scene.objects[scene.puddleStart+uint(tile*32+(cell>>3))];
    int top=bitfieldExtract(int(row[(cell>>1)&3]),(cell&1)*16,16);
    if(top==-32768 || abs(float(top)-(scene.cloudOrigin.z+p.y))>.56)return 0.;
    return scene.weather.x*(1.-smoothstep(.80*range,range,d));
}
// Walk the short local column grid exactly. Counting equally spaced point
// samples instead produces hard bands across the mist at a dry biome edge.
float weatherVisibility(vec3 origin,vec3 d,float distance) {
    if(scene.weather.w==0. || fogDensity()<=0. || airDensity()<=0.)return 1.;
    float range=min(scene.weather.w,distance),t=0.,mist=0.;
    vec2 a=origin.xz+scene.weatherOffset;
    ivec2 cell=ivec2(floor(a)),stepDir=ivec2(sign(d.xz));
    vec2 delta=1./max(abs(d.xz),vec2(1e-7));
    vec2 edge=mix(fract(a),1.-fract(a),greaterThanEqual(d.xz,vec2(0)))*delta;
    // A length-10 segment crosses at most ceil(10 * sqrt(2)) + 1 grid lines.
    for(int i=0;i<17;i++) {
        float end=min(range,min(edge.x,edge.y));
        uint c=weatherCell(cell);
        if(c!=0u) {
            float hi=origin.y+d.y*(d.y>0.?end:t);
            float len=clamp((hi-weatherHeights(c).x)/max(abs(d.y),1e-6),0.,end-t);
            mist+=len*((c&3u)==2u ? .012 : .0048);
        }
        if(end>=range)break;
        if(edge.x<edge.y) {edge.x+=delta.x;cell.x+=stepDir.x;}
        else {edge.y+=delta.y;cell.y+=stepDir.y;}
        t=end;
    }
    return exp(-scene.weather.x*(1.+1.1*scene.weather.y)*fogDensity()*airDensity()*mist*min(distance,96.)/max(.001,range));
}
vec2 rainSlope(vec3 p,float pixel) {
    float rain=rainExposure(p)*(1.-smoothstep(.013,.04,pixel));
    if(rain<=0.)return vec2(0);
    // Each cell contains a decaying capillary wave train that vanishes
    // before its support crosses a cell edge. Desynchronize neighbouring hits.
    vec2 q=2.*(p.xz+scene.weatherOffset);
    uvec2 cell=uvec2(2*scene.weatherOrigin+ivec2(floor(q)));
    uint key=weatherHash(cell.x*0x8da6b343u^cell.y*0xd8163841u);
    vec4 seed=unpackUnorm4x8(key);
    vec2 r=(fract(q)-.34-.32*seed.xy)*.5;
    float t=fract(scene.rainWaveTime*(1.+float(key&7u)*.125)+seed.z);
    float radius=length(r);
    float front=radius-.32*t;
    float slope=sin(203.*front)*exp2(-950.*front*front);
    slope*=smoothstep(0.,.035,t)*(1.-smoothstep(.12,.48,t))*(1.-smoothstep(.138,.17,radius));
    return slope*rain*(.046+.074*seed.w)*r/max(.001,radius);
}
