// The primary shader queues one diffuse or glossy continuation per pixel at most.
// Store the exact hit position and shading normal, including hits behind refraction.
// No geometry lookup, normal quantization or extra ray query is needed to resume.
const uint PATH_MEDIUM=7u, PATH_HAND=8u, PATH_DYNAMIC=16u, PATH_PARTICLE=32u;
const uint PATH_DEFERRED=64u, PATH_PLANAR=128u, PATH_ACTIVE=256u, PATH_OPTICAL=512u;
// A conductor uses the spare high half for roughness and the sky-access
// slot for its geometric normal. Its reflected ray cannot use diffuse fill.
const uint PATH_GLOSSY=1024u;
// Diffuse continuations can borrow the unused roughness lane for the
// geometric hemisphere. This is independent of the shading normal.
const uint PATH_MAPPED=2048u;
// Diffuse only. Bits 12..14 are reserved for the geometric normal.
const uint PATH_NO_REUSE=1u<<15;
// Bit 16 is otherwise only used by glossy paths for roughness.
const uint PATH_RTAO=1u<<16;
float aoStrength() { return float((scene.effects>>16)&127u)*.01; }
float aoRadius() { return float((scene.effects>>23)&255u)*.01; }
uint diffuseFace(vec3 face,vec3 n) {
    if(dot(face,n)>.9999)return 0u;
    vec3 a=abs(face);
    uint axis=a.x>a.y && a.x>a.z?0u:a.y>a.z?1u:2u;
    if(a[axis]<.9999)return 0u;
    return PATH_MAPPED|(axis<<12)|(face[axis]<0.?1u<<14:0u);
}
vec3 diffuseDirection(vec3 d,vec3 face) {
    return d-2.*min(0.,dot(d,face))*face;
}
