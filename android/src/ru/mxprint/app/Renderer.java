package ru.mxprint.app;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Рендер страницы PDF в полосу печатающей головки MX11 (384 точки = 48 мм,
 * 8 точек/мм), порог ч/б и упаковка строк для протокола принтера.
 */
public final class Renderer {
    public static final int WIDTH = 384;
    public static final int DOTS_PER_MM = 8;
    public static final int THRESHOLD = 160;
    public static final int ROW_BYTES = 48;

    public static final class Prepared {
        public final Bitmap preview;
        public final List<byte[]> rows;
        public final int width;
        public final int height;

        Prepared(Bitmap preview, List<byte[]> rows, int width, int height) {
            this.preview = preview;
            this.rows = rows;
            this.width = width;
            this.height = height;
        }
    }

    private Renderer() {
    }

    public static int pageCount(File file) throws IOException {
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer renderer = new PdfRenderer(pfd)) {
            return renderer.getPageCount();
        }
    }

    /**
     * @param rotation угол против часовой: 0, 90, 180, 270
     * @param scalePct масштаб в процентах (30..150)
     * @param offsetXMm сдвиг вправо (+) / влево (-)
     * @param offsetYMm сдвиг вниз (+) / вверх (-)
     */
    public static Prepared prepare(File file, int pageIndex, int rotation, int scalePct,
                                   double offsetXMm, double offsetYMm) throws IOException {
        rotation = Profiles.normalizeAngle(rotation);
        double scale = scalePct / 100.0;

        Bitmap unrotated;
        int contentW;
        int contentH;
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer renderer = new PdfRenderer(pfd)) {
            if (pageIndex < 0 || pageIndex >= renderer.getPageCount()) {
                throw new IOException("Страница " + (pageIndex + 1) + " не найдена");
            }
            try (PdfRenderer.Page page = renderer.openPage(pageIndex)) {
                int pw = Math.max(1, page.getWidth());
                int ph = Math.max(1, page.getHeight());
                boolean swap = rotation == 90 || rotation == 270;
                double aspect = swap ? (double) ph / (double) pw : (double) pw / (double) ph;
                int targetW = Math.max(1, (int) Math.round(WIDTH * scale));
                if (swap) {
                    // Итоговая (после поворота) ширина targetW — это высота до поворота.
                    contentH = targetW;
                    contentW = Math.max(1, (int) Math.round(contentH * ((double) pw / (double) ph)));
                } else {
                    contentW = targetW;
                    contentH = Math.max(1, (int) Math.round(contentW / aspect));
                }
                unrotated = Bitmap.createBitmap(contentW, contentH, Bitmap.Config.ARGB_8888);
                unrotated.eraseColor(Color.WHITE);
                page.render(unrotated, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
            }
        } catch (SecurityException e) {
            throw new IOException("Нет доступа к PDF", e);
        }

        Bitmap rotated;
        if (rotation != 0) {
            Matrix matrix = new Matrix();
            matrix.postRotate(-rotation);
            rotated = Bitmap.createBitmap(unrotated, 0, 0, unrotated.getWidth(), unrotated.getHeight(), matrix, false);
            if (rotated != unrotated) {
                unrotated.recycle();
            }
        } else {
            rotated = unrotated;
        }

        final int w = rotated.getWidth();
        final int h = rotated.getHeight();
        final int oy = (int) Math.round(offsetYMm * DOTS_PER_MM);
        final int ox = Math.floorDiv(WIDTH - w, 2) + (int) Math.round(offsetXMm * DOTS_PER_MM);
        final int canvasH = Math.max(1, h + oy);

        int[] src = new int[w * h];
        rotated.getPixels(src, 0, w, 0, 0, w, h);
        rotated.recycle();

        int[] pixels = new int[WIDTH * canvasH];
        Arrays.fill(pixels, Color.WHITE);
        List<byte[]> rows = new ArrayList<>(canvasH);

        for (int cy = 0; cy < canvasH; cy++) {
            byte[] row = new byte[ROW_BYTES];
            int sy = cy - oy;
            if (sy >= 0 && sy < h) {
                int srcRow = sy * w;
                int dstRow = cy * WIDTH;
                int total = w * h;
                int rowIdx = sy * w;
                for (int sx = 0; sx < w; sx++) {
                    int cx = sx + ox;
                    int px;
                    int q = rowIdx + sx;
                    if (q >= 0 && q < total) {
                        px = src[q];
                    } else {
                        continue;
                    }
                    int r = (px >> 16) & 0xFF;
                    int g = (px >> 8) & 0xFF;
                    int b = px & 0xFF;
                    int luma = (r * 299 + g * 587 + b * 114) / 1000;
                    if (luma < THRESHOLD) {
                        if (cx >= 0 && cx < WIDTH) {
                            row[cx >> 3] |= (byte) (1 << (cx & 7));
                            pixels[dstRow + cx] = 0xFF000000;
                        }
                    }
                }
            }
            rows.add(row);
        }

        Bitmap preview = Bitmap.createBitmap(pixels, WIDTH, canvasH, Bitmap.Config.ARGB_8888);
        return new Prepared(preview, rows, WIDTH, canvasH);
    }
}
