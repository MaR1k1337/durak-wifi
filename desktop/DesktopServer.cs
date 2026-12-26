using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;

namespace DurakWiFi.Desktop;

public sealed class DesktopServer
{
    private readonly DurakEngine _engine = new();
    private readonly byte[] _gameHtmlBytes;
    private readonly string _hostName;

    private volatile bool _running;
    private int _port = 8080;
    private TcpListener? _listener;
    private CancellationTokenSource? _cts;

    public DesktopServer(byte[] gameHtmlBytes, string hostName)
    {
        _gameHtmlBytes = gameHtmlBytes;
        _hostName = string.IsNullOrWhiteSpace(hostName) ? "ПК Хост" : hostName.Trim();
    }

    public bool IsRunning => _running;
    public int Port => _port;
    public string HostName => _hostName;

    public int Start(int basePort = 8080)
    {
        if (_running) return _port;
        Exception? lastEx = null;
        for (int candidate = basePort; candidate < basePort + 10; candidate++)
        {
            try
            {
                var l = new TcpListener(IPAddress.Any, candidate);
                l.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                l.Start(50);
                _listener = l;
                _port = candidate;
                break;
            }
            catch (Exception ex)
            {
                lastEx = ex;
            }
        }
        if (_listener is null)
            throw lastEx ?? new IOException("Не удалось открыть порт");

        _running = true;
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        Task.Run(() => AcceptLoop(token), token);
        return _port;
    }

    public void Stop()
    {
        _running = false;
        try { _cts?.Cancel(); } catch { }
        try { _listener?.Stop(); } catch { }
        _listener = null;
        _cts?.Dispose();
        _cts = null;
    }

    private async Task AcceptLoop(CancellationToken ct)
    {
        while (_running && !ct.IsCancellationRequested)
        {
            TcpClient? client = null;
            try
            {
                var listener = _listener;
                if (listener is null) break;
                client = await listener.AcceptTcpClientAsync(ct);
                var c = client;
                _ = Task.Run(() => HandleClientAsync(c), ct);
            }
            catch
            {
                client?.Dispose();
                if (!_running || ct.IsCancellationRequested) break;
            }
        }
    }

    private async Task HandleClientAsync(TcpClient client)
    {
        using (client)
        {
            client.ReceiveTimeout = 8000;
            client.SendTimeout = 8000;
            try
            {
                using var stream = client.GetStream();
                var headerBytes = new MemoryStream(1024);
                var one = new byte[1];
                int state = 0;
                while (headerBytes.Length < 16384)
                {
                    int n = await stream.ReadAsync(one.AsMemory(0, 1));
                    if (n <= 0) return;
                    byte b = one[0];
                    headerBytes.WriteByte(b);
                    if (state == 0 && b == '\r') state = 1;
                    else if (state == 1 && b == '\n') state = 2;
                    else if (state == 2 && b == '\r') state = 3;
                    else if (state == 3 && b == '\n') { state = 4; break; }
                    else state = b == '\r' ? 1 : 0;
                }
                if (state != 4) return;

                string headerStr = Encoding.Latin1.GetString(headerBytes.ToArray());
                string[] lines = headerStr.Split("\r\n");
                if (lines.Length == 0) return;

                string[] reqLine = lines[0].Split(' ');
                if (reqLine.Length < 2) return;
                string method = reqLine[0].ToUpperInvariant();
                string rawTarget = reqLine[1];

                int contentLength = 0;
                for (int i = 1; i < lines.Length; i++)
                {
                    int colon = lines[i].IndexOf(':');
                    if (colon <= 0) continue;
                    string k = lines[i][..colon].Trim().ToLowerInvariant();
                    string v = lines[i][(colon + 1)..].Trim();
                    if (k == "content-length") int.TryParse(v, out contentLength);
                }

                if (contentLength > 65536)
                {
                    await SendJsonAsync(stream, 413, "{\"error\":\"Body too large\"}");
                    return;
                }

                byte[] bodyBytes = new byte[contentLength];
                int read = 0;
                while (read < contentLength)
                {
                    int n = await stream.ReadAsync(bodyBytes.AsMemory(read, contentLength - read));
                    if (n <= 0) break;
                    read += n;
                }
                string bodyStr = Encoding.UTF8.GetString(bodyBytes, 0, read);

                if (method == "OPTIONS")
                {
                    await SendEmptyAsync(stream, 204, "No Content");
                    return;
                }

                string path = rawTarget;
                string query = "";
                int qIdx = rawTarget.IndexOf('?');
                if (qIdx >= 0)
                {
                    path = rawTarget[..qIdx];
                    query = rawTarget[(qIdx + 1)..];
                }

                if (method == "GET")
                    await HandleGetAsync(stream, path, query);
                else if (method == "POST")
                    await HandlePostAsync(stream, path, bodyStr);
                else
                    await SendJsonAsync(stream, 405, "{\"error\":\"Method not allowed\"}");
            }
            catch
            {
            }
        }
    }

