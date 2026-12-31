// The mirror pass has finished reading the payload. Use its tail for the
// first few thousand cells, never for history. One row holds the ordered
// 128-light list of a cell. Missing rows use ordinary hardware shadows.
struct SurfaceBox { float ax,ay,az,bx,by,bz; uint owner; int plane; };
layout(buffer_reference,std430,buffer_reference_align=16) readonly buffer Boxes { SurfaceBox data[]; };
layout(buffer_reference,std430,buffer_reference_align=16) buffer ShadowFaces {
    uvec4 dispatches[4];
    uvec2 boxes;
    uint boxCount,rows;
    vec3 shift;
    uint pad;
    uvec4 entries[];
};
