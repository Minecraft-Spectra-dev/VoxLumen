// One column header (direction and pair count), two visibility masks and
// one plane of vec4s per pair of march steps. Only the first 128 steps can
// use the masks. A longer column continues through the ordinary integrator.
layout(buffer_reference,std430,buffer_reference_align=16) buffer VolumeWork { uvec4 entries[]; };
layout(push_constant) uniform VolumeBatch { uvec2 address; uint pairs; float unlit; } batch;
uint volumeSlot(uint column,uint stride,uint pair) { return column+(pair+3u)*stride; }
