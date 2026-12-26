// The last word is shared by the meter and both display paths. Only pixels are copied to Minecraft.
layout(set=0,binding=7,std430) buffer OutputColor { uint rgba[]; } outputColor;
const float BASE_GAIN=.96;
uint exposureMode() { return (scene.mode.z>>17)&7u; }
uint exposureIndex() { return scene.dims.z*scene.dims.w; }
float exposureGain() { return uintBitsToFloat(outputColor.rgba[exposureIndex()]); }
