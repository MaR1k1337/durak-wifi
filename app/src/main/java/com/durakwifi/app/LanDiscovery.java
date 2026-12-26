package com.durakwifi.app;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class LanDiscovery {
    public static final int BEACON_PORT = 47777;
    private static final String BEACON_PREFIX = "DURAK_WIFI|";

    private volatile boolean beaconRunning = false;
    private Thread beaconThread;

    public static List<String> getLocalIps(Context ctx) {
        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                String name = nic.getName() == null ? "" : nic.getName().toLowerCase(Locale.US);
                if (name.contains("tun") || name.contains("tap") || name.contains("vpn")
                        || name.contains("wg") || name.contains("ppp") || name.contains("rmnet")
                        || name.contains("dummy") || name.contains("ccmni") || name.contains("pdp")) continue;
                boolean isWifiLike = name.contains("wlan") || name.contains("ap") || name.contains("swlan")
                        || name.contains("tether") || name.contains("eth") || name.contains("rndis");
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        String ip = addr.getHostAddress();
                        if (isWifiLike) {
                            if (!preferred.contains(ip)) preferred.add(ip);
                        } else {
                            if (!others.contains(ip)) others.add(ip);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        List<String> result = new ArrayList<>(preferred);
        for (String ip : others) {
            if (!result.contains(ip)) result.add(ip);
        }
        return result;
    }

    @SuppressWarnings("deprecation")
    private static String getGatewayIp(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return null;
            DhcpInfo dhcp = wm.getDhcpInfo();
            if (dhcp == null || dhcp.gateway == 0) return null;
            int g = dhcp.gateway;
            return (g & 0xFF) + "." + ((g >> 8) & 0xFF) + "." + ((g >> 16) & 0xFF) + "." + ((g >> 24) & 0xFF);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static List<InetAddress> getBroadcastAddresses() {
        Set<InetAddress> out = new LinkedHashSet<>();
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                for (InterfaceAddress ia : nic.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b != null) out.add(b);
                }
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(out);
    }

    public synchronized void startBeacon(final int httpPort, final String hostName) {
        stopBeacon();
        beaconRunning = true;
        final String safeName = hostName.replace("|", " ").trim();
        beaconThread = new Thread(new Runnable() {
            @Override
            public void run() {
                DatagramSocket socket = null;
                try {
                    socket = new DatagramSocket();
                    socket.setBroadcast(true);
                    byte[] payload = (BEACON_PREFIX + httpPort + "|" + safeName).getBytes(StandardCharsets.UTF_8);
                    while (beaconRunning) {
                        List<InetAddress> targets = getBroadcastAddresses();
                        for (InetAddress target : targets) {
                            try {
                                DatagramPacket pkt = new DatagramPacket(payload, payload.length, target, BEACON_PORT);
                                socket.send(pkt);
                            } catch (Exception ignored) {
                            }
                        }
                        try {
                            Thread.sleep(1200);
                        } catch (InterruptedException ignored) {
                            break;
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (socket != null) socket.close();
                }
            }
        }, "DurakUdpBeacon");
        beaconThread.setDaemon(true);
        beaconThread.start();
    }

    public synchronized void stopBeacon() {
        beaconRunning = false;
        if (beaconThread != null) {
            beaconThread.interrupt();
            beaconThread = null;
        }
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }

    private static JSONObject probeHost(String ip, int port) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + ":" + port + "/api/ping");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(350);
            conn.setReadTimeout(450);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
                if (sb.length() > 4096) break;
            }
            br.close();
            JSONObject ping = new JSONObject(sb.toString());
            if (!"durak-wifi".equals(ping.optString("app", ""))) return null;
            JSONObject item = new JSONObject();
            put(item, "ip", ip);
            put(item, "port", port);
            put(item, "url", "http://" + ip + ":" + port + "/");
            put(item, "name", ping.optString("name", "Дурак Wi-Fi"));
            put(item, "rooms", ping.optInt("rooms", 0));
            return item;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static JSONArray discoverHosts(Context ctx) {
        final Map<String, JSONObject> found = Collections.synchronizedMap(new LinkedHashMap<String, JSONObject>());
        final List<String> myIps = getLocalIps(ctx);

        // 1. Слушаем UDP маяки в фоне (~1.8 сек)
        Thread udpListener = new Thread(new Runnable() {
            @Override
            public void run() {
                DatagramSocket socket = null;
                try {
                    socket = new DatagramSocket(BEACON_PORT);
                    socket.setReuseAddress(true);
                    socket.setSoTimeout(300);
                    byte[] buf = new byte[512];
                    long deadline = System.currentTimeMillis() + 1800;
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                            socket.receive(pkt);
                            String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8);
                            if (msg.startsWith(BEACON_PREFIX)) {
                                String[] parts = msg.split("\\|", 3);
                                if (parts.length >= 2) {
                                    int port = Integer.parseInt(parts[1]);
                                    String name = parts.length >= 3 ? parts[2] : "Дурак Wi-Fi";
                                    String ip = pkt.getAddress().getHostAddress();
                                    if (!myIps.contains(ip)) {
                                        JSONObject info = probeHost(ip, port);
                                        if (info != null) {
                                            found.put(info.optString("url"), info);
                                        } else {
                                            JSONObject item = new JSONObject();
                                            put(item, "ip", ip);
                                            put(item, "port", port);
                                            put(item, "url", "http://" + ip + ":" + port + "/");
                                            put(item, "name", name);
                                            put(item, "rooms", 0);
                                            found.put(item.optString("url"), item);
                                        }
                                    }
                                }
                            }
                        } catch (Exception ignored) {
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (socket != null) socket.close();
                }
            }
        });
        udpListener.start();

        // 2. Параллельное TCP/HTTP сканирование подсети (работает даже при блокировке UDP на точках доступа)
        Set<String> candidates = new LinkedHashSet<>();
        String gw = getGatewayIp(ctx);
        if (gw != null && !myIps.contains(gw)) candidates.add(gw);
        if (!myIps.contains("192.168.43.1")) candidates.add("192.168.43.1");
        if (!myIps.contains("172.20.10.1")) candidates.add("172.20.10.1");

        for (String ip : myIps) {
            int lastDot = ip.lastIndexOf('.');
            if (lastDot > 0) {
                String prefix = ip.substring(0, lastDot + 1);
                for (int i = 1; i <= 254; i++) {
                    String cand = prefix + i;
                    if (!myIps.contains(cand)) candidates.add(cand);
                }
            }
        }

        ExecutorService pool = Executors.newFixedThreadPool(32);
        for (final String ip : candidates) {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    JSONObject item = probeHost(ip, 8080);
                    if (item != null) {
                        found.put(item.optString("url"), item);
                    }
                }
            });
        }
        pool.shutdown();
        try {
            pool.awaitTermination(3200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        pool.shutdownNow();

        try {
            udpListener.join(400);
        } catch (InterruptedException ignored) {
        }

        JSONArray arr = new JSONArray();
        synchronized (found) {
            for (JSONObject obj : found.values()) {
                arr.put(obj);
            }
        }
        return arr;
    }
}
