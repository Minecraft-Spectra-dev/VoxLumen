package dev.voxlumen;

/** The vanilla popup and the optional Hyperion skin share the same hit boxes and tab order. */
record LibraryLayout(int x, int y, int width, int height, int padding, int gap, int rowHeight,
                     int rowsY, int toolsY, int noticeY, int footerY, float scale) {
    static final int BUTTON = 20;

    static LibraryLayout fit(int viewWidth, int viewHeight, int count, int guiScale,
                             boolean themed, boolean toolbar, boolean done) {
        if (count < 1 || count > RuntimeLibraries.Pack.values().length) throw new IllegalArgumentException("Pack count");
        // Hyperion works in physical units even at very large GUI scales.
        float scale = themed ? Math.min(2.5f / Math.max(1, guiScale),
                Math.min(viewWidth / 530f, viewHeight / 374f)) : 1f;
        scale = Math.max(.1f, scale);
        int w = Math.round(viewWidth / scale), h = Math.round(viewHeight / scale);
        boolean compact = h < 240 + 16 * (count - 1);
        int pad = compact ? 10 : 16;
        int gap = compact ? 3 : 6;
        int row = compact ? 22 : 30;
        int header = compact ? 17 : 25;
        int body = header + row * count;
        int tools = body + gap;
        int notice = tools + (toolbar ? BUTTON + gap : 0);
        int footer = done ? notice : notice + 10 + gap;
        int desired = footer + BUTTON + pad * 2;
        int width = Math.min(count == 1 ? 326 : 354, w - 14);
        // Minecraft normally guarantees at least 320x240. Also fit smaller embedded windows.
        if (width < 300 || desired > h - 8) {
            scale *= Math.max(.1f, Math.min((w - 14) / 300f, (h - 8) / (float) desired));
            w = Math.round(viewWidth / scale);
            h = Math.round(viewHeight / scale);
            width = Math.min(count == 1 ? 326 : 354, w - 14);
        }
        int x = (w - width) / 2, y = (h - desired) / 2, top = y + pad;
        return new LibraryLayout(x, y, width, desired, pad, gap, row, top + header, top + tools,
                top + notice, top + footer, scale);
    }

    int px(int unit) { return Math.round(unit * scale); }
    int left() { return x + padding; }
    int inner() { return width - padding * 2; }
    int right() { return left() + inner(); }
    int row(int index) { return rowsY + index * rowHeight; }
    int actionWidth() { return Math.min(75, inner() / 4); }
    int column(int index, int columns) { return left() + index * (inner() + gap) / columns; }
    int cellWidth(int index, int columns) { return column(index + 1, columns) - gap - column(index, columns); }
}
