package com.durakwifi.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

public class MainActivity extends Activity {
    private static final String LAUNCHER_URL = "file:///android_asset/launcher.html";

    private WebView webView;
    private DurakServer server;
    private LanDiscovery discovery;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        discovery = new LanDiscovery();
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0b3124"));

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }
        });
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");

        setContentView(webView);
        webView.loadUrl(LAUNCHER_URL);
    }

    private byte[] loadAssetBytes(String name) throws IOException {
        InputStream is = getAssets().open(name);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            is.close();
        }
    }

    @SuppressWarnings("deprecation")
    private void acquireWifiLocks() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            if (wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "durak:wifilock");
            }
            if (!wifiLock.isHeld()) wifiLock.acquire();
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("durak:mcast");
                multicastLock.setReferenceCounted(false);
            }
            if (!multicastLock.isHeld()) multicastLock.acquire();
        } catch (Exception ignored) {
        }
    }

    private void releaseWifiLocks() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {
        }
    }

    private void stopHostInternal() {
        if (discovery != null) discovery.stopBeacon();
        if (server != null) {
            server.stop();
            server = null;
        }
        releaseWifiLocks();
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }

    private class Bridge {
        @JavascriptInterface
        public String getDeviceInfo() {
            JSONObject o = new JSONObject();
            JSONArray ipArr = new JSONArray();
            List<String> ips = LanDiscovery.getLocalIps(MainActivity.this);
            for (String ip : ips) ipArr.put(ip);
            put(o, "ips", ipArr);
            boolean running = server != null && server.isRunning();
            put(o, "hostRunning", running);
            put(o, "hostPort", running ? server.getPort() : 8080);
            put(o, "hostUrl", running ? ("http://127.0.0.1:" + server.getPort() + "/") : "");
            return o.toString();
        }

        @JavascriptInterface
        public String startHost(String hostName) {
            JSONObject res = new JSONObject();
            try {
                if (server != null && server.isRunning()) {
                    put(res, "ok", true);
                    put(res, "port", server.getPort());
                    put(res, "url", "http://127.0.0.1:" + server.getPort() + "/");
                    return res.toString();
                }
                acquireWifiLocks();
                byte[] html = loadAssetBytes("game.html");
                server = new DurakServer(MainActivity.this, html, hostName);
                int port = server.start(8080);
                discovery.startBeacon(port, server.getHostName());
                put(res, "ok", true);
                put(res, "port", port);
                put(res, "url", "http://127.0.0.1:" + port + "/");
            } catch (Exception ex) {
                stopHostInternal();
                put(res, "ok", false);
                put(res, "error", ex.getMessage() != null ? ex.getMessage() : "Ошибка запуска");
            }
            return res.toString();
        }

        @JavascriptInterface
        public void stopHost() {
            stopHostInternal();
        }

        @JavascriptInterface
        public void scanHosts() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final JSONArray found = LanDiscovery.discoverHosts(MainActivity.this);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (webView != null) {
                                webView.evaluateJavascript("window.onHostsFound(" + found.toString() + ")", null);
                            }
                        }
                    });
                }
            }, "DurakScan").start();
        }

        @JavascriptInterface
        public void openGameUrl(final String url) {
            if (url == null) return;
            if (!url.startsWith("http://") && !url.startsWith("https://")) return;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (webView != null) webView.loadUrl(url);
                }
            });
        }

        @JavascriptInterface
        public void openLauncher() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (webView != null) webView.loadUrl(LAUNCHER_URL);
                }
            });
        }

        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("durak_url", text));
                            Toast.makeText(MainActivity.this, "Скопировано: " + text, Toast.LENGTH_SHORT).show();
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        String current = webView != null ? webView.getUrl() : "";
        if (current != null && !current.startsWith("file://")) {
            new AlertDialog.Builder(this)
                    .setTitle("Выйти в меню APK?")
                    .setMessage("Сервер (если запущен на этом телефоне) продолжит работать.")
                    .setPositiveButton("В меню", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            webView.loadUrl(LAUNCHER_URL);
                        }
                    })
                    .setNegativeButton("Отмена", null)
                    .show();
            return;
        }
        if (server != null && server.isRunning()) {
            new AlertDialog.Builder(this)
                    .setTitle("Закрыть приложение?")
                    .setMessage("Локальный сервер игры будет остановлен.")
                    .setPositiveButton("Выйти", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            stopHostInternal();
                            MainActivity.super.onBackPressed();
                        }
                    })
                    .setNegativeButton("Отмена", null)
                    .show();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        stopHostInternal();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
