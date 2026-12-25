package com.lanflow.app;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class HttpServerEngine {
    private final Context context;
    private final LanFlowService service;
    private ServerSocket serverSocket;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final Set<OutputStream> sseClients = new CopyOnWriteArraySet<>();
    private volatile boolean running = false;
    private int actualPort = 53319;

    public HttpServerEngine(Context context, LanFlowService service) {
        this.context = context.getApplicationContext();
        this.service = service;
    }

    public int start() throws IOException {
        ServerSocket ss = null;
        for (int p = 53319; p <= 53349; p++) {
            try {
                ServerSocket cand = new ServerSocket();
                cand.setReuseAddress(true);
                cand.bind(new InetSocketAddress("0.0.0.0", p));
                ss = cand;
                actualPort = p;
                break;
            } catch (IOException ignored) {}
        }
        if (ss == null) {
            ss = new ServerSocket(0);
            actualPort = ss.getLocalPort();
        }
        this.serverSocket = ss;
        this.running = true;

        Thread acceptThread = new Thread(() -> {
            while (running) {
                try {
                    Socket sock = serverSocket.accept();
                    workers.execute(() -> handleClient(sock));
                } catch (IOException e) {
                    if (!running) break;
                }
            }
        }, "lanflow-http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return actualPort;
    }

    public void stop() {
        running = false;
        for (OutputStream os : sseClients) {
            try { os.close(); } catch (Exception ignored) {}
        }
        sseClients.clear();
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) {}
        }
        workers.shutdownNow();
    }

    public void broadcastSse(String jsonPayload) {
        byte[] frame = ("data: " + jsonPayload + "\n\n").getBytes(StandardCharsets.UTF_8);
        for (OutputStream os : sseClients) {
            try {
                synchronized (os) {
                    os.write(frame);
                    os.flush();
                }
            } catch (Exception e) {
                sseClients.remove(os);
            }
        }
    }

    private void handleClient(Socket sock) {
        boolean keepOpenForSse = false;
        try {
            sock.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), 16384);
            OutputStream out = sock.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String fullPath = parts[1];

            String path = fullPath;
            String query = "";
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                query = fullPath.substring(qIdx + 1);
            }

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    headers.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
                }
            }

            String remoteIp = sock.getInetAddress().getHostAddress();

            // Streaming file serving (10GB+ safe)
            if (path.startsWith("/p2p/files/")) {
                String fileId = path.substring("/p2p/files/".length());
                sock.setSoTimeout(0);
                service.getTransfers().serveFile(fileId, headers.get("range"), "HEAD".equals(method), out);
                return;
            }

            // Image thumbnail/full preview endpoint (local or public LAN proxy)
            if ("GET".equals(method) && path.startsWith("/api/preview/")) {
                String msgId = path.substring("/api/preview/".length());
                service.getTransfers().servePreview(msgId, out);
                return;
            }

            // SSE stream
            if ("GET".equals(method) && "/api/events".equals(path)) {
                sock.setSoTimeout(0);
                String hdr = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/event-stream\r\n"
                        + "Cache-Control: no-cache\r\n"
                        + "Connection: keep-alive\r\n\r\n: connected\n\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                sseClients.add(out);
                keepOpenForSse = true;
                // Keep socket thread alive until closed
                try {
                    while (running && !sock.isClosed()) {
                        Thread.sleep(20000);
                        synchronized (out) {
                            out.write(": ping\n\n".getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    sseClients.remove(out);
                    try { sock.close(); } catch (Exception ignored) {}
                }
                return;
            }

            // Read small JSON body (max 2MB)
            byte[] bodyBytes = new byte[0];
            if ("POST".equals(method)) {
                long cl = 0;
                if (headers.containsKey("content-length")) {
                    try { cl = Long.parseLong(headers.get("content-length")); } catch (Exception ignored) {}
                }
                if (cl > 0 && cl <= 2 * 1024 * 1024) {
                    bodyBytes = readExact(in, (int) cl);
                }
            }
            String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8);

            // Route API & P2P endpoints
            if ("GET".equals(method) && "/api/state".equals(path)) {
                JSONObject res = new JSONObject();
                res.put("self", service.getStore().getSelfJson());
                res.put("peers", service.getStore().listPeersJson());
                res.put("messages", service.getStore().listMessagesJson());
                res.put("freeDiskBytes", service.getStore().getFreeDiskBytes());
                writeJson(out, 200, res.toString());
            } else if ("POST".equals(method) && "/api/send-text".equals(path)) {
                handleApiSendText(bodyStr, out);
            } else if ("POST".equals(method) && "/api/transfer/accept".equals(path)) {
                JSONObject j = new JSONObject(bodyStr);
                service.getTransfers().startDownload(j.optString("messageId"));
                writeJson(out, 200, "{\"ok\":true}");
            } else if ("POST".equals(method) && "/api/transfer/download".equals(path)) {
                JSONObject j = new JSONObject(bodyStr);
                service.getTransfers().startDownload(j.optString("messageId"));
                writeJson(out, 200, "{\"ok\":true}");
            } else if ("POST".equals(method) && "/api/transfer/decline".equals(path)) {
                JSONObject j = new JSONObject(bodyStr);
                String mid = j.optString("messageId");
                service.getTransfers().cancel(mid);
                JSONObject m = service.getStore().getMessage(mid);
                if (m != null && m.optJSONObject("file") != null) {
                    m.optJSONObject("file").put("status", "declined");
                    m.optJSONObject("file").put("speedBps", 0);
                    service.saveAndEmitMessage(m, true);
                    service.getTransfers().notifySenderIfDirect(m);
                }
                writeJson(out, 200, "{\"ok\":true}");
            } else if ("POST".equals(method) && "/api/transfer/cancel".equals(path)) {
                JSONObject j = new JSONObject(bodyStr);
                service.getTransfers().cancel(j.optString("messageId"));
                writeJson(out, 200, "{\"ok\":true}");
            } else if ("POST".equals(method) && "/api/open-file".equals(path)) {
                JSONObject j = new JSONObject(bodyStr);
                openSavedFile(j.optString("messageId"));
                writeJson(out, 200, "{\"ok\":true}");
            } else if ("POST".equals(method) && "/api/settings".equals(path)) {
                JSONObject j = new JSONObject(bodyStr);
                Boolean ns = j.has("notifySystem") ? j.optBoolean("notifySystem") : null;
                Boolean ni = j.has("notifyInApp") ? j.optBoolean("notifyInApp") : null;
                JSONObject updated = service.getStore().updateSettings(j.optString("name", ""), ns, ni);
                service.getDiscovery().broadcastHello();
                service.emitSelf();
                writeJson(out, 200, updated.toString());
            } else if ("POST".equals(method) && "/api/discover".equals(path)) {
                workers.execute(() -> service.getDiscovery().broadcastHello());
                writeJson(out, 200, "{\"ok\":true}");
            } else if ("POST".equals(method) && "/p2p/message".equals(path)) {
                handleP2pMessage(bodyStr, remoteIp, out);
            } else if ("POST".equals(method) && "/p2p/archive-notify".equals(path)) {
                handleP2pArchiveNotify(bodyStr, remoteIp, out);
            } else if ("POST".equals(method) && "/p2p/transfer-status".equals(path)) {
                handleP2pTransferStatus(bodyStr, out);
            } else if ("GET".equals(method) && "/p2p/public/sync".equals(path)) {
                long since = parseLongParam(query, "since");
                writeJson(out, 200, service.getStore().publicMessagesSince(since).toString());
            } else if ("GET".equals(method)) {
                serveUiAsset(path, out);
            } else {
                writeText(out, 404, "Not Found");
            }
        } catch (Exception ignored) {
        } finally {
            if (!keepOpenForSse) {
                try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void handleApiSendText(String bodyStr, OutputStream out) throws Exception {
        JSONObject j = new JSONObject(bodyStr);
        String roomId = j.optString("roomId", "all");
        String text = j.optString("text", "").trim();
        if (text.isEmpty()) {
            writeText(out, 400, "empty");
            return;
        }
        Store st = service.getStore();
        boolean isDirect = !roomId.isEmpty() && !"all".equals(roomId);
        JSONObject msg = new JSONObject();
        msg.put("id", UUID.randomUUID().toString());
        msg.put("roomId", isDirect ? roomId : "all");
        msg.put("scope", isDirect ? "direct" : "public");
        msg.put("senderId", st.getDeviceId());
        msg.put("senderName", st.getName());
        msg.put("senderPlatform", "android");
        msg.put("targetId", isDirect ? roomId : "");
        msg.put("kind", "text");
        msg.put("text", text);
        msg.put("timestamp", System.currentTimeMillis());

        String wire = msg.toString();
        if (isDirect) {
            Store.Peer p = st.getPeer(roomId);
            if (p == null || !p.online) {
                writeText(out, 400, "对方离线");
                return;
            }
            boolean ok = service.getTransfers().postJson("http://" + p.ip + ":" + p.port + "/p2p/message", wire);
            if (!ok) {
                writeText(out, 502, "发送失败");
                return;
            }
            JSONObject saved = service.saveAndEmitMessage(msg, true);
            writeJson(out, 200, saved.toString());
            return;
        }

        JSONObject saved = service.saveAndEmitMessage(msg, true);
        List<Store.Peer> peers = st.listPeers();
        for (Store.Peer p : peers) {
            if (p.online && p.ip != null && !p.ip.isEmpty() && p.port > 0) {
                String url = "http://" + p.ip + ":" + p.port + "/p2p/message";
                workers.execute(() -> service.getTransfers().postJson(url, wire));
            }
        }
        writeJson(out, 200, saved.toString());
    }

    private void handleP2pMessage(String bodyStr, String remoteIp, OutputStream out) throws Exception {
        JSONObject msg = new JSONObject(bodyStr);
        String id = msg.optString("id", "");
        String senderId = msg.optString("senderId", "");
        if (id.isEmpty() || senderId.equals(service.getStore().getDeviceId())) {
            writeJson(out, 200, "{\"ok\":true}");
            return;
        }
        String scope = msg.optString("scope", "public");
        msg.put("roomId", "public".equals(scope) ? "all" : senderId);

        JSONObject f = msg.optJSONObject("file");
        if (f != null) {
            if (f.optString("sourceIp", "").isEmpty()) f.put("sourceIp", remoteIp);
            if (senderId.equals(f.optString("archivedByDeviceId", "")) && f.optString("archivedIp", "").isEmpty()) {
                f.put("archivedIp", remoteIp);
            }
            f.put("localPath", "");
            if ("direct".equals(scope)) {
                f.put("status", "offered");
            } else if (f.optString("status", "").isEmpty()) {
                f.put("status", "available");
            }
        }
        service.saveAndEmitMessage(msg, true);
        service.notifyIncomingMessage(msg);
        writeJson(out, 200, "{\"ok\":true}");
    }

    private void handleP2pArchiveNotify(String bodyStr, String remoteIp, OutputStream out) throws Exception {
        JSONObject n = new JSONObject(bodyStr);
        JSONObject msg = service.getStore().getMessage(n.optString("messageId", ""));
        if (msg != null && msg.optJSONObject("file") != null) {
            JSONObject f = msg.optJSONObject("file");
            f.put("archivedByDeviceId", n.optString("archivedByDeviceId", ""));
            f.put("archivedByName", n.optString("archivedByName", ""));
            f.put("archivedIp", remoteIp);
            f.put("archivedPort", n.optInt("archivedPort", 0));
            String st = f.optString("status", "");
            if (!"completed".equals(st) && !"transferring".equals(st)) {
                f.put("status", "archived");
            }
            service.saveAndEmitMessage(msg, true);
        }
        writeJson(out, 200, "{\"ok\":true}");
    }

    private void handleP2pTransferStatus(String bodyStr, OutputStream out) throws Exception {
        JSONObject n = new JSONObject(bodyStr);
        JSONObject msg = service.getStore().getMessage(n.optString("messageId", ""));
        if (msg != null && msg.optJSONObject("file") != null) {
            JSONObject f = msg.optJSONObject("file");
            String st = n.optString("status", "");
            f.put("status", st);
            f.put("bytesTransferred", n.optLong("bytesTransferred", 0));
            f.put("speedBps", n.optLong("speedBps", 0));
            service.saveAndEmitMessage(msg, !"transferring".equals(st));
        }
        writeJson(out, 200, "{\"ok\":true}");
    }

    private void openSavedFile(String messageId) {
        JSONObject msg = service.getStore().getMessage(messageId);
        if (msg == null || msg.optJSONObject("file") == null) return;
        String lp = msg.optJSONObject("file").optString("localPath", "");
        if (lp.isEmpty()) return;
        try {
            if (lp.startsWith("content://")) {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setData(Uri.parse(lp));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                context.startActivity(i);
            } else {
                service.emitToast("位置: " + lp);
            }
        } catch (Exception e) {
            service.emitToast("文件已保存在 Download/LANFlow");
        }
    }

    private void serveUiAsset(String path, OutputStream out) throws IOException {
        String clean = ("/".equals(path) || path == null || path.isEmpty()) ? "index.html" : path.replaceFirst("^/+", "");
        String contentType = "application/octet-stream";
        if (clean.endsWith(".html")) contentType = "text/html; charset=utf-8";
        else if (clean.endsWith(".css")) contentType = "text/css; charset=utf-8";
        else if (clean.endsWith(".js")) contentType = "application/javascript; charset=utf-8";
        else if (clean.endsWith(".svg")) contentType = "image/svg+xml";
        else if (clean.endsWith(".png")) contentType = "image/png";
        else if (clean.endsWith(".ico")) contentType = "image/x-icon";
        else if (clean.endsWith(".json")) contentType = "application/manifest+json";

        try (InputStream is = context.getAssets().open(clean)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            byte[] data = baos.toByteArray();
            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: " + contentType + "\r\n"
                    + "Content-Length: " + data.length + "\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            out.write(data);
            out.flush();
        } catch (IOException e) {
            writeText(out, 404, "Not Found");
        }
    }

    private static void writeJson(OutputStream out, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private static void writeText(OutputStream out, int code, String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " Error\r\nContent-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private static String readLine(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int r = in.read(buf, off, len - off);
            if (r < 0) break;
            off += r;
        }
        return buf;
    }

    private static long parseLongParam(String query, String key) {
        if (query == null || query.isEmpty()) return 0;
        for (String kv : query.split("&")) {
            String[] p = kv.split("=", 2);
            if (p.length == 2 && key.equals(p[0])) {
                try {
                    return Long.parseLong(URLDecoder.decode(p[1], "UTF-8"));
                } catch (Exception ignored) {}
            }
        }
        return 0;
    }
}