    private async Task HandleGetAsync(NetworkStream stream, string path, string query)
    {
        if (path is "/" or "/index.html")
        {
            await SendBytesAsync(stream, 200, "OK", "text/html; charset=utf-8", _gameHtmlBytes);
            return;
        }
        if (path == "/favicon.ico")
        {
            await SendEmptyAsync(stream, 204, "No Content");
            return;
        }
        if (path == "/api/ping")
        {
            var o = new JsonObject
            {
                ["app"] = "durak-wifi",
                ["port"] = _port,
                ["name"] = _hostName,
                ["rooms"] = _engine.CountWaitingRooms()
            };
            await SendJsonAsync(stream, 200, o.ToJsonString());
            return;
        }
        if (path == "/api/info")
        {
            var urls = new JsonArray();
            foreach (var ip in DesktopLanDiscovery.GetLocalIps())
                urls.Add($"http://{ip}:{_port}");
            var o = new JsonObject
            {
                ["port"] = _port,
                ["urls"] = urls
            };
            await SendJsonAsync(stream, 200, o.ToJsonString());
            return;
        }
        if (path == "/api/rooms")
        {
            var r = _engine.ListRooms();
            await SendJsonAsync(stream, r.Status, r.Body.ToJsonString());
            return;
        }
        if (path == "/api/state")
        {
            var qs = ParseQuery(query);
            string code = qs.GetValueOrDefault("code", "").Trim();
            string token = qs.GetValueOrDefault("token", "").Trim();
            int v = -1;
            int.TryParse(qs.GetValueOrDefault("v", "-1"), out v);
            var r = _engine.GetState(code, token, v);
            await SendJsonAsync(stream, r.Status, r.Body.ToJsonString());
            return;
        }
        await SendJsonAsync(stream, 404, "{\"error\":\"Not found\"}");
    }

    private async Task HandlePostAsync(NetworkStream stream, string path, string bodyStr)
    {
        JsonObject data;
        try
        {
            data = string.IsNullOrWhiteSpace(bodyStr)
                ? new JsonObject()
                : (JsonNode.Parse(bodyStr) as JsonObject ?? new JsonObject());
        }
        catch
        {
            await SendJsonAsync(stream, 400, "{\"error\":\"Некорректный JSON\"}");
            return;
        }

        DurakEngine.ApiResult r = path switch
        {
            "/api/create" => _engine.CreateRoom(data),
            "/api/join" => _engine.JoinRoom(data),
            "/api/action" => _engine.ApplyAction(data),
            "/api/leave" => _engine.LeaveRoom(data),
            _ => new DurakEngine.ApiResult(404, new JsonObject { ["error"] = "Not found" })
        };
        await SendJsonAsync(stream, r.Status, r.Body.ToJsonString());
    }

    private static Dictionary<string, string> ParseQuery(string query)
    {
        var map = new Dictionary<string, string>(StringComparer.Ordinal);
        if (string.IsNullOrEmpty(query)) return map;
        foreach (var pair in query.Split('&'))
        {
            int idx = pair.IndexOf('=');
            if (idx > 0)
            {
                string k = Uri.UnescapeDataString(pair[..idx].Replace('+', ' '));
                string v = Uri.UnescapeDataString(pair[(idx + 1)..].Replace('+', ' '));
                map[k] = v;
            }
        }
        return map;
    }

    private static string ReasonPhrase(int status) => status switch
    {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        413 => "Payload Too Large",
        _ => "OK"
    };

    private static async Task SendEmptyAsync(NetworkStream stream, int status, string reason)
    {
        string hdr = $"HTTP/1.1 {status} {reason}\r\n" +
                     "Access-Control-Allow-Origin: *\r\n" +
                     "Access-Control-Allow-Headers: Content-Type\r\n" +
                     "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                     "Connection: close\r\n\r\n";
        await stream.WriteAsync(Encoding.Latin1.GetBytes(hdr));
        await stream.FlushAsync();
    }

    private static Task SendJsonAsync(NetworkStream stream, int status, string json)
        => SendBytesAsync(stream, status, ReasonPhrase(status), "application/json; charset=utf-8", Encoding.UTF8.GetBytes(json));

    private static async Task SendBytesAsync(NetworkStream stream, int status, string reason, string contentType, byte[] body)
    {
        string hdr = $"HTTP/1.1 {status} {reason}\r\n" +
                     $"Content-Type: {contentType}\r\n" +
                     $"Content-Length: {body.Length}\r\n" +
                     "Cache-Control: no-store\r\n" +
                     "Access-Control-Allow-Origin: *\r\n" +
                     "Access-Control-Allow-Headers: Content-Type\r\n" +
                     "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                     "Connection: close\r\n\r\n";
        await stream.WriteAsync(Encoding.Latin1.GetBytes(hdr));
        await stream.WriteAsync(body);
        await stream.FlushAsync();
    }
}
