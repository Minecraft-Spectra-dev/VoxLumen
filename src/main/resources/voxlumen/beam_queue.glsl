// Once mirror_links has consumed the last optical path, reuse that storage
// for the qualified-light masks and one result per unresolved shadow.
// Only live receivers reserve masks, so every extra slot goes to rays.
layout(buffer_reference,std430,buffer_reference_align=16) buffer BeamList {
    uvec4 reserved[2];
    uint groupsX,groupsY,groupsZ,count;
    uvec4 padding;
    uvec4 data[];
};

// The temporary buffer is at most 128 MiB including the header. Its
// 16-byte item offset needs 23 bits, leaving room for all 128 lights.
const uint BEAM_START=0x7fffffu;
