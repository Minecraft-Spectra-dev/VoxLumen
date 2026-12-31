// Secondary rays leave the camera frustum. Sample the same world field
// along the reflected/refracted segment, never the fog behind the mirror.
void pathFog(vec3 origin,vec3 d,float travel,float distance,float sky,inout vec3 direct,inout vec3 weight) {
    if(scene.fogGrid.x==0u || travel>=FOG_LIMIT || travel+distance<=2.)return;
    float outside=fogExposure(sky);
    if(outside<=0.)return;
    vec2 span=fogSpan(scene.cloudOrigin.z+origin.y,d.y,min(distance,FOG_LIMIT-travel));
    float width=span.y-span.x;
    if(width<=0.)return;
    float sigma=fogAbsorption();
    float trans=1.,shade=0.,aerial=0.;
    int steps=clamp(int(ceil(width*scene.fogOrigin.z*3.)),2,8);
    for(int i=0;i<steps;i++) {
        float f=float(i)/float(steps),g=float(i+1)/float(steps);
        float ds=width*(g*g-f*f),t=span.x+width*f*f+.5*ds;
        float depth;
        float body=fogBody(origin+d*t,ds*scene.fogOrigin.z,depth);
        float dt=sigma*ds*body*smoothstep(2.,20.,travel+t)*(1.-smoothstep(1280.,FOG_LIMIT,travel+t));
        float a=1.-exp(-dt);
        float farLight=smoothstep(384.,1740.,travel+t);
        aerial+=trans*a*farLight;
        shade+=trans*a*(1.-farLight)*exp(-depth*min(6.,scene.fogLayer.y*sigma+1.2));
        trans*=1.-a;
        if(trans<.002)break;
    }
    float opacity=1.-trans;
    if(opacity>0.) {
        float local=max(0.,opacity-aerial);
        vec3 light=local*fogColor(fogLight(d),shade/max(local,1e-6));
        if(aerial>0.)light+=aerial*skyRadiance(d);
        direct+=weight*outside*light;
        weight*=1.-opacity*outside;
    }
}
