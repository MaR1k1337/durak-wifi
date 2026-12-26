package com.durakwifi.desktop;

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

public class DesktopLanDiscovery {
    public static final int BEACON_PORT = 47777;
    private static final String BEACON_PREFIX = "DURAK_WIFI|";

    private volatile boolean beaconRunning = false;
    private Thread beaconThread;

    public static List<String> getLocalIps() {
        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) continue;
                String name = (nic.getName() + " " + nic.getDisplayName()).toLowerCase(Locale.US);
                if (name.contains("virtual") || name.contains("vmware") || name.contains("vbox")
                        || name.contains("hyper-v") || name.contains("loopback")) continue;
                boolean isLan = name.contains("wi-fi") || name.contains("wifi") || name.contains("wlan")
                        || name.contains("wireless") || name.contains("ethernet") || name.contains("eth")
                        || name.contains("en0") || name.contains("en1");
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        String ip = addr.getHostAddress();
                        if (isLan) {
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
        beaconThread = new Thread(() -> {
            DatagramSocket socket = null;
            try {
                socket = new DatagramSocket();
                socket.setBroadcast(true);
                byte[] payload = (BEACON_PREFIX + httpPort + "|" + safeName).getBytes(StandardCharsets.UTF_8);
                while (beaconRunning) {
                    for (InetAddress target : getBroadcastAddresses()) {
                        try {
                            socket.send(new DatagramPacket(payload, payload.length, target, BEACON_PORT));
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
        }, "DurakDesktopBeacon");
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

    private static JSONObject probeHost(String ip, int port) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + ":" + port + "/api/ping");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(300);
            conn.setReadTimeout(400);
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
            item.put("ip", ip);
            item.put("port", port);
            item.put("url", "http://" + ip + ":" + port + "/");
            item.put("name", ping.optString("name", "Дурак Wi-Fi"));
            item.put("rooms", ping.optInt("rooms", 0));
            return item;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static List<JSONObject> discoverHosts() {
        final Map<String, JSONObject> found = Collections.synchronizedMap(new LinkedHashMap<>());
        final List<String> myIps = getLocalIps();

        Thread udpListener = new Thread(() -> {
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
                                        item.put("ip", ip);
                                        item.put("port", port);
                                        item.put("url", "http://" + ip + ":" + port + "/");
                                        item.put("name", name);
                                        item.put("rooms", 0);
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
        }, "DurakDesktopUdpScan");
        udpListener.start();

        Set<String> candidates = new LinkedHashSet<>();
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

        ExecutorService pool = Executors.newFixedThreadPool(40);
        for (final String ip : candidates) {
            pool.execute(() -> {
                JSONObject item = probeHost(ip, 8080);
                if (item != null) {
                    found.put(item.optString("url"), item);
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

        synchronized (found) {
            return new ArrayList<>(found.values());
        }
    }
}
