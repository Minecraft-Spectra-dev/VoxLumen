// The primary shader queues one diffuse continuation per pixel at most.
// Store the exact hit position and shading normal, including hits behind refraction.
// No geometry lookup, normal quantization or extra ray query is needed to resume.
const uint PATH_MEDIUM=7u, PATH_HAND=8u, PATH_DYNAMIC=16u, PATH_PARTICLE=32u;
const uint PATH_DEFERRED=64u, PATH_PLANAR=128u, PATH_ACTIVE=256u, PATH_OPTICAL=512u;
