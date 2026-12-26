using System.Diagnostics;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text.Json.Nodes;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace DurakWiFi.Desktop;

public sealed class MainForm : Form
{
    private const string LauncherUrl = "https://durak.local/launcher.html";
    private const int DwmwaUseImmersiveDarkModeBefore20H1 = 19;
    private const int DwmwaUseImmersiveDarkMode = 20;

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    private readonly WebView2 _webView;
    private readonly DesktopLanDiscovery _discovery = new();
    private readonly byte[] _gameHtmlBytes;
    private readonly string _webDir;
    private DesktopServer? _server;

    private bool _isFullscreen;
    private FormWindowState _prevWindowState = FormWindowState.Normal;
    private Rectangle _prevBounds;

    public MainForm()
    {
        Text = "Дурак Wi-Fi";
        Size = new Size(1040, 740);
        MinimumSize = new Size(440, 660);
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = Color.FromArgb(33, 53, 73);
        KeyPreview = true;
        KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.F11)
            {
                e.Handled = true;
                ToggleFullscreen();
            }
        };

        try
        {
            using var icoStream = LoadEmbeddedStream("DurakWiFi.durak.ico");
            if (icoStream is not null) Icon = new Icon(icoStream);
        }
        catch { }

        _gameHtmlBytes = LoadEmbeddedBytes("DurakWiFi.game.html");
        string baseData = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "DurakWiFi");
        _webDir = Path.Combine(baseData, "web");
        Directory.CreateDirectory(_webDir);
        File.WriteAllBytes(Path.Combine(_webDir, "launcher.html"), LoadEmbeddedBytes("DurakWiFi.launcher.html"));

        _webView = new WebView2
        {
            Dock = DockStyle.Fill,
            DefaultBackgroundColor = Color.FromArgb(255, 33, 53, 73)
        };
        Controls.Add(_webView);

        Load += MainForm_Load;
        FormClosing += MainForm_FormClosing;
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        TryEnableDarkTitleBar();
    }

    private void TryEnableDarkTitleBar()
    {
        try
        {
            int val = 1;
            if (DwmSetWindowAttribute(Handle, DwmwaUseImmersiveDarkMode, ref val, sizeof(int)) != 0)
                DwmSetWindowAttribute(Handle, DwmwaUseImmersiveDarkModeBefore20H1, ref val, sizeof(int));
        }
        catch { }
    }

    private static Stream? LoadEmbeddedStream(string name)
        => Assembly.GetExecutingAssembly().GetManifestResourceStream(name);

    private static byte[] LoadEmbeddedBytes(string name)
    {
        using var s = LoadEmbeddedStream(name) ?? throw new IOException($"Ресурс не найден: {name}");
        using var ms = new MemoryStream();
        s.CopyTo(ms);
        return ms.ToArray();
    }

    private async void MainForm_Load(object? sender, EventArgs e)
    {
        try
        {
            string userDataDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "DurakWiFi",
                "WebView2");
            Directory.CreateDirectory(userDataDir);

            var env = await CoreWebView2Environment.CreateAsync(null, userDataDir);
            await _webView.EnsureCoreWebView2Async(env);

            var core = _webView.CoreWebView2;
            core.Settings.AreDefaultContextMenusEnabled = false;
            core.Settings.AreBrowserAcceleratorKeysEnabled = false;
            core.Settings.IsZoomControlEnabled = false;
            core.Settings.IsStatusBarEnabled = false;
            core.Settings.AreDevToolsEnabled = false;

            core.SetVirtualHostNameToFolderMapping(
                "durak.local",
                _webDir,
                CoreWebView2HostResourceAccessKind.Allow);

            core.AddHostObjectToScript("desktopHost", new DesktopBridge(this));
            await core.AddScriptToExecuteOnDocumentCreatedAsync(
                "window.__IS_DESKTOP = true;" +
                "try{if(!window.AndroidBridge&&window.chrome&&window.chrome.webview&&window.chrome.webview.hostObjects){" +
                "window.AndroidBridge=window.chrome.webview.hostObjects.sync.desktopHost;}}catch(e){}" +
                "window.addEventListener('keydown',function(e){if(e.key==='F11'){e.preventDefault();try{window.chrome.webview.hostObjects.sync.desktopHost.toggleFullscreen();}catch(x){}}},true);");

            core.Navigate(LauncherUrl);
        }
        catch (WebView2RuntimeNotFoundException)
        {
            var res = MessageBox.Show(
                this,
                "Для работы приложения нужен компонент Microsoft Edge WebView2 Runtime.\nОткрыть официальную страницу загрузки?",
                "Дурак Wi-Fi",
                MessageBoxButtons.YesNo,
                MessageBoxIcon.Warning);
            if (res == DialogResult.Yes)
            {
                try
                {
                    Process.Start(new ProcessStartInfo("https://go.microsoft.com/fwlink/p/?LinkId=2124703") { UseShellExecute = true });
                }
                catch { }
            }
            Close();
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"Ошибка инициализации окна: {ex.Message}", "Дурак Wi-Fi", MessageBoxButtons.OK, MessageBoxIcon.Error);
            Close();
        }
    }

    private void MainForm_FormClosing(object? sender, FormClosingEventArgs e)
    {
        StopHostInternal();
    }

    private void StopHostInternal()
    {
        _discovery.StopBeacon();
        _server?.Stop();
        _server = null;
    }

    internal string GetDeviceInfoJson()
    {
        var ipArr = new JsonArray();
        foreach (var ip in DesktopLanDiscovery.GetLocalIps()) ipArr.Add(ip);
        bool running = _server is not null && _server.IsRunning;
        var o = new JsonObject
        {
            ["ips"] = ipArr,
            ["hostRunning"] = running,
            ["hostPort"] = running ? _server!.Port : 8080,
            ["hostUrl"] = running ? $"http://127.0.0.1:{_server!.Port}/" : ""
        };
        return o.ToJsonString();
    }

    internal string StartHostJson(string hostName)
    {
        try
        {
            if (_server is not null && _server.IsRunning)
            {
                return new JsonObject
                {
                    ["ok"] = true,
                    ["port"] = _server.Port,
                    ["url"] = $"http://127.0.0.1:{_server.Port}/"
                }.ToJsonString();
            }

            _server = new DesktopServer(_gameHtmlBytes, hostName);
            int port = _server.Start(8080);
            _discovery.StartBeacon(port, _server.HostName);
            return new JsonObject
            {
                ["ok"] = true,
                ["port"] = port,
                ["url"] = $"http://127.0.0.1:{port}/"
            }.ToJsonString();
        }
        catch (Exception ex)
        {
            StopHostInternal();
            return new JsonObject
            {
                ["ok"] = false,
                ["error"] = ex.Message
            }.ToJsonString();
        }
    }

    internal void StopHost() => StopHostInternal();

    internal void ScanHosts()
    {
        Task.Run(() =>
        {
            var found = DesktopLanDiscovery.DiscoverHosts();
            string json = found.ToJsonString();
            try
            {
                BeginInvoke(() =>
                {
                    if (_webView.CoreWebView2 is not null && !IsDisposed)
                        _ = _webView.CoreWebView2.ExecuteScriptAsync($"window.onHostsFound({json})");
                });
            }
            catch { }
        });
    }

    internal void OpenGameUrl(string url)
    {
        if (string.IsNullOrEmpty(url)) return;
        if (!url.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
            !url.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) return;

        BeginInvoke(() =>
        {
            if (_webView.CoreWebView2 is not null && !IsDisposed)
                _webView.CoreWebView2.Navigate(url);
        });
    }

    internal void OpenLauncher()
    {
        BeginInvoke(() =>
        {
            if (_webView.CoreWebView2 is not null && !IsDisposed)
                _webView.CoreWebView2.Navigate(LauncherUrl);
        });
    }

    internal void CopyText(string text)
    {
        if (text is null) return;
        BeginInvoke(() =>
        {
            try { Clipboard.SetText(text); } catch { }
        });
    }

    internal void ToggleFullscreen()
    {
        BeginInvoke(() =>
        {
            if (IsDisposed) return;
            if (!_isFullscreen)
            {
                _prevWindowState = WindowState;
                _prevBounds = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
                if (WindowState == FormWindowState.Maximized)
                    WindowState = FormWindowState.Normal;
                FormBorderStyle = FormBorderStyle.None;
                WindowState = FormWindowState.Maximized;
                _isFullscreen = true;
            }
            else
            {
                FormBorderStyle = FormBorderStyle.Sizable;
                WindowState = _prevWindowState;
                if (_prevWindowState == FormWindowState.Normal && !_prevBounds.IsEmpty)
                    Bounds = _prevBounds;
                _isFullscreen = false;
            }
        });
    }

    [ComVisible(true)]
    [ClassInterface(ClassInterfaceType.AutoDual)]
    public sealed class DesktopBridge
    {
        private readonly MainForm _form;

        public DesktopBridge(MainForm form)
        {
            _form = form;
        }

        public string getDeviceInfo() => _form.GetDeviceInfoJson();
        public string startHost(string hostName) => _form.StartHostJson(hostName);
        public void stopHost() => _form.StopHost();
        public void scanHosts() => _form.ScanHosts();
        public void openGameUrl(string url) => _form.OpenGameUrl(url);
        public void openLauncher() => _form.OpenLauncher();
        public void copyText(string text) => _form.CopyText(text);
        public void toggleFullscreen() => _form.ToggleFullscreen();
    }
}
