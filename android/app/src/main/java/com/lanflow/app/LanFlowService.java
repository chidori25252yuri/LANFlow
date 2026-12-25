package com.lanflow.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.UUID;

public class LanFlowService extends Service {
    private static final String CHANNEL_ID = "lanflow_channel";
    private static final String MSG_CHANNEL_ID = "lanflow_messages";
    private static final int NOTIF_ID = 1001;
    private int msgNotifSeq = 2000;

    private static volatile LanFlowService instance;
    private static volatile boolean uiVisible = false;

    public static void setUiVisible(boolean visible) { uiVisible = visible; }
    public static boolean isUiVisible() { return uiVisible; }

    private Store store;
    private TransferEngine transfers;
    private HttpServerEngine httpServer;
    private DiscoveryManager discovery;
    private volatile int port = 53319;

    public static LanFlowService getInstance() { return instance; }

    public Store getStore() { return store; }
    public TransferEngine getTransfers() { return transfers; }
    public DiscoveryManager getDiscovery() { return discovery; }
    public int getPort() { return port; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createNotificationChannel();
        startForegroundCompat("Wi-Fi 自动发现运行中");

        store = new Store(this);
        transfers = new TransferEngine(this, this);
        httpServer = new HttpServerEngine(this, this);
        try {
            port = httpServer.start();
            store.setPort(port);
        } catch (Exception ignored) {}

        discovery = new DiscoveryManager(this, this);
        discovery.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        instance = null;
        if (discovery != null) discovery.stop();
        if (httpServer != null) httpServer.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "后台发现服务", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);

