layout(set=0,binding=6,std430) readonly buffer Filtered { uvec4 data[]; } filtered;
layout(set=0,binding=8,std430) readonly buffer LightGuides { uvec4 data[]; } guides;

void unpackGuide(uvec4 g,out vec3 direct,out vec3 response) {
    vec2 pair=unpackHalf2x16(g.y);
    direct=vec3(unpackHalf2x16(g.x),pair.x);
    response=vec3(pair.y,unpackHalf2x16(g.z));
}

// Snow and thin ice reveal small errors in indirect lighting. Gather a sparse
// second ring after temporal resolve, without feeding the blur back into history.
vec3 composeLight(ivec2 p,uvec4 raw,uvec4 g) {
    vec3 direct,response;
    unpackGuide(g,direct,response);
    Sample center=decodeSample(raw);
    center.packed=geometryOf(center.packed);
    uint quality=scene.mode.z&255u;
    bool ice=(raw.y>>31)!=0u;
    float gain=ice?1.-smoothstep(12.,36.,float((raw.y>>16)&127u)):smoothstep(.5,.8,luma(response));
    if(quality!=0u && scene.mode.y>1u && gain>0 &&
            (center.packed&(SKY_BIT|HAND_BIT|MOVING_BIT))==0u && (ice || (center.packed&SPEC_BIT)==0u)) {
        float sigma=unpackHalf2x16(raw.y&0x7f800000u).y;
        float mean=luma(center.rgb);
        gain*=smoothstep(.14,.65,sigma/(mean+.01));
        if(gain>0) {
            float age=float((raw.y>>16)&127u);
            float limit=.002+.06*mean+sigma*inversesqrt(max(1.,age)*(quality==2u?3.:1.5));
            vec3 total=center.rgb;
            float weights=1;
            int radius=quality==2u?3:2;
            vec3 normal=normalOf(center.packed);
            float plane=dot(normal,rayDirection(p))*center.depth;
            for(int y=-1;y<=1;y++) for(int x=-1;x<=1;x++) {
                if(x==0 && y==0) continue;
                ivec2 at=p+radius*ivec2(x,y);
                if(any(lessThan(at,ivec2(0))) || any(greaterThanEqual(at,ivec2(scene.dims.xy)))) continue;
                uvec4 neighbor=filtered.data[addressOf(at)];
                if(((neighbor.y^raw.y)>>31)!=0u)continue;
                Sample tap=decodeSample(neighbor);
                if(geometryOf(tap.packed)!=center.packed) continue;
                // Compare planes even at grazing angles.
                // An adjacent thin snow layer can have the same normal.
                if(abs(plane-dot(normal,rayDirection(at))*tap.depth)>.009+.0016*center.depth) continue;
                float d=(luma(tap.rgb)-mean)/limit;
                float w=(x*y==0?.9:.6)/(1+d*d);
                total+=w*tap.rgb;
                weights+=w;
            }
            center.rgb=mix(center.rgb,total/weights,gain*(quality==2u?1.:.68));
        }
    }
    return direct+response*center.rgb;
}
