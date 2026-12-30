// A reflected hit and the final dynamic receiver are linear in local
// irradiance. Keep full precision until all the shadows are known.
// Only the final receiver can be a hand. Tag its link, never its pixel
// number. The bounded queue uses fewer than 2^21 one-based indices.
const uint WORLD_ONLY=0x80000000u;
struct ReflectionSite {
    vec3 position; uint previous;
    vec3 normal; uint target;
    vec3 gain; uint order;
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
