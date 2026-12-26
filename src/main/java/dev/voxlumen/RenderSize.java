package dev.voxlumen;

/** The two-dimensional input extent is fixed until the output window or mode changes. */
public record RenderSize(int width,int height) {
    public RenderSize {
        if (width<1 || height<1) throw new IllegalArgumentException("Empty render extent");
    }
}
