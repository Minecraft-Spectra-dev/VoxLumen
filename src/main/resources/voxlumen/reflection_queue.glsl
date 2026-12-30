// A reflected hit is linear in the local irradiance at its receiver. Keep
// full-precision positions, normals and gains until all the shadows are known.
struct ReflectionSite {
    vec3 position; uint previous;
    vec3 normal; uint target;
    vec3 gain; uint unused;
    vec3 direct; uint flags;
};
layout(buffer_reference,std430,buffer_reference_align=16) buffer ReflectionQueue {
    uint groupsX,groupsY,groupsZ,count;
    ReflectionSite sites[];
};
layout(push_constant) uniform Reflections {
    uvec2 address;
    uint capacity;
    uint combine;
} reflections;
