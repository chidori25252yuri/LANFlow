package com.lanflow.app;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class Store {
    public static class Peer {
        public String deviceId;
        public String name;
        public String platform;
        public String ip;
        public int port;
        public boolean archiveEnabled;
        public boolean online;
        public long lastSeen;

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("deviceId", deviceId);
                o.put("name", name);
                o.put("platform", platform);
                o.put("ip", ip);
                o.put("port", port);
                o.put("archiveEnabled", archiveEnabled);
                o.put("online", online);
                o.put("lastSeen", lastSeen);
            } catch (Exception ignored) {}
            return o;
        }

        public static Peer fromJson(JSONObject o) {
            Peer p = new Peer();
            p.deviceId = o.optString("deviceId", "");
            p.name = o.optString("name", "Device");
            p.platform = o.optString("platform", "android");
            p.ip = o.optString("ip", "");
            p.port = o.optInt("port", 53319);
            p.archiveEnabled = o.optBoolean("archiveEnabled", false);
            p.online = false;
            p.lastSeen = o.optLong("lastSeen", 0);
            return p;
        }
    }

    public static class FileSource {
        public final String uriOrPath;
        public final boolean isContentUri;
        public final String name;
        public final long size;

        public FileSource(String uriOrPath, boolean isContentUri, String name, long size) {
            this.uriOrPath = uriOrPath;
            this.isContentUri = isContentUri;
            this.name = name;
            this.size = size;
        }
    }

    private final Context context;
    private final File dataDir;
    private String deviceId;
    private String name;
    private int port = 53319;
    private boolean notifySystem = true;
    private boolean notifyInApp = true;
    private final Map<String, Peer> peers = new HashMap<>();
    private final Map<String, JSONObject> messages = new HashMap<>();
    private final Map<String, FileSource> fileRegistry = new HashMap<>();
    // messageId -> pending MediaStore content URI or local part path for resume
    private final Map<String, String> resumeTargets = new HashMap<>();

    public Store(Context context) {
        this.context = context.getApplicationContext();
        this.dataDir = new File(this.context.getFilesDir(), "lanflow");
        if (!this.dataDir.exists()) this.dataDir.mkdirs();
        load();
    }

    private synchronized void load() {
        JSONObject cfg = readJsonObj(new File(dataDir, "config.json"));
        if (cfg != null) {
            deviceId = cfg.optString("deviceId", "");
            name = cfg.optString("name", "");
            port = cfg.optInt("port", 53319);
            notifySystem = cfg.optBoolean("notifySystem", true);
            notifyInApp = cfg.optBoolean("notifyInApp", true);
        }
        if (deviceId == null || deviceId.isEmpty()) {
            deviceId = UUID.randomUUID().toString();
        }
        if (name == null || name.isEmpty()) {
            name = (Build.MODEL != null && !Build.MODEL.isEmpty()) ? Build.MODEL : "Android";
        }
        saveConfigLocked();

        JSONArray peerArr = readJsonArr(new File(dataDir, "peers.json"));
        if (peerArr != null) {
            for (int i = 0; i < peerArr.length(); i++) {
                JSONObject o = peerArr.optJSONObject(i);
                if (o != null) {
                    Peer p = Peer.fromJson(o);
                    if (!p.deviceId.isEmpty() && !p.deviceId.equals(deviceId)) {
                        peers.put(p.deviceId, p);
                    }
                }
            }
        }

        JSONArray msgArr = readJsonArr(new File(dataDir, "messages.json"));
        if (msgArr != null) {
            for (int i = 0; i < msgArr.length(); i++) {
                JSONObject m = msgArr.optJSONObject(i);
                if (m != null) {
                    String id = m.optString("id", "");
                    if (!id.isEmpty()) {
                        JSONObject f = m.optJSONObject("file");
                        if (f != null && "transferring".equals(f.optString("status"))) {
                            try {
                                f.put("status", "paused");
                                f.put("speedBps", 0);
                            } catch (Exception ignored) {}
                        }
                        if (f != null) {
                            String lp = f.optString("localPath", "");
                            String fid = f.optString("fileId", "");
                            if (!lp.isEmpty() && !fid.isEmpty()) {
                                boolean isUri = lp.startsWith("content://");
                                fileRegistry.put(fid, new FileSource(lp, isUri, f.optString("name", "file"), f.optLong("size", 0)));
                            }
                        }
                        messages.put(id, m);
                    }
                }
            }
        }
    }

    public synchronized JSONObject getSelfJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("deviceId", deviceId);
            o.put("name", name);
            o.put("platform", "android");
            o.put("port", port);
            o.put("archiveEnabled", false);
            o.put("notifySystem", notifySystem);
            o.put("notifyInApp", notifyInApp);
        } catch (Exception ignored) {}
        return o;
    }

    public synchronized String getDeviceId() { return deviceId; }
    public synchronized String getName() { return name; }
    public synchronized int getPort() { return port; }
    public synchronized boolean isNotifySystem() { return notifySystem; }
    public synchronized boolean isNotifyInApp() { return notifyInApp; }

    public synchronized void setPort(int p) {
        this.port = p;
        saveConfigLocked();
    }

    public synchronized JSONObject updateSettings(String newName, Boolean newNotifySystem, Boolean newNotifyInApp) {
        if (newName != null && !newName.trim().isEmpty()) {
            this.name = newName.trim();
        }
        if (newNotifySystem != null) {
            this.notifySystem = newNotifySystem;
        }
        if (newNotifyInApp != null) {
            this.notifyInApp = newNotifyInApp;
        }
        saveConfigLocked();
        return getSelfJson();
    }

    public synchronized boolean[] upsertPeer(Peer incoming) {
        if (incoming.deviceId == null || incoming.deviceId.isEmpty() || incoming.deviceId.equals(deviceId)) {
            return new boolean[]{false, false};
        }
        Peer existing = peers.get(incoming.deviceId);
        long now = System.currentTimeMillis();
        if (existing == null) {
            incoming.online = true;
            incoming.lastSeen = now;
            peers.put(incoming.deviceId, incoming);
            savePeersLocked();
            return new boolean[]{true, true};
        }
        boolean wasOffline = !existing.online;
        boolean changed = wasOffline
                || !safeEq(existing.name, incoming.name)
                || !safeEq(existing.ip, incoming.ip)
                || existing.port != incoming.port
                || !safeEq(existing.platform, incoming.platform)
                || existing.archiveEnabled != incoming.archiveEnabled;
        existing.name = incoming.name;
        existing.ip = incoming.ip;
        existing.port = incoming.port;
        existing.platform = incoming.platform;
        existing.archiveEnabled = incoming.archiveEnabled;
        existing.online = true;
        existing.lastSeen = now;
        if (changed) savePeersLocked();
        return new boolean[]{changed, wasOffline};
    }

    public synchronized boolean markPeerOffline(String id) {
        Peer p = peers.get(id);
        if (p != null && p.online) {
            p.online = false;
            return true;
        }
        return false;
    }

    public synchronized boolean expirePeers(long timeoutMs) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (Peer p : peers.values()) {
            if (p.online && now - p.lastSeen > timeoutMs) {
                p.online = false;
                changed = true;
            }
        }
        return changed;
    }

    public synchronized Peer getPeer(String id) {
        Peer p = peers.get(id);
        if (p == null) return null;
        Peer cp = new Peer();
        cp.deviceId = p.deviceId;
        cp.name = p.name;
        cp.platform = p.platform;
        cp.ip = p.ip;
        cp.port = p.port;
        cp.archiveEnabled = p.archiveEnabled;
        cp.online = p.online;
        cp.lastSeen = p.lastSeen;
        return cp;
    }

    public synchronized List<Peer> listPeers() {
        List<Peer> out = new ArrayList<>();
        for (Peer p : peers.values()) {
            out.add(getPeer(p.deviceId));
        }
        return out;
    }

    public synchronized JSONArray listPeersJson() {
        JSONArray arr = new JSONArray();
        for (Peer p : peers.values()) {
            arr.put(p.toJson());
        }
        return arr;
    }

    public synchronized JSONObject upsertMessage(JSONObject msg, boolean persist) {
        String id = msg.optString("id", "");
        if (id.isEmpty()) return msg;
        try {
            JSONObject cp = new JSONObject(msg.toString());
            messages.put(id, cp);
            if (persist) saveMessagesLocked();
            return new JSONObject(cp.toString());
        } catch (Exception e) {
            return msg;
        }
    }

    public synchronized JSONObject getMessage(String id) {
        JSONObject m = messages.get(id);
        if (m == null) return null;
        try {
            return new JSONObject(m.toString());
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized JSONArray listMessagesJson() {
        List<JSONObject> list = new ArrayList<>(messages.values());
        Collections.sort(list, Comparator.comparingLong(o -> o.optLong("timestamp", 0)));
        JSONArray arr = new JSONArray();
        for (JSONObject m : list) {
            arr.put(m);
        }
        return arr;
    }

    public synchronized JSONArray publicMessagesSince(long since) {
        JSONArray arr = new JSONArray();
        for (JSONObject m : messages.values()) {
            if ("public".equals(m.optString("scope")) && m.optLong("timestamp", 0) > since) {
                try {
                    JSONObject cp = new JSONObject(m.toString());
                    JSONObject f = cp.optJSONObject("file");
                    if (f != null) f.put("localPath", "");
                    arr.put(cp);
                } catch (Exception ignored) {}
            }
        }
        return arr;
    }

    public synchronized long latestPublicTimestamp() {
        long max = 0;
        for (JSONObject m : messages.values()) {
            if ("public".equals(m.optString("scope"))) {
                long ts = m.optLong("timestamp", 0);
                if (ts > max) max = ts;
            }
        }
        return max;
    }

    public synchronized void registerFile(String fileId, FileSource src) {
        fileRegistry.put(fileId, src);
    }

    public synchronized FileSource lookupFile(String fileId) {
        return fileRegistry.get(fileId);
    }

    public synchronized void setResumeTarget(String msgId, String uriOrPath) {
        if (uriOrPath == null) resumeTargets.remove(msgId);
        else resumeTargets.put(msgId, uriOrPath);
    }

    public synchronized String getResumeTarget(String msgId) {
        return resumeTargets.get(msgId);
    }

    public long getFreeDiskBytes() {
        try {
            File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = context.getFilesDir();
            StatFs sf = new StatFs(dir.getAbsolutePath());
            return sf.getAvailableBytes();
        } catch (Exception e) {
            return 0;
        }
    }

    private void saveConfigLocked() {
        writeAtomic(new File(dataDir, "config.json"), getSelfJson().toString());
    }

    private void savePeersLocked() {
        writeAtomic(new File(dataDir, "peers.json"), listPeersJson().toString());
    }

    private void saveMessagesLocked() {
        writeAtomic(new File(dataDir, "messages.json"), listMessagesJson().toString());
    }

    private static boolean safeEq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static void writeAtomic(File target, String content) {
        File tmp = new File(target.getAbsolutePath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        } catch (Exception e) {
            return;
        }
        if (target.exists()) target.delete();
        tmp.renameTo(target);
    }

    private static JSONObject readJsonObj(File f) {
        String s = readString(f);
        if (s == null) return null;
        try { return new JSONObject(s); } catch (Exception e) { return null; }
    }

    private static JSONArray readJsonArr(File f) {
        String s = readString(f);
        if (s == null) return null;
        try { return new JSONArray(s); } catch (Exception e) { return null; }
    }

    private static String readString(File f) {
        if (!f.exists()) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }
}
