package com.lanflow.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.provider.MediaStore;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class TransferEngine {
    private static final int STREAM_BUF = 1024 * 1024; // 1 MB streaming buffer (10GB+ safe)

    private final Context context;
    private final LanFlowService service;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Map<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    public TransferEngine(Context context, LanFlowService service) {
        this.context = context.getApplicationContext();
        this.service = service;
    }

    public void cancel(String messageId) {
        AtomicBoolean flag = cancelFlags.get(messageId);
        if (flag != null) flag.set(true);
    }

    public boolean postJson(String urlStr, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] data = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(data.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(data);
            }
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public String getString(String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) return null;
            try (InputStream is = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                StringBuilder sb = new StringBuilder();
                int n;
                while ((n = is.read(buf)) > 0) {
                    sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
                return sb.toString();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public void serveFile(String fileId, String rangeHeader, boolean headOnly, OutputStream out) throws IOException {
        Store.FileSource src = service.getStore().lookupFile(fileId);
        if (src == null) {
            writeSimpleHttp(out, 404, "Not Found", "file not found");
            return;
        }

        ParcelFileDescriptor pfd = null;
        FileInputStream fis = null;
        try {
            long totalSize;
            if (src.isContentUri) {
                pfd = context.getContentResolver().openFileDescriptor(Uri.parse(src.uriOrPath), "r");
                if (pfd == null) {
                    writeSimpleHttp(out, 404, "Not Found", "cannot open uri");
                    return;
                }
                long statSize = pfd.getStatSize();
                totalSize = statSize >= 0 ? statSize : src.size;
                fis = new FileInputStream(pfd.getFileDescriptor());
            } else {
                File f = new File(src.uriOrPath);
                if (!f.exists() || !f.isFile()) {
                    writeSimpleHttp(out, 404, "Not Found", "file missing");
                    return;
                }
                totalSize = f.length();
                fis = new FileInputStream(f);
            }

            long start = 0;
            long end = Math.max(0, totalSize - 1);
            int statusCode = 200;
            String statusText = "OK";

            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                String spec = rangeHeader.substring(6).trim();
                String[] parts = spec.split("-", 2);
                if (parts.length == 2) {
                    if (!parts[0].trim().isEmpty()) {
                        start = Math.max(0, Long.parseLong(parts[0].trim()));
                    }
                    if (!parts[1].trim().isEmpty()) {
                        long reqEnd = Long.parseLong(parts[1].trim());
                        if (reqEnd < totalSize) end = reqEnd;
                    }
                    if (totalSize > 0 && start >= totalSize) {
                        String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                                + "Content-Range: bytes */" + totalSize + "\r\n"
                                + "Content-Length: 0\r\nConnection: close\r\n\r\n";
                        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        return;
                    }
                    statusCode = 206;
                    statusText = "Partial Content";
                }
            }

            long length = totalSize > 0 ? (end - start + 1) : 0;
            StringBuilder hdr = new StringBuilder();
            hdr.append("HTTP/1.1 ").append(statusCode).append(" ").append(statusText).append("\r\n");
            hdr.append("Accept-Ranges: bytes\r\n");
            hdr.append("Content-Type: application/octet-stream\r\n");
            hdr.append("Content-Length: ").append(length).append("\r\n");
            if (statusCode == 206) {
                hdr.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(totalSize).append("\r\n");
            }
            hdr.append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            if (headOnly || length == 0) return;

            FileChannel ch = fis.getChannel();
            if (start > 0) {
                ch.position(start);
            }

            byte[] buf = new byte[STREAM_BUF];
            ByteBuffer bb = ByteBuffer.wrap(buf);
            long remaining = length;
            while (remaining > 0) {
                bb.clear();
                if (remaining < buf.length) bb.limit((int) remaining);
                int r = ch.read(bb);
                if (r <= 0) break;
                out.write(buf, 0, r);
                remaining -= r;
            }
            out.flush();
        } finally {
            if (fis != null) try { fis.close(); } catch (Exception ignored) {}
            if (pfd != null) try { pfd.close(); } catch (Exception ignored) {}
        }
    }

    private static String guessImageMime(String name) {
        if (name == null) return "application/octet-stream";
        String low = name.toLowerCase(java.util.Locale.ROOT);
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".gif")) return "image/gif";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".bmp")) return "image/bmp";
        if (low.endsWith(".avif")) return "image/avif";
        return "application/octet-stream";
    }

    public void servePreview(String messageId, OutputStream out) throws IOException {
        JSONObject msg = service.getStore().getMessage(messageId);
        if (msg == null || msg.optJSONObject("file") == null) {
            writeSimpleHttp(out, 404, "Not Found", "not found");
            return;
        }
        JSONObject fileObj = msg.optJSONObject("file");
        String fileId = fileObj.optString("fileId", "");
        String mime = guessImageMime(fileObj.optString("name", ""));
        long size = fileObj.optLong("size", 0);

        // 1. Local file or content URI
        Store.FileSource src = service.getStore().lookupFile(fileId);
        if (src != null) {
            ParcelFileDescriptor pfd = null;
            FileInputStream fis = null;
            try {
                long total;
                if (src.isContentUri) {
                    pfd = context.getContentResolver().openFileDescriptor(Uri.parse(src.uriOrPath), "r");
                    if (pfd != null) {
                        total = pfd.getStatSize() > 0 ? pfd.getStatSize() : src.size;
                        fis = new FileInputStream(pfd.getFileDescriptor());
                    } else {
                        total = -1;
                    }
                } else {
                    File f = new File(src.uriOrPath);
                    if (f.exists() && f.isFile()) {
                        total = f.length();
                        fis = new FileInputStream(f);
                    } else {
                        total = -1;
                    }
                }
                if (fis != null && total >= 0) {
                    String hdr = "HTTP/1.1 200 OK\r\nContent-Type: " + mime + "\r\n"
                            + "Content-Length: " + total + "\r\n"
                            + "Cache-Control: private, max-age=3600\r\nConnection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = fis.read(buf)) > 0) out.write(buf, 0, r);
                    out.flush();
                    return;
                }
            } finally {
                if (fis != null) try { fis.close(); } catch (Exception ignored) {}
                if (pfd != null) try { pfd.close(); } catch (Exception ignored) {}
            }
        }

        // 2. Remote proxy for public ("所有人") images
        if (!"public".equals(msg.optString("scope")) || size > 30L * 1024 * 1024) {
            writeSimpleHttp(out, 404, "Not Found", "unavailable");
            return;
        }
        String urlStr = resolveSourceUrl(fileObj);
        if (urlStr == null) {
            writeSimpleHttp(out, 502, "Bad Gateway", "offline");
            return;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) {
                writeSimpleHttp(out, 502, "Bad Gateway", "upstream error");
                return;
            }
            long cl = conn.getContentLengthLong();
            StringBuilder hdr = new StringBuilder();
            hdr.append("HTTP/1.1 200 OK\r\nContent-Type: ").append(mime).append("\r\n");
            hdr.append("Cache-Control: private, max-age=3600\r\n");
            if (cl >= 0) hdr.append("Content-Length: ").append(cl).append("\r\n");
            hdr.append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            try (InputStream is = conn.getInputStream()) {
                byte[] buf = new byte[65536];
                int r;
                while ((r = is.read(buf)) > 0) out.write(buf, 0, r);
            }
            out.flush();
        } catch (Exception e) {
            writeSimpleHttp(out, 502, "Bad Gateway", "proxy failed");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void writeSimpleHttp(OutputStream out, int code, String reason, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private String resolveSourceUrl(JSONObject fileObj) {
        String archDev = fileObj.optString("archivedByDeviceId", "");
        if (!archDev.isEmpty()) {
            Store.Peer p = service.getStore().getPeer(archDev);
            if (p != null && p.online && p.ip != null && !p.ip.isEmpty() && p.port > 0) {
                return "http://" + p.ip + ":" + p.port + "/p2p/files/" + fileObj.optString("fileId");
            }
            String aip = fileObj.optString("archivedIp", "");
            int aport = fileObj.optInt("archivedPort", 0);
            if (!aip.isEmpty() && aport > 0) {
                return "http://" + aip + ":" + aport + "/p2p/files/" + fileObj.optString("fileId");
            }
        }
        String srcDev = fileObj.optString("sourceDeviceId", "");
        if (!srcDev.isEmpty()) {
            Store.Peer p = service.getStore().getPeer(srcDev);
            if (p != null && p.online && p.ip != null && !p.ip.isEmpty() && p.port > 0) {
                return "http://" + p.ip + ":" + p.port + "/p2p/files/" + fileObj.optString("fileId");
            }
        }
        String sip = fileObj.optString("sourceIp", "");
        int sport = fileObj.optInt("sourcePort", 0);
        if (!sip.isEmpty() && sport > 0) {
            return "http://" + sip + ":" + sport + "/p2p/files/" + fileObj.optString("fileId");
        }
        return null;
    }

    public void startDownload(String messageId) {
        if (cancelFlags.containsKey(messageId)) return;
        AtomicBoolean cancelled = new AtomicBoolean(false);
        cancelFlags.put(messageId, cancelled);
        pool.execute(() -> {
            PowerManager.WakeLock wakeLock = null;
            WifiManager.WifiLock wifiLock = null;
            try {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lanflow:transfer");
                    wakeLock.acquire(4 * 60 * 60 * 1000L); // up to 4 hours for huge files
                }
                WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lanflow:wifi");
                    wifiLock.acquire();
                }
                runDownload(messageId, cancelled);
            } finally {
                cancelFlags.remove(messageId);
                service.updateNotification(null);
                if (wifiLock != null && wifiLock.isHeld()) try { wifiLock.release(); } catch (Exception ignored) {}
                if (wakeLock != null && wakeLock.isHeld()) try { wakeLock.release(); } catch (Exception ignored) {}
            }
        });
    }

    private void runDownload(String messageId, AtomicBoolean cancelled) {
        JSONObject msg = service.getStore().getMessage(messageId);
        if (msg == null) return;
        JSONObject fileObj = msg.optJSONObject("file");
        if (fileObj == null) return;

        String urlStr = resolveSourceUrl(fileObj);
        if (urlStr == null) {
            failTransfer(msg, "对方离线");
            return;
        }

        String fileName = sanitizeName(fileObj.optString("name", "file.bin"));
        long totalSize = fileObj.optLong("size", 0);

        // Prepare destination (direct MediaStore Downloads on Android 10+ for zero double-copy of 10GB!)
        Uri mediaUri = null;
        File fallbackPartFile = null;
        long existing = 0;

        String savedResume = service.getStore().getResumeTarget(messageId);
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                if (savedResume != null && savedResume.startsWith("content://")) {
                    mediaUri = Uri.parse(savedResume);
                    try (ParcelFileDescriptor check = context.getContentResolver().openFileDescriptor(mediaUri, "r")) {
                        if (check != null && check.getStatSize() > 0) {
                            existing = check.getStatSize();
                        }
                    } catch (Exception e) {
                        mediaUri = null;
                        existing = 0;
                    }
                }
                if (mediaUri == null) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LANFlow");
                    cv.put(MediaStore.Downloads.IS_PENDING, 1);
                    mediaUri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (mediaUri != null) {
                        service.getStore().setResumeTarget(messageId, mediaUri.toString());
                    }
                }
            } catch (Exception ignored) {
                mediaUri = null;
            }
        }

        if (mediaUri == null) {
            File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = context.getFilesDir();
            if (!dir.exists()) dir.mkdirs();
            String fid = fileObj.optString("fileId", messageId);
            String prefix = fid.length() >= 8 ? fid.substring(0, 8) : fid;
            fallbackPartFile = new File(dir, "." + prefix + "_" + fileName + ".part");
            if (fallbackPartFile.exists()) {
                existing = fallbackPartFile.length();
            }
        }

        if (totalSize > 0 && existing > totalSize) {
            existing = 0;
        }

        // Pre-check free disk space
        long remaining = totalSize - existing;
        long freeBytes = service.getStore().getFreeDiskBytes();
        if (remaining > 0 && freeBytes > 0 && remaining + 64L * 1024 * 1024 > freeBytes) {
            failTransfer(msg, "存储空间不足");
            return;
        }

        try {
            fileObj.put("status", "transferring");
            fileObj.put("bytesTransferred", existing);
            fileObj.put("speedBps", 0);
        } catch (Exception ignored) {}
        service.saveAndEmitMessage(msg, true);
        notifySenderIfDirect(msg);

        HttpURLConnection conn = null;
        ParcelFileDescriptor outPfd = null;
        FileOutputStream fos = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(30000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (existing > 0) {
                conn.setRequestProperty("Range", "bytes=" + existing + "-");
            }

            int code = conn.getResponseCode();
            if (code != 200 && code != 206) {
                failTransfer(msg, "对方返回 " + code);
                return;
            }

            boolean resumeAccepted = (code == 206 && existing > 0);
            if (!resumeAccepted) existing = 0;

            if (mediaUri != null) {
                outPfd = context.getContentResolver().openFileDescriptor(mediaUri, "rw");
                if (outPfd == null) {
                    failTransfer(msg, "无法写入下载目录");
                    return;
                }
                fos = new FileOutputStream(outPfd.getFileDescriptor());
                fos.getChannel().position(existing);
                if (!resumeAccepted) fos.getChannel().truncate(0);
            } else {
                fos = new FileOutputStream(fallbackPartFile, resumeAccepted);
            }

            byte[] buf = new byte[STREAM_BUF];
            long transferred = existing;
            long lastTick = System.currentTimeMillis();
            long lastBytes = transferred;

            try (InputStream is = conn.getInputStream()) {
                int r;
                while ((r = is.read(buf)) > 0) {
                    if (cancelled.get()) {
                        fos.flush();
                        pauseTransfer(msg, transferred);
                        return;
                    }
                    fos.write(buf, 0, r);
                    transferred += r;

                    long now = System.currentTimeMillis();
                    long elapsed = now - lastTick;
                    if (elapsed >= 300) {
                        long speed = (long) ((transferred - lastBytes) * 1000.0 / elapsed);
                        lastTick = now;
                        lastBytes = transferred;
                        fileObj.put("bytesTransferred", transferred);
                        fileObj.put("speedBps", speed);
                        service.saveAndEmitMessage(msg, false);
                        notifySenderIfDirect(msg);
                        int pct = totalSize > 0 ? (int) Math.min(100, transferred * 100 / totalSize) : 0;
                        service.updateNotification(fileName + " · " + pct + "% (" + formatSpeed(speed) + ")");
                    }
                }
            }

            fos.flush();
            fos.close();
            fos = null;
            if (outPfd != null) {
                outPfd.close();
                outPfd = null;
            }

            String finalLocation;
            if (mediaUri != null && Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                context.getContentResolver().update(mediaUri, done, null, null);
                finalLocation = mediaUri.toString();
                service.getStore().registerFile(fileObj.optString("fileId"),
                        new Store.FileSource(finalLocation, true, fileName, transferred));
            } else {
                File dir = fallbackPartFile.getParentFile();
                File finalFile = uniqueFile(dir, fileName);
                fallbackPartFile.renameTo(finalFile);
                finalLocation = finalFile.getAbsolutePath();
                service.getStore().registerFile(fileObj.optString("fileId"),
                        new Store.FileSource(finalLocation, false, fileName, transferred));
            }

            service.getStore().setResumeTarget(messageId, null);
            fileObj.put("status", "completed");
            fileObj.put("bytesTransferred", transferred);
            fileObj.put("speedBps", 0);
            fileObj.put("localPath", finalLocation);
            service.saveAndEmitMessage(msg, true);
            notifySenderIfDirect(msg);
            service.emitToast("已保存到 Download/LANFlow");
        } catch (Exception e) {
            if (cancelled.get()) {
                pauseTransfer(msg, fileObj.optLong("bytesTransferred", existing));
            } else {
                failTransfer(msg, "连接中断，可断点续传");
            }
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignored) {}
            if (outPfd != null) try { outPfd.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    private void pauseTransfer(JSONObject msg, long transferred) {
        try {
            JSONObject f = msg.optJSONObject("file");
            if (f != null) {
                f.put("status", "paused");
                f.put("bytesTransferred", transferred);
                f.put("speedBps", 0);
            }
        } catch (Exception ignored) {}
        service.saveAndEmitMessage(msg, true);
        notifySenderIfDirect(msg);
    }

    private void failTransfer(JSONObject msg, String reason) {
        try {
            JSONObject f = msg.optJSONObject("file");
            if (f != null) {
                f.put("status", "failed");
                f.put("speedBps", 0);
            }
        } catch (Exception ignored) {}
        service.saveAndEmitMessage(msg, true);
        notifySenderIfDirect(msg);
        service.emitToast(reason);
    }

    public void notifySenderIfDirect(JSONObject msg) {
        if (!"direct".equals(msg.optString("scope"))) return;
        String senderId = msg.optString("senderId", "");
        if (senderId.isEmpty() || senderId.equals(service.getStore().getDeviceId())) return;
        JSONObject f = msg.optJSONObject("file");
        if (f == null) return;

        Store.Peer peer = service.getStore().getPeer(senderId);
        String ip = (peer != null && peer.ip != null && !peer.ip.isEmpty()) ? peer.ip : f.optString("sourceIp", "");
        int port = (peer != null && peer.port > 0) ? peer.port : f.optInt("sourcePort", 0);
        if (ip.isEmpty() || port <= 0) return;

        JSONObject payload = new JSONObject();
        try {
            payload.put("messageId", msg.optString("id"));
            payload.put("fileId", f.optString("fileId"));
            payload.put("status", f.optString("status"));
            payload.put("bytesTransferred", f.optLong("bytesTransferred", 0));
            payload.put("speedBps", f.optLong("speedBps", 0));
        } catch (Exception ignored) {}

        String body = payload.toString();
        String url = "http://" + ip + ":" + port + "/p2p/transfer-status";
        pool.execute(() -> postJson(url, body));
    }

    private static String sanitizeName(String name) {
        if (name == null || name.trim().isEmpty()) return "file.bin";
        String clean = name.replaceAll("[<>:\"/\\\\|?*]", "_").trim();
        return clean.isEmpty() ? "file.bin" : clean;
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 10000; i++) {
            File c = new File(dir, stem + " (" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return f;
    }

    private static String formatSpeed(long bps) {
        if (bps >= 1024 * 1024) return String.format("%.1f MB/s", bps / (1024.0 * 1024.0));
        if (bps >= 1024) return String.format("%.0f KB/s", bps / 1024.0);
        return bps + " B/s";
    }
}
