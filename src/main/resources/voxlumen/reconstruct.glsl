layout(set=0,binding=6,std430) readonly buffer Filtered { uvec4 data[]; } filtered;
layout(set=0,binding=8,std430) readonly buffer LightGuides { uvec4 data[]; } guides;

void unpackGuide(uvec4 g,out vec3 direct,out vec3 response) {
    vec2 pair=unpackHalf2x16(g.y);
    direct=vec3(unpackHalf2x16(g.x),pair.x);
    response=vec3(pair.y,unpackHalf2x16(g.z));
}

// Snow, thin ice and newly visible skyless surfaces reveal small errors in
// indirect lighting. Never feed the second ring back into temporal history.
vec3 composeLight(ivec2 p,uvec4 raw,uvec4 g) {
    if(frozenScene()) return decodeSample(raw).rgb;
    vec3 direct,response;
    unpackGuide(g,direct,response);
    Sample center=decodeSample(raw);
    if(usesNrd()) return direct+response*center.rgb;
    center.packed=geometryOf(center.packed);
    uint quality=scene.mode.z&255u;
    bool ice=(raw.y>>31)!=0u;
    float age=float((raw.y>>16)&127u);
    float gain=ice?1.-smoothstep(12.,36.,age):smoothstep(.5,.8,luma(response));
    // In the Nether a single secondary hit on an unlisted lava cell can
    // dominate the first few frames. Only borrow diffuse irradiance from
    // receivers without local shadows. Keep the primary albedo and emission.
    float warmup=scene.sky.w<.5 && !ice && (raw.w&LOCAL_MASK)==0u && scene.mode.w==IN_AIR && any(greaterThan(response,vec3(0)))
            ? 1.-smoothstep(4.,16.,age) : 0.;
    // Fresh cave estimates have correlated patches after the 5x5 resolve.
    // Sample outside that footprint only until temporal history takes over.
    float cave=scene.environmentGain.w>0. && quality==2u && !ice && !progressiveRendering() &&
            (raw.w&LOCAL_MASK)!=LOCAL_MASK ? 1.-smoothstep(3.,24.,age) : 0.;
    if(quality!=0u && scene.mode.y>1u && (gain>0 || warmup>0 || cave>0) &&
            (center.packed&(SKY_BIT|HAND_BIT|MOVING_BIT))==0u && (ice || (center.packed&SPEC_BIT)==0u)) {
        float sigma=unpackHalf2x16(raw.y&0x7f800000u).y;
        float mean=luma(center.rgb);
        gain=max(max(cave,warmup),gain*smoothstep(.14,.65,sigma/(mean+.01)));
        if(gain>0) {
            float limit=.002+.06*mean+sigma*inversesqrt(max(1.,age)*(quality==2u?3.:1.5));
            vec3 total=center.rgb;
            float weights=1;
            int radius=cave>0.?14:quality==2u?3:2;
            vec3 local=cave>0.?lightOf(raw.w):vec3(0);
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
                float threshold=limit;
                if(warmup>0.) {
                    if((neighbor.w&LOCAL_MASK)!=0u)continue;
                    // Use the uncertainty of both estimates. A tap that happened
                    // to miss the source has zero variance but is not certain.
                    float otherSigma=unpackHalf2x16(neighbor.y&0x7f800000u).y;
                    float otherAge=float((neighbor.y>>16)&127u);
                    threshold=max(limit,.002+.06*luma(tap.rgb)+otherSigma*inversesqrt(max(1.,otherAge)*(quality==2u?3.:1.5)));
                }
                if(cave>0.) {
                    // Reject unstable shadow edges and retain the light at
                    // this pixel. Albedo and direct illumination never move.
                    if((neighbor.w&LOCAL_MASK)==LOCAL_MASK)continue;
                    tap.rgb=max(vec3(0),tap.rgb+local-lightOf(neighbor.w));
                    threshold=max(threshold,.032+.18*mean);
                }
                float d=(luma(tap.rgb)-mean)/threshold;
                float w=(x*y==0?.9:.6)/(1+d*d);
                total+=w*tap.rgb;
                weights+=w;
            }
            center.rgb=mix(center.rgb,total/weights,gain*(quality==2u?1.:.68));
        }
    }
    return direct+response*center.rgb;
}
