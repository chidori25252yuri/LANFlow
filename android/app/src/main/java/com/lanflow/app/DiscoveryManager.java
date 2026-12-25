package com.lanflow.app;

import android.content.Context;
import android.net.wifi.WifiManager;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class DiscoveryManager {
    public static final int DISCOVERY_PORT = 53318;
    public static final String MULTICAST_ADDR = "224.0.0.167";

    private final Context context;
    private final LanFlowService service;
    private volatile boolean running = false;
    private WifiManager.MulticastLock multicastLock;
    private MulticastSocket socket;
    private ScheduledExecutorService scheduler;

    public DiscoveryManager(Context context, LanFlowService service) {
        this.context = context.getApplicationContext();
        this.service = service;
    }

    public void start() {
        if (running) return;
        running = true;
        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("lanflow_discovery");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {}

        Thread reader = new Thread(this::listenLoop, "lanflow-udp-rx");
        reader.setDaemon(true);
        reader.start();

        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(this::broadcastHello, 0, 2500, TimeUnit.MILLISECONDS);
        scheduler.scheduleAtFixedRate(() -> {
            if (service.getStore().expirePeers(10000)) {
                service.emitPeers();
            }
        }, 3, 3, TimeUnit.SECONDS);
    }

    public void stop() {
        running = false;
        new Thread(this::broadcastBye).start();
        if (scheduler != null) scheduler.shutdownNow();
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) {}
        }
        if (multicastLock != null && multicastLock.isHeld()) {
            try { multicastLock.release(); } catch (Exception ignored) {}
        }
    }

    private void listenLoop() {
        try {
            socket = new MulticastSocket(null);
            socket.setReuseAddress(true);
            socket.setBroadcast(true);
            socket.bind(new InetSocketAddress(DISCOVERY_PORT));
            try {
                socket.joinGroup(InetAddress.getByName(MULTICAST_ADDR));
            } catch (Exception ignored) {}

            byte[] buf = new byte[8192];
            while (running) {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                socket.receive(dp);
                String raw = new String(dp.getData(), dp.getOffset(), dp.getLength(), StandardCharsets.UTF_8);
                handlePacket(raw, dp.getAddress().getHostAddress());
            }
        } catch (Exception ignored) {}
    }

    private void handlePacket(String raw, String remoteIp) {
        try {
            JSONObject o = new JSONObject(raw);
            String type = o.optString("type", "");
            String devId = o.optString("deviceId", "");
            if (devId.isEmpty() || devId.equals(service.getStore().getDeviceId())) return;

            if ("bye".equals(type)) {
                if (service.getStore().markPeerOffline(devId)) {
                    service.emitPeers();
                }
                return;
            }
            if ("hello".equals(type)) {
                int port = o.optInt("port", 0);
                if (port <= 0) return;
                Store.Peer peer = new Store.Peer();
                peer.deviceId = devId;
                peer.name = o.optString("name", "Device");
                peer.platform = o.optString("platform", "windows");
                peer.ip = remoteIp;
                peer.port = port;
                peer.archiveEnabled = o.optBoolean("archiveEnabled", false);

                boolean[] res = service.getStore().upsertPeer(peer);
                if (res[0]) service.emitPeers();
                if (res[1]) {
                    sendUnicastHello(remoteIp);
                    service.syncPublicFromPeer(peer);
                }
            }
        } catch (Exception ignored) {}
    }

    private byte[] buildPacket(String type) {
        JSONObject o = new JSONObject();
        try {
            Store st = service.getStore();
            o.put("type", type);
            o.put("version", 1);
            o.put("deviceId", st.getDeviceId());
            o.put("name", st.getName());
            o.put("platform", "android");
            o.put("port", st.getPort());
            o.put("archiveEnabled", false);
        } catch (Exception ignored) {}
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void sendUnicastHello(String ip) {
        new Thread(() -> {
            try (DatagramSocket s = new DatagramSocket()) {
                byte[] data = buildPacket("hello");
                s.send(new DatagramPacket(data, data.length, InetAddress.getByName(ip), DISCOVERY_PORT));
            } catch (Exception ignored) {}
        }).start();
    }

    public void broadcastHello() {
        broadcastData(buildPacket("hello"));
    }

    public void broadcastBye() {
        broadcastData(buildPacket("bye"));
    }

    private void broadcastData(byte[] data) {
        Set<InetAddress> targets = new HashSet<>();
        try { targets.add(InetAddress.getByName(MULTICAST_ADDR)); } catch (Exception ignored) {}
        try { targets.add(InetAddress.getByName("255.255.255.255")); } catch (Exception ignored) {}

        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address && ia.getBroadcast() != null) {
                        targets.add(ia.getBroadcast());
                    }
                }
            }
        } catch (Exception ignored) {}

        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            for (InetAddress addr : targets) {
                try {
                    s.send(new DatagramPacket(data, data.length, addr, DISCOVERY_PORT));
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }
}
