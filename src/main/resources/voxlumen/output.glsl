// Binding 7 is the tiled output image. The extra uvec4 at the end of the
// internal-resolution sample buffer holds exposure (x), autofocus (y) and tile activity (w).
#ifdef WRITE_EXPOSURE
layout(set=0,binding=4,std430) buffer MeterSource { uvec4 data[]; } meterSource;
#else
layout(set=0,binding=4,std430) readonly buffer MeterSource { uvec4 data[]; } meterSource;
#endif
const float BASE_GAIN=.96;
uint exposureMode() { return (scene.mode.z>>17)&7u; }
uint exposureIndex() { return scene.dims.x*scene.dims.y; }
float exposureGain() { return uintBitsToFloat(meterSource.data[exposureIndex()].x); }
