package dev.voxlumen;

/** A stable section handle. Replacing a mesh publishes a new snapshot, unloading clears it. */
public interface TerrainSection {
    long vl$node();
    Geometry.SectionLink vl$mesh();
}
