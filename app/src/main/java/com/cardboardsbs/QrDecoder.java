package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.InputStream;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/** Читает QR-код из фотографии или скриншота (без сервисов Google). */
final class QrDecoder {

    /** Блокирующий вызов, не из UI-потока. @return текст QR или null */
    static String decode(Context c, Uri uri) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, o);
            }
            int max = Math.max(o.outWidth, o.outHeight);
            if (max <= 0) return null;
            int sample = 1;
            while (max / sample > 2000) sample *= 2;
            // пробуем несколько масштабов: на разных размерах код читается по-разному
            for (int k = 0; k < 3; k++) {
                BitmapFactory.Options d = new BitmapFactory.Options();
                d.inSampleSize = sample << k;
                Bitmap b;
                try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                    b = BitmapFactory.decodeStream(in, null, d);
                }
                if (b == null) continue;
                String r = decodeBitmap(b);
                b.recycle();
                if (r != null) return r;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String decodeBitmap(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        LuminanceSource src = new RGBLuminanceSource(w, h, px);
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        LuminanceSource[] sources = {src, src.invert()};
        for (LuminanceSource ls : sources) {
            for (int k = 0; k < 2; k++) {
                BinaryBitmap bb = new BinaryBitmap(k == 0 ? new HybridBinarizer(ls) : new GlobalHistogramBinarizer(ls));
                try {
                    return new QRCodeReader().decode(bb, hints).getText();
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }
}
