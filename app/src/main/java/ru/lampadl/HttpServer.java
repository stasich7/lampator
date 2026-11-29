package ru.lampadl;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Маленький HTTP-сервер на 127.0.0.1:8099:
 *   POST /rpc            — управление загрузками (как Transmission RPC)
 *   GET  /files/<путь>   — скачанные файлы, с поддержкой перемотки (Range)
 *   GET  /lampa-dl.js    — плагин для Lampa
 */
public class HttpServer {

    public static final int PORT = 8099;
    private static final String TAG = "LampaDL";

    private final Context ctx;
    private final TorrentEngine engine;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final ExecutorService rpcPool = new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
        Thread t = new Thread(r, "lampadl-rpc");
        t.setDaemon(true);
        return t;
    });
    private ServerSocket server;
    private volatile boolean running;

    public HttpServer(Context ctx, TorrentEngine engine) {
        this.ctx = ctx.getApplicationContext();
        this.engine = engine;
    }

    public void start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    try {
                        pool.execute(() -> handle(s));
                    } catch (RejectedExecutionException r) {
                        s.close();
                    }
                } catch (IOException e) {
                    if (running) AppLog.error(TAG, "accept", e);
                } catch (Throwable e) {
                    AppLog.error(TAG, "accept loop", e);
                }
            }
        }, "lampadl-http");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
        rpcPool.shutdownNow();
    }

    /* ---------------- обработка запроса ---------------- */

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.US);
            String rawPath = parts[1];
            int q = rawPath.indexOf('?');
            if (q >= 0) rawPath = rawPath.substring(0, q);

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) headers.put(line.substring(0, c).trim().toLowerCase(Locale.US), line.substring(c + 1).trim());
            }

            if (method.equals("OPTIONS")) {
                send(out, 204, "No Content", null, new byte[0], false);
                return;
            }

            if (rawPath.equals("/rpc") && method.equals("POST")) {
                int len = 0;
                try {
                    len = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                } catch (NumberFormatException ignored) {
                }
                byte[] body = readBytes(in, Math.min(len, 1024 * 1024));
                JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                byte[] resp = callRpc(req).toString().getBytes(StandardCharsets.UTF_8);
                send(out, 200, "OK", "application/json; charset=utf-8", resp, false);
                return;
            }

            boolean head = method.equals("HEAD");
            if (!method.equals("GET") && !head) {
                sendText(out, 405, "Method Not Allowed", "method not allowed");
                return;
            }

            if (rawPath.equals("/lampa-dl.js")) {
                try (InputStream a = ctx.getAssets().open("lampa-dl.js")) {
                    send(out, 200, "OK", "application/javascript; charset=utf-8", readAll(a), head);
                }
                return;
            }

            if (rawPath.equals("/log")) {
                sendText(out, 200, "OK", AppLog.tail(64 * 1024));
                return;
            }

            if (rawPath.startsWith("/files/")) {
                String rel = URLDecoder.decode(rawPath.substring(7).replace("+", "%2B"), "UTF-8");
                File f = engine.resolveFile(rel);
                if (f == null) {
                    sendText(out, 404, "Not Found", "file not found");
                    return;
                }
                sendFile(out, f, headers.get("range"), head);
                return;
            }

            if (rawPath.equals("/")) {
                String html = "<html><head><meta charset='utf-8'></head><body style='font-family:sans-serif'>"
                        + "<h2>Lampa DL работает</h2>"
                        + "<p>Плагин: http://127.0.0.1:" + PORT + "/lampa-dl.js</p>"
                        + "<p>Папка загрузок: " + engine.getSaveDir().getAbsolutePath() + "</p>"
                        + "</body></html>";
                send(out, 200, "OK", "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), head);
                return;
            }

            sendText(out, 404, "Not Found", "not found");
        } catch (IOException e) {
            Log.d(TAG, "http: " + e);
        } catch (Throwable e) {
            AppLog.error(TAG, "http handler", e);
        }
    }

    private JSONObject callRpc(JSONObject req) {
        String method = req.optString("method");
        Future<JSONObject> f;
        try {
            f = rpcPool.submit(() -> engine.rpc(req));
        } catch (RejectedExecutionException e) {
            AppLog.warn(TAG, "rpc rejected, pool busy: " + method);
            return failJson("движок перегружен: слишком много зависших запросов, см. лог");
        }
        try {
            return f.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            AppLog.warn(TAG, "rpc timeout " + method + "\n" + AppLog.dumpThreads());
            return failJson("движок не отвечает больше 10 с (метод " + method + "), подробности в логе");
        } catch (Exception e) {
            AppLog.error(TAG, "rpc " + method, e);
            return failJson("внутренняя ошибка: " + e);
        }
    }

    private static JSONObject failJson(String msg) {
        JSONObject r = new JSONObject();
        try {
            r.put("result", msg);
        } catch (Exception ignored) {
        }
        return r;
    }

    private void sendFile(OutputStream out, File f, String range, boolean head) throws IOException {
        long size = f.length();
        long start = 0, end = size - 1;
        boolean partial = false;

        if (range != null && range.startsWith("bytes=")) {
            String r = range.substring(6).split(",")[0].trim();
            int dash = r.indexOf('-');
            try {
                if (dash == 0) { // bytes=-500 (последние N байт)
                    long n = Long.parseLong(r.substring(1));
                    start = Math.max(0, size - n);
                } else if (dash > 0) {
                    start = Long.parseLong(r.substring(0, dash));
                    if (dash < r.length() - 1) end = Long.parseLong(r.substring(dash + 1));
                }
                partial = true;
            } catch (NumberFormatException ignored) {
            }
            if (end >= size) end = size - 1;
            if (start > end || start >= size) {
                String h = "HTTP/1.1 416 Range Not Satisfiable\r\n" + cors()
                        + "Content-Range: bytes */" + size + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(h.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                return;
            }
        }

        long len = end - start + 1;
        StringBuilder h = new StringBuilder();
        h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append(cors());
        h.append("Content-Type: ").append(mime(f.getName())).append("\r\n");
        h.append("Accept-Ranges: bytes\r\n");
        h.append("Content-Length: ").append(len).append("\r\n");
        if (partial) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (head) {
            out.flush();
            return;
        }

        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            byte[] buf = new byte[256 * 1024];
            long left = len;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        }
        out.flush();
    }

    /* ---------------- утилиты ---------------- */

    private static String cors() {
        return "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, HEAD, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type, X-Transmission-Session-Id, Range\r\n"
                + "Access-Control-Expose-Headers: X-Transmission-Session-Id, Content-Length, Content-Range\r\n"
                + "Access-Control-Allow-Private-Network: true\r\n";
    }

    private static void sendText(OutputStream out, int code, String status, String text) throws IOException {
        send(out, code, status, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8), false);
    }

    private static void send(OutputStream out, int code, String status, String type, byte[] body, boolean head) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(status).append("\r\n");
        h.append(cors());
        if (type != null) h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Cache-Control: no-cache\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!head) out.write(body);
        out.flush();
    }

    private static String mime(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        if (n.endsWith(".ts") || n.endsWith(".m2ts") || n.endsWith(".mts")) return "video/mp2t";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".mpg") || n.endsWith(".mpeg") || n.endsWith(".vob")) return "video/mpeg";
        if (n.endsWith(".srt")) return "application/x-subrip";
        return "application/octet-stream";
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new IOException("line too long");
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("ISO-8859-1");
    }

    private static byte[] readBytes(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return buf;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }
}