            NotificationChannel msgCh = new NotificationChannel(MSG_CHANNEL_ID, "新消息提醒", NotificationManager.IMPORTANCE_HIGH);
            msgCh.enableVibration(true);
            msgCh.setShowBadge(true);
            nm.createNotificationChannel(msgCh);
        }
    }

    public void notifyIncomingMessage(JSONObject msg) {
        if (msg == null) return;
        if (!store.isNotifySystem()) return;
        String senderId = msg.optString("senderId", "");
        if (senderId.equals(store.getDeviceId())) return;
        // Fire native Android heads-up notification whenever app is not actively focused
        if (uiVisible) return;

        String scope = msg.optString("scope", "public");
        String sender = msg.optString("senderName", "设备");
        String kind = msg.optString("kind", "text");
        String title = "public".equals(scope) ? ("所有人 · " + sender) : sender;
        String body;
        if ("file".equals(kind)) {
            JSONObject f = msg.optJSONObject("file");
            String fname = f != null ? f.optString("name", "文件") : "文件";
            String prefix = "direct".equals(scope) ? "发来文件（待接受）：" : "[文件] ";
            body = prefix + fname;
        } else {
            body = msg.optString("text", "");
        }

        Intent launch = new Intent(this, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 10, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, MSG_CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setDefaults(Notification.DEFAULT_ALL)
                .setPriority(Notification.PRIORITY_HIGH)
                .build();

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            msgNotifSeq = 2000 + ((msgNotifSeq - 2000 + 1) % 8);
            nm.notify(msgNotifSeq, n);
        }
    }

    private Notification buildNotification(String text) {
        Intent launch = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("LANFlow")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void startForegroundCompat(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    public void updateNotification(String text) {
        String label = (text == null || text.isEmpty()) ? "Wi-Fi 自动发现运行中" : text;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(label));
    }

    public void emitPeers() {
        JSONObject evt = new JSONObject();
        try {
            evt.put("type", "peers");
            evt.put("peers", store.listPeersJson());
            httpServer.broadcastSse(evt.toString());
        } catch (Exception ignored) {}
    }

    public void emitSelf() {
        JSONObject evt = new JSONObject();
        try {
            evt.put("type", "self");
            evt.put("self", store.getSelfJson());
            httpServer.broadcastSse(evt.toString());
        } catch (Exception ignored) {}
    }

    public void emitToast(String text) {
        JSONObject evt = new JSONObject();
        try {
            evt.put("type", "toast");
            evt.put("text", text);
            httpServer.broadcastSse(evt.toString());
        } catch (Exception ignored) {}
    }

    public JSONObject saveAndEmitMessage(JSONObject msg, boolean persist) {
        JSONObject saved = store.upsertMessage(msg, persist);
        JSONObject evt = new JSONObject();
        try {
            evt.put("type", "message");
            evt.put("message", saved);
            httpServer.broadcastSse(evt.toString());
        } catch (Exception ignored) {}
        return saved;
    }

    public void announcePickedUri(String roomId, Uri uri) {
        new Thread(() -> {
            try {
                String name = "file.bin";
                long size = 0;
                try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        int nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                        if (nameIdx >= 0) {
                            String n = c.getString(nameIdx);
                            if (n != null && !n.isEmpty()) name = n;
                        }
                        if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                            size = c.getLong(sizeIdx);
                        }
                    }
                }
                if (size <= 0) {
                    try (android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
                        if (pfd != null && pfd.getStatSize() > 0) size = pfd.getStatSize();
                    } catch (Exception ignored) {}
                }

                boolean isDirect = roomId != null && !roomId.isEmpty() && !"all".equals(roomId);
                String fileId = UUID.randomUUID().toString();
                store.registerFile(fileId, new Store.FileSource(uri.toString(), true, name, size));

                JSONObject fileObj = new JSONObject();
                fileObj.put("fileId", fileId);
                fileObj.put("name", name);
                fileObj.put("size", size);
                fileObj.put("sourceDeviceId", store.getDeviceId());
                fileObj.put("sourcePort", store.getPort());
                fileObj.put("status", isDirect ? "offered" : "available");
                fileObj.put("bytesTransferred", 0);
                fileObj.put("speedBps", 0);
                fileObj.put("localPath", uri.toString());

                JSONObject msg = new JSONObject();
                msg.put("id", UUID.randomUUID().toString());
                msg.put("roomId", isDirect ? roomId : "all");
                msg.put("scope", isDirect ? "direct" : "public");
                msg.put("senderId", store.getDeviceId());
                msg.put("senderName", store.getName());
                msg.put("senderPlatform", "android");
                msg.put("targetId", isDirect ? roomId : "");
                msg.put("kind", "file");
                msg.put("timestamp", System.currentTimeMillis());
                msg.put("file", fileObj);

                JSONObject wire = new JSONObject(msg.toString());
                wire.getJSONObject("file").put("localPath", "");
                String wireStr = wire.toString();

                if (isDirect) {
                    Store.Peer p = store.getPeer(roomId);
                    if (p == null || !p.online) {
                        emitToast("对方离线");
                        return;
                    }
                    boolean ok = transfers.postJson("http://" + p.ip + ":" + p.port + "/p2p/message", wireStr);
                    if (!ok) {
                        emitToast("发送请求失败");
                        return;
                    }
                    saveAndEmitMessage(msg, true);
                    return;
                }

                saveAndEmitMessage(msg, true);
                List<Store.Peer> peers = store.listPeers();
                for (Store.Peer p : peers) {
                    if (p.online && p.ip != null && !p.ip.isEmpty() && p.port > 0) {
                        transfers.postJson("http://" + p.ip + ":" + p.port + "/p2p/message", wireStr);
                    }
                }
            } catch (Exception e) {
                emitToast("读取文件失败");
            }
        }).start();
    }

    public void syncPublicFromPeer(Store.Peer peer) {
        new Thread(() -> {
            String raw = transfers.getString("http://" + peer.ip + ":" + peer.port + "/p2p/public/sync?since=0");
            if (raw == null || raw.isEmpty()) return;
            try {
                JSONArray arr = new JSONArray(raw);
                boolean changed = false;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject m = arr.optJSONObject(i);
                    if (m == null) continue;
                    String id = m.optString("id", "");
                    if (id.isEmpty() || store.getMessage(id) != null) continue;
                    m.put("roomId", "all");
                    JSONObject f = m.optJSONObject("file");
                    if (f != null) {
                        if (peer.deviceId.equals(f.optString("archivedByDeviceId", ""))) {
                            f.put("archivedIp", peer.ip);
                            f.put("archivedPort", peer.port);
                        }
                        if (peer.deviceId.equals(f.optString("sourceDeviceId", ""))) {
                            f.put("sourceIp", peer.ip);
                            f.put("sourcePort", peer.port);
                        }
                        f.put("localPath", "");
                    }
                    store.upsertMessage(m, true);
                    changed = true;
                }
                if (changed) {
                    JSONObject evt = new JSONObject();
                    evt.put("type", "sync");
                    httpServer.broadcastSse(evt.toString());
                }
            } catch (Exception ignored) {}
        }).start();
    }
}
