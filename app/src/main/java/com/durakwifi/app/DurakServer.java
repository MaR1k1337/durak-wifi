package com.durakwifi.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class DurakServer {
    private final Context appContext;
    private final DurakEngine engine;
    private final byte[] gameHtmlBytes;
    private final String hostName;

    private volatile boolean running = false;
    private int port = 8080;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private Thread acceptThread;

    public DurakServer(Context context, byte[] gameHtmlBytes, String hostName) {
        this.appContext = context.getApplicationContext();
        this.engine = new DurakEngine();
        this.gameHtmlBytes = gameHtmlBytes;
        this.hostName = hostName == null || hostName.trim().isEmpty() ? "Дурак Wi-Fi" : hostName.trim();
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        return port;
    }

    public String getHostName() {
        return hostName;
    }

    public synchronized int start(int basePort) throws IOException {
        if (running) return port;
        IOException lastEx = null;
        for (int candidate = basePort; candidate < basePort + 10; candidate++) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress("0.0.0.0", candidate), 50);
                this.serverSocket = ss;
                this.port = candidate;
                break;
            } catch (IOException ex) {
                lastEx = ex;
            }
        }
        if (serverSocket == null) {
            throw lastEx != null ? lastEx : new IOException("Не удалось открыть порт");
        }
        running = true;
        pool = Executors.newCachedThreadPool();
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "DurakServerAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return port;
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket client = serverSocket.accept();
                if (!running) {
                    client.close();
                    break;
                }
                ExecutorService p = pool;
                if (p != null) {
                    p.execute(new Runnable() {
                        @Override
                        public void run() {
                            handleClient(client);
                        }
                    });
                }
            } catch (IOException ignored) {
                if (!running) break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(8000);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream(1024);
            int state = 0;
            while (headerBuf.size() < 16384) {
                int b = in.read();
                if (b < 0) return;
                headerBuf.write(b);
                if (state == 0 && b == '\r') state = 1;
                else if (state == 1 && b == '\n') state = 2;
                else if (state == 2 && b == '\r') state = 3;
                else if (state == 3 && b == '\n') {
                    state = 4;
                    break;
                } else {
                    state = (b == '\r') ? 1 : 0;
                }
            }
            if (state != 4) return;

            String headerStr = new String(headerBuf.toByteArray(), StandardCharsets.ISO_8859_1);
            String[] lines = headerStr.split("\r\n");
            if (lines.length == 0) return;

            String[] reqLine = lines[0].split(" ");
            if (reqLine.length < 2) return;
            String method = reqLine[0].toUpperCase(Locale.US);
            String rawTarget = reqLine[1];

            int contentLength = 0;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = lines[i].substring(colon + 1).trim();
                    if ("content-length".equals(k)) {
                        try {
                            contentLength = Integer.parseInt(v);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }

            if (contentLength > 65536) {
                sendJson(out, 413, "{\"error\":\"Body too large\"}");
                return;
            }

            byte[] bodyBytes = new byte[contentLength];
            int totalRead = 0;
            while (totalRead < contentLength) {
                int n = in.read(bodyBytes, totalRead, contentLength - totalRead);
                if (n < 0) break;
                totalRead += n;
            }
            String bodyStr = new String(bodyBytes, 0, totalRead, StandardCharsets.UTF_8);

            if ("OPTIONS".equals(method)) {
                sendEmpty(out, 204, "No Content");
                return;
            }

            String path = rawTarget;
            String query = "";
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                query = rawTarget.substring(qIdx + 1);
            }

            if ("GET".equals(method)) {
                handleGet(out, path, query);
            } else if ("POST".equals(method)) {
                handlePost(out, path, bodyStr);
            } else {
                sendJson(out, 405, "{\"error\":\"Method not allowed\"}");
            }
        } catch (IOException ignored) {
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handleGet(OutputStream out, String path, String query) throws IOException {
        if ("/".equals(path) || "/index.html".equals(path)) {
            sendBytes(out, 200, "OK", "text/html; charset=utf-8", gameHtmlBytes);
            return;
        }
        if ("/favicon.ico".equals(path)) {
            sendEmpty(out, 204, "No Content");
            return;
        }
        if ("/api/ping".equals(path)) {
            JSONObject o = new JSONObject();
            try {
                o.put("app", "durak-wifi");
                o.put("port", port);
                o.put("name", hostName);
                o.put("rooms", engine.countWaitingRooms());
            } catch (JSONException ignored) {
            }
            sendJson(out, 200, o.toString());
            return;
        }
        if ("/api/info".equals(path)) {
            List<String> ips = LanDiscovery.getLocalIps(appContext);
            JSONArray urls = new JSONArray();
            for (String ip : ips) {
                urls.put("http://" + ip + ":" + port);
            }
            JSONObject o = new JSONObject();
            try {
                o.put("port", port);
                o.put("urls", urls);
            } catch (JSONException ignored) {
            }
            sendJson(out, 200, o.toString());
            return;
        }
        if ("/api/rooms".equals(path)) {
            DurakEngine.ApiResult r = engine.listRooms();
            sendJson(out, r.status, r.body.toString());
            return;
        }
        if ("/api/state".equals(path)) {
            Map<String, String> qs = parseQuery(query);
            String code = safe(qs.get("code")).trim();
            String token = safe(qs.get("token")).trim();
            int v = -1;
            try {
                v = Integer.parseInt(safe(qs.get("v")));
            } catch (NumberFormatException ignored) {
            }
            DurakEngine.ApiResult r = engine.getState(code, token, v);
            sendJson(out, r.status, r.body.toString());
            return;
        }
        sendJson(out, 404, "{\"error\":\"Not found\"}");
    }

    private void handlePost(OutputStream out, String path, String bodyStr) throws IOException {
        JSONObject data;
        try {
            data = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
        } catch (JSONException ex) {
            sendJson(out, 400, "{\"error\":\"Некорректный JSON\"}");
            return;
        }

        DurakEngine.ApiResult r;
        if ("/api/create".equals(path)) {
            r = engine.createRoom(data);
        } else if ("/api/join".equals(path)) {
            r = engine.joinRoom(data);
        } else if ("/api/action".equals(path)) {
            r = engine.applyAction(data);
        } else if ("/api/leave".equals(path)) {
            r = engine.leaveRoom(data);
        } else {
            sendJson(out, 404, "{\"error\":\"Not found\"}");
            return;
        }
        sendJson(out, r.status, r.body.toString());
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) return map;
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int idx = pair.indexOf('=');
            try {
                if (idx > 0) {
                    String k = URLDecoder.decode(pair.substring(0, idx), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8");
                    map.put(k, v);
                }
            } catch (UnsupportedEncodingException ignored) {
            }
        }
        return map;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String reasonPhrase(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 413: return "Payload Too Large";
            default: return "OK";
        }
    }

    private static void sendEmpty(OutputStream out, int status, String reason) throws IOException {
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void sendJson(OutputStream out, int status, String json) throws IOException {
        sendBytes(out, status, reasonPhrase(status), "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(OutputStream out, int status, String reason, String contentType, byte[] body) throws IOException {
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }
}
