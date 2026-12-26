using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;

namespace DurakWiFi.Desktop;

public sealed class DesktopLanDiscovery
{
    public const int BeaconPort = 47777;
    private const string BeaconPrefix = "DURAK_WIFI|";

    private volatile bool _beaconRunning;
    private CancellationTokenSource? _cts;

    public static List<string> GetLocalIps()
    {
        var preferred = new List<string>();
        var others = new List<string>();
        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up) continue;
                if (nic.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
                string name = (nic.Name + " " + nic.Description).ToLowerInvariant();
                if (name.Contains("virtual") || name.Contains("vmware") || name.Contains("vbox")
                    || name.Contains("hyper-v") || name.Contains("vethernet") || name.Contains("wsl")
                    || name.Contains("loopback") || name.Contains("tun") || name.Contains("tap")
                    || name.Contains("vpn") || name.Contains("wintun") || name.Contains("wireguard")
                    || name.Contains("happ") || name.Contains("nekobox") || name.Contains("sing-box")
                    || name.Contains("singbox") || name.Contains("clash") || name.Contains("tailscale")
                    || name.Contains("zerotier") || name.Contains("hamachi") || name.Contains("radmin")
                    || name.Contains("nordlynx") || name.Contains("proton") || name.Contains("amnezia")
                    || name.Contains("outline") || name.Contains("warp") || name.Contains("cloudflare")) continue;

                bool isLan = nic.NetworkInterfaceType is NetworkInterfaceType.Wireless80211 or NetworkInterfaceType.Ethernet
                             || name.Contains("wi-fi") || name.Contains("wifi") || name.Contains("wlan") || name.Contains("ethernet");

                foreach (var ua in nic.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    if (IPAddress.IsLoopback(ua.Address)) continue;
                    string ip = ua.Address.ToString();
                    if (ip.StartsWith("169.254.")) continue;

                    if (isLan)
                    {
                        if (!preferred.Contains(ip)) preferred.Add(ip);
                    }
                    else
                    {
                        if (!others.Contains(ip)) others.Add(ip);
                    }
                }
            }
        }
        catch { }

        foreach (var ip in others)
            if (!preferred.Contains(ip)) preferred.Add(ip);
        return preferred;
    }

    private static List<IPAddress> GetBroadcastAddresses()
    {
        var set = new HashSet<IPAddress> { IPAddress.Broadcast };
        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up) continue;
                if (nic.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var ua in nic.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork || ua.IPv4Mask is null) continue;
                    byte[] ipBytes = ua.Address.GetAddressBytes();
                    byte[] maskBytes = ua.IPv4Mask.GetAddressBytes();
                    byte[] bcBytes = new byte[4];
                    for (int i = 0; i < 4; i++) bcBytes[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
                    set.Add(new IPAddress(bcBytes));
                }
            }
        }
        catch { }
        return set.ToList();
    }

    public void StartBeacon(int httpPort, string hostName)
    {
        StopBeacon();
        _beaconRunning = true;
        _cts = new CancellationTokenSource();
        var ct = _cts.Token;
        string safeName = hostName.Replace('|', ' ').Trim();
        byte[] payload = Encoding.UTF8.GetBytes($"{BeaconPrefix}{httpPort}|{safeName}");

        Task.Run(async () =>
        {
            using var udp = new UdpClient();
            udp.EnableBroadcast = true;
            while (_beaconRunning && !ct.IsCancellationRequested)
            {
                foreach (var addr in GetBroadcastAddresses())
                {
                    try
                    {
                        await udp.SendAsync(payload, new IPEndPoint(addr, BeaconPort), ct);
                    }
                    catch { }
                }
                try { await Task.Delay(1200, ct); } catch { break; }
            }
        }, ct);
    }

    public void StopBeacon()
    {
        _beaconRunning = false;
        try { _cts?.Cancel(); } catch { }
        _cts?.Dispose();
        _cts = null;
    }

    private static async Task<JsonObject?> ProbeHostAsync(HttpClient client, string ip, int port)
    {
        try
        {
            using var resp = await client.GetAsync($"http://{ip}:{port}/api/ping");
            if (!resp.IsSuccessStatusCode) return null;
            string body = await resp.Content.ReadAsStringAsync();
            if (body.Length > 4096) return null;
            if (JsonNode.Parse(body) is not JsonObject ping) return null;
            if (ping["app"]?.ToString() != "durak-wifi") return null;

            return new JsonObject
            {
                ["ip"] = ip,
                ["port"] = port,
                ["url"] = $"http://{ip}:{port}/",
                ["name"] = ping["name"]?.ToString() ?? "Дурак Wi-Fi",
                ["rooms"] = int.TryParse(ping["rooms"]?.ToString(), out var r) ? r : 0
            };
        }
        catch
        {
            return null;
        }
    }

    public static JsonArray DiscoverHosts()
    {
        var found = new ConcurrentDictionary<string, JsonObject>(StringComparer.Ordinal);
        var myIps = GetLocalIps();
        using var http = new HttpClient { Timeout = TimeSpan.FromMilliseconds(450) };

        var udpTask = Task.Run(() =>
        {
            try
            {
                using var udp = new UdpClient();
                udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                udp.Client.Bind(new IPEndPoint(IPAddress.Any, BeaconPort));
                udp.Client.ReceiveTimeout = 300;
                long deadline = Environment.TickCount64 + 1800;
                while (Environment.TickCount64 < deadline)
                {
                    try
                    {
                        var remote = new IPEndPoint(IPAddress.Any, 0);
                        byte[] data = udp.Receive(ref remote);
                        string msg = Encoding.UTF8.GetString(data);
                        if (!msg.StartsWith(BeaconPrefix, StringComparison.Ordinal)) continue;
                        var parts = msg.Split('|', 3);
                        if (parts.Length < 2 || !int.TryParse(parts[1], out int port)) continue;
                        string name = parts.Length >= 3 ? parts[2] : "Дурак Wi-Fi";
                        string ip = remote.Address.ToString();
                        if (myIps.Contains(ip)) continue;

                        var probed = ProbeHostAsync(http, ip, port).GetAwaiter().GetResult();
                        var item = probed ?? new JsonObject
                        {
                            ["ip"] = ip,
                            ["port"] = port,
                            ["url"] = $"http://{ip}:{port}/",
                            ["name"] = name,
                            ["rooms"] = 0
                        };
                        found[item["url"]!.ToString()] = item;
                    }
                    catch { }
                }
            }
            catch { }
        });

        var candidates = new HashSet<string>(StringComparer.Ordinal);
        if (!myIps.Contains("192.168.43.1")) candidates.Add("192.168.43.1");
        if (!myIps.Contains("172.20.10.1")) candidates.Add("172.20.10.1");
        foreach (var ip in myIps)
        {
            int dot = ip.LastIndexOf('.');
            if (dot <= 0) continue;
            string prefix = ip[..(dot + 1)];
            for (int i = 1; i <= 254; i++)
            {
                string cand = prefix + i;
                if (!myIps.Contains(cand)) candidates.Add(cand);
            }
        }

        using var sem = new SemaphoreSlim(40);
        var tasks = candidates.Select(async ip =>
        {
            await sem.WaitAsync();
            try
            {
                var item = await ProbeHostAsync(http, ip, 8080);
                if (item is not null) found[item["url"]!.ToString()] = item;
            }
            finally
            {
                sem.Release();
            }
        }).ToArray();

        try { Task.WaitAll(tasks, 3000); } catch { }
        try { udpTask.Wait(400); } catch { }

        var arr = new JsonArray();
        foreach (var v in found.Values) arr.Add(v);
        return arr;
    }
}
