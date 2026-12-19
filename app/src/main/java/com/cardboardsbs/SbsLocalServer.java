package com.cardboardsbs;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Лёгкий локальный HTTP-сервер (127.0.0.1) для запуска WebGL-сборок Godot и Unity из .sbs архивов:
 * - Корректные MIME-типы (.wasm, .pck, .data, .unityweb, .js, .glb и др.).
 * - Поддержка Content-Encoding (gzip / br) для сжатых сборок Unity.
 * - Заголовки COOP/COEP для поддержки SharedArrayBuffer / многопоточного WASM в Godot 4.
 */
final class SbsLocalServer {

    private final File rootDir;
    private final String rootCanon;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running = false;
    private volatile int port = 0;

    SbsLocalServer(File rootDir) throws Exception {
        this.rootDir = rootDir;
        this.rootCanon = rootDir.getCanonicalPath() + File.separator;
    }

    int start() throws Exception {
        if (running) return port;
        serverSocket = new ServerSocket(0, 24, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        running = true;
        acceptThread = new Thread(() -> {
            while (running && serverSocket != null && !serverSocket.isClosed()) {
                try {
                    final Socket sock = serverSocket.accept();
                    new Thread(() -> handleClient(sock), "sbs-http-req").start();
                } catch (Throwable ignored) {
                    if (!running) break;
                }
            }
        }, "sbs-http");
        acceptThread.start();
        return port;
    }

    String urlFor(String relPath) {
        String p = relPath == null ? "index.html" : relPath;
        while (p.startsWith("/")) p = p.substring(1);
        return "http://127.0.0.1:" + port + "/" + p;
    }

    void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Throwable ignored) { }
            serverSocket = null;
        }
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(8000);
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String reqLine = br.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;
            // Дочитываем заголовки до пустой строки
            String hdr;
            while ((hdr = br.readLine()) != null && !hdr.isEmpty()) { }

            String[] parts = reqLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String rawPath = parts.length > 1 ? parts[1] : "/";
            int q = rawPath.indexOf('?');
            if (q >= 0) rawPath = rawPath.substring(0, q);
            String path = URLDecoder.decode(rawPath, "UTF-8");
            while (path.startsWith("/")) path = path.substring(1);
            if (path.isEmpty()) path = "index.html";

            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            if (path.contains("..")) {
                sendError(out, 403, "Forbidden");
                return;
            }
            File target = new File(rootDir, path);
            if (!target.getCanonicalPath().startsWith(rootCanon) || !target.exists() || !target.isFile()) {
                sendError(out, 404, "Not Found");
                return;
            }

            String low = target.getName().toLowerCase(Locale.ROOT);
            String encoding = null;
            String mimeCheck = low;
            if (low.endsWith(".gz")) {
                encoding = "gzip";
                mimeCheck = low.substring(0, low.length() - 3);
            } else if (low.endsWith(".br")) {
                encoding = "br";
                mimeCheck = low.substring(0, low.length() - 3);
            }
            String mime = guessMime(mimeCheck);
            long len = target.length();

            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 200 OK\r\n");
            sb.append("Content-Type: ").append(mime).append("\r\n");
            sb.append("Content-Length: ").append(len).append("\r\n");
            if (encoding != null) sb.append("Content-Encoding: ").append(encoding).append("\r\n");
            sb.append("Access-Control-Allow-Origin: *\r\n");
            sb.append("Cross-Origin-Opener-Policy: same-origin\r\n");
            sb.append("Cross-Origin-Embedder-Policy: require-corp\r\n");
            sb.append("Cache-Control: no-cache\r\n");
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));

            if (!"HEAD".equalsIgnoreCase(method)) {
                try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(target))) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = bis.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
            out.flush();
        } catch (Throwable ignored) { }
    }

    private static void sendError(OutputStream out, int code, String msg) throws Exception {
        byte[] body = msg.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + msg + "\r\nContent-Type: text/plain\r\nContent-Length: "
                + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String guessMime(String low) {
        if (low.endsWith(".html") || low.endsWith(".htm")) return "text/html; charset=utf-8";
        if (low.endsWith(".js") || low.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (low.endsWith(".wasm")) return "application/wasm";
        if (low.endsWith(".css")) return "text/css; charset=utf-8";
        if (low.endsWith(".json")) return "application/json; charset=utf-8";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".svg")) return "image/svg+xml";
        if (low.endsWith(".ogg")) return "audio/ogg";
        if (low.endsWith(".mp3")) return "audio/mpeg";
        if (low.endsWith(".wav")) return "audio/wav";
        if (low.endsWith(".glb")) return "model/gltf-binary";
        if (low.endsWith(".gltf")) return "model/gltf+json";
        return "application/octet-stream";
    }
}
