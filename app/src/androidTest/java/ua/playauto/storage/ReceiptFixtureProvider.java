package ua.playauto;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** External fixture process uses only Java/Android classes, not the target APK's Kotlin runtime. */
public class ReceiptFixtureProvider extends ContentProvider {
    private static final Set<String> NAMES = new HashSet<>(Arrays.asList(
        "valid.png", "different.png", "oversized.png", "wrong-mime.png", "large.png",
        "empty.png", "bad.png", "text.png", "receipt-okko.png", "single-use.png",
        "valid.pdf", "broken.pdf"));
    private final Set<String> consumed = ConcurrentHashMap.newKeySet();

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) {
        List<String> path = uri.getPathSegments();
        String name = path.isEmpty() ? "" : path.get(0);
        if ("wrong-mime.png".equals(name)) return "image/jpeg";
        if ("text.png".equals(name)) return "text/plain";
        if (name.endsWith(".pdf")) return "application/pdf";
        return "image/png";
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        List<String> path = uri.getPathSegments();
        if (path.isEmpty()) throw new FileNotFoundException();
        String name = path.get(0);
        if (!NAMES.contains(name)) {
            if (!"asset".equals(name) || path.size() != 2 ||
                    !path.get(1).matches("[a-zA-Z0-9_.-]+") || ".".equals(path.get(1)) || "..".equals(path.get(1))) {
                throw new FileNotFoundException();
            }
        }
        if ("single-use.png".equals(name) && !consumed.add(uri.toString())) throw new FileNotFoundException();
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createPipe(); }
        catch (IOException e) {
            FileNotFoundException error = new FileNotFoundException("Cannot create fixture pipe");
            error.initCause(e);
            throw error;
        }
        Thread writer = new Thread(() -> {
            try (OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                switch (name) {
                    case "asset":
                        Context context = getContext();
                        if (context == null) throw new FileNotFoundException();
                        try (InputStream input = context.getAssets().open("fixtures/m3/" + path.get(1))) {
                            byte[] buffer = new byte[8192];
                            int count;
                            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        }
                        break;
                    case "empty.png": break;
                    case "bad.png":
                    case "text.png":
                        output.write("not a valid image".getBytes(StandardCharsets.UTF_8)); break;
                    case "large.png":
                        byte[] block = new byte[64 * 1024];
                        for (int i = 0; i < 321; i++) output.write(block);
                        break;
                    case "oversized.png": generate(output, 8193, 1, Color.WHITE); break;
                    case "different.png": generate(output, 64, 32, Color.BLACK); break;
                    case "receipt-okko.png": receipt(output); break;
                    case "valid.pdf": pdf(output); break;
                    case "broken.pdf":
                        output.write("%PDF-1.4\n%%EOF\n".getBytes(StandardCharsets.US_ASCII)); break;
                    default: generate(output, 64, 32, Color.WHITE); break;
                }
            } catch (IOException ignored) {
                // Early reader rejection (size/permission) closes the test pipe.
            }
        }, "receipt-fixture");
        writer.setDaemon(true);
        writer.start();
        return pipe[0];
    }

    private void pdf(OutputStream output) throws IOException {
        PdfDocument document = new PdfDocument();
        try {
            for (int index = 0; index < 2; index++) {
                PdfDocument.Page page = document.startPage(new PdfDocument.PageInfo.Builder(300, 400, index + 1).create());
                Paint ink = new Paint();
                ink.setColor(Color.BLACK);
                ink.setTextSize(24);
                page.getCanvas().drawText("Workshop invoice " + (index + 1), 24, 100, ink);
                document.finishPage(page);
            }
            document.writeTo(output);
        } finally { document.close(); }
    }

    private void generate(OutputStream output, int width, int height, int color) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(color);
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
        } finally { bitmap.recycle(); }
    }

    private void receipt(OutputStream output) {
        Bitmap bitmap = Bitmap.createBitmap(1200, 920, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.BLACK);
            paint.setTextSize(64f);
            paint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            String[] lines = {"OKKO", "12.01.2026 13:45", "Пальне А-95", "Кількість 20,500 л",
                "Ціна за літр 80,00 грн", "Знижка 40,00 грн", "Сплачено 1600,00 грн", "UAH"};
            for (int index = 0; index < lines.length; index++) {
                canvas.drawText(lines[index], 48f, 100f + index * 100f, paint);
            }
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
        } finally { bitmap.recycle(); }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                                  String sortOrder) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }

    public static Uri uri(String name) { return Uri.parse("content://ua.playauto.debug.test.m3-fixtures/" + name); }
}
