package com.cardboardsbs;

import android.net.Uri;
import android.util.Base64;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** Параметры линз из QR-кода Cardboard (protobuf DeviceParams в параметре p=...). */
final class CardboardParams {
    String name = "Cardboard";
    float s2l = 0.042f;     // расстояние экран-линза, м
    float ipd = 0.060f;     // расстояние между центрами линз, м
    float tray = 0.035f;    // от края лотка до центра линзы, м
    int align = 0;          // 0 низ, 1 центр, 2 верх
    float k1 = 0.441f, k2 = 0.156f;

    static CardboardParams defaultV1() {
        CardboardParams p = new CardboardParams();
        p.name = "Google Cardboard V1";
        return p;
    }

    /** Cardboard I/O 2015 («V2»): официальный пример параметров из документации Google. */
    static CardboardParams defaultV2() {
        try {
            byte[] b = Base64.decode(
                    "CgZHb29nbGUSEkNhcmRib2FyZCBJL08gMjAxNR0rGBU9JQHegj0qEAAASEIAAEhCAABIQgAASEJYADUpXA89OggeZnc-Ej6aPlAAYAM", Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            CardboardParams p = fromBytes(b);
            if (p != null) return p;
        } catch (Throwable ignored) {
        }
        return defaultV1();
    }

    /** Блокирующий вызов (может ходить по редиректам короткой ссылки): вызывать не из UI-потока. */
    static CardboardParams fromUrl(String url) {
        String cur = url == null ? null : url.trim();
        for (int i = 0; i < 7 && cur != null; i++) {
            CardboardParams p = fromQueryUrl(cur);
            if (p != null) return p;
            if (cur.contains("g.co/cardboard")) return defaultV1();
            if (cur.startsWith("http://")) cur = "https://" + cur.substring(7);
            else if (!cur.startsWith("https://")) cur = "https://" + cur;
            cur = redirect(cur);
        }
        return null;
    }

    private static CardboardParams fromQueryUrl(String s) {
        try {
            String p = Uri.parse(s).getQueryParameter("p");
            if (p == null) return null;
            p = p.replace('+', '-').replace('/', '_');
            byte[] b = Base64.decode(p, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            return fromBytes(b);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String redirect(String u) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            int code = c.getResponseCode();
            String loc = c.getHeaderField("Location");
            c.disconnect();
            if (code >= 300 && code < 400 && loc != null) return new URL(new URL(u), loc).toString();
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---- минимальный разбор protobuf ----
    private static final class Reader {
        final byte[] b; int pos;
        Reader(byte[] b) { this.b = b; }
        boolean more() { return pos < b.length; }
        long varint() {
            long r = 0; int shift = 0;
            while (true) {
                int x = b[pos++] & 0xff;
                r |= (long) (x & 0x7f) << shift;
                if ((x & 0x80) == 0) break;
                shift += 7;
            }
            return r;
        }
        float f32(int at) {
            return ByteBuffer.wrap(b, at, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
        }
    }

    static CardboardParams fromBytes(byte[] data) {
        try {
            CardboardParams p = new CardboardParams();
            String vendor = "", model = "";
            List<Float> ks = new ArrayList<>();
            Reader r = new Reader(data);
            while (r.more()) {
                int tag = (int) r.varint();
                int field = tag >>> 3, wt = tag & 7;
                if (wt == 0) {
                    long v = r.varint();
                    if (field == 11) p.align = (int) v;
                } else if (wt == 1) {
                    r.pos += 8;
                } else if (wt == 5) {
                    float f = r.f32(r.pos);
                    r.pos += 4;
                    if (field == 3) p.s2l = f;
                    else if (field == 4) p.ipd = f;
                    else if (field == 6) p.tray = f;
                    else if (field == 7) ks.add(f);
                } else if (wt == 2) {
                    int len = (int) r.varint();
                    int end = r.pos + len;
                    if (field == 1) vendor = new String(data, r.pos, len, "UTF-8");
                    else if (field == 2) model = new String(data, r.pos, len, "UTF-8");
                    else if (field == 7) { for (int q = r.pos; q + 4 <= end; q += 4) ks.add(r.f32(q)); }
                    r.pos = end;
                } else {
                    return null;
                }
            }
            if (!(p.s2l > 0.005f && p.s2l < 0.2f) || !(p.ipd > 0.02f && p.ipd < 0.12f)) return null;
            if (ks.size() > 0) p.k1 = ks.get(0);
            if (ks.size() > 1) p.k2 = ks.get(1); else if (ks.size() == 1) p.k2 = 0f;
            if (p.align < 0 || p.align > 2) p.align = 0;
            String n = (vendor + " " + model).trim();
            if (!n.isEmpty()) p.name = n;
            return p;
        } catch (Throwable t) {
            return null;
        }
    }
}
