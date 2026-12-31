// Only the first camera interface supplies the specular distance. Later
// interfaces still contribute their full radiance and their local lights.
// The split list holds fewer than 2^21 handles, including the null link.
const uint PREVIOUS_RAY=0x1fffffu, RAY_MEDIUM=21u;
const uint MIRROR_WATER=1u<<23, MIRROR_WET=1u<<24, MIRROR_WORLD=1u<<25, MIRROR_FIRST=1u<<26;
const uint GUIDE_WATER=1u<<27, GUIDE_BED=1u<<28, MIRROR_LAST=1u<<29;
struct MirrorPath {
    vec3 origin; float travel;
    vec3 direction; float minimum;
    vec3 weight; float eyeCos;
    float top,waterSky; uint pixel,link;
    vec3 direct; uint receiver;
};
layout(buffer_reference,std430,buffer_reference_align=16) buffer MirrorPaths {
    uint groupsX,groupsY,groupsZ,count;
    uint retryX,retryY,retryZ,pad;
    uvec4 reserved[4];
    MirrorPath paths[];
};
