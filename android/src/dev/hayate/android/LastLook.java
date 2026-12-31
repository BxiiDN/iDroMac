package dev.hayate.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.SurfaceView;

import java.io.File;
import java.io.FileOutputStream;

/** The last thing a Mac's screen showed, for the launcher: a small picture in the Mac's own folder, inside the app's
 *  private storage. Taken when the user leaves a running Mac or suspends it; gone when the Mac is off. */
final class LastLook {
    private static final String NAME = "last-look.jpg";
    private static final int WIDTH = 960;

    private LastLook() {}

    private static File file(File dir) {
        return new File(dir, NAME);
    }

    /** Only a picture: whatever goes wrong here, the Mac does not hear of it. */
    static void take(SurfaceView screen, File dir) {
        try {
            int w = screen.getWidth(), h = screen.getHeight();
            if (w <= 0 || h <= 0 || !screen.getHolder().getSurface().isValid()) return;
            Bitmap b = Bitmap.createBitmap(Math.min(WIDTH, w), Math.max(1, Math.round(h * (Math.min(WIDTH, w) / (float) w))), Bitmap.Config.ARGB_8888);
            PixelCopy.request(screen, b, r -> {
                if (r == PixelCopy.SUCCESS) new Thread(() -> write(b, dir), "idromac-look").start();
            }, new Handler(Looper.getMainLooper()));
        } catch (RuntimeException e) {
            android.util.Log.w("hayate", "last look: " + e);
        }
    }

    private static synchronized void write(Bitmap b, File dir) {
        File half = new File(dir, NAME + ".new");
        try (FileOutputStream o = new FileOutputStream(half)) {
            if (b.compress(Bitmap.CompressFormat.JPEG, 82, o) && dir.isDirectory()) {
                o.close();
                if (half.renameTo(file(dir))) return;
            }
        } catch (java.io.IOException e) {
            android.util.Log.w("hayate", "last look: " + e);
        }
        half.delete();
    }

    /** Null without one. */
    static Bitmap read(File dir) {
        File f = file(dir);
        return f.length() > 0 ? BitmapFactory.decodeFile(f.getPath()) : null;
    }

    static long taken(File dir) {
        return file(dir).lastModified();
    }

    static void forget(File dir) {
        file(dir).delete();
    }
}
