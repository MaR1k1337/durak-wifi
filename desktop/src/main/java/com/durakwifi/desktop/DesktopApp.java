package com.durakwifi.desktop;

import org.json.JSONObject;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.List;

public class DesktopApp extends JFrame {
    private static final Color BG_DARK = new Color(33, 53, 73);
    private static final Color PANEL_BG = new Color(45, 72, 99);
    private static final Color ACCENT_GOLD = new Color(243, 196, 82);
    private static final Color ACCENT_GREEN = new Color(39, 174, 96);
    private static final Color ACCENT_RED = new Color(224, 62, 62);
    private static final Color TEXT_LIGHT = new Color(244, 247, 250);
    private static final Color TEXT_MUTED = new Color(188, 206, 224);

    private final byte[] gameHtmlBytes;
    private final DesktopLanDiscovery discovery = new DesktopLanDiscovery();
    private DesktopServer server;

    private JTextField hostNameField;
    private JButton startBtn;
    private JButton openOwnBtn;
    private JButton copyUrlBtn;
    private JButton stopBtn;
    private JLabel statusLabel;
    private JLabel ipLabel;

    private JButton scanBtn;
    private JPanel hostsPanel;
    private JTextField manualIpField;
    private String currentShareUrl = "";

    public DesktopApp() throws IOException {
        super("Дурак Wi-Fi — Desktop");
        this.gameHtmlBytes = loadResourceBytes("/game.html");
        buildUi();
    }

    private static byte[] loadResourceBytes(String path) throws IOException {
        try (InputStream is = DesktopApp.class.getResourceAsStream(path)) {
            if (is == null) throw new IOException("Ресурс не найден: " + path);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(32768);
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) >= 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    private void buildUi() {
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        setSize(460, 620);
        setMinimumSize(new Dimension(420, 560));
        setLocationRelativeTo(null);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                stopServer();
                dispose();
                System.exit(0);
            }
        });

        JPanel root = new JPanel();
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setBackground(BG_DARK);
        root.setBorder(new EmptyBorder(18, 18, 18, 18));

        JLabel title = new JLabel("♠ Дурак Wi-Fi ♥");
        title.setFont(new Font("Segoe UI", Font.BOLD, 24));
        title.setForeground(TEXT_LIGHT);
        title.setAlignmentX(Component.CENTER_ALIGNMENT);
        root.add(title);

        JLabel subtitle = new JLabel("ПК ↔ Android · Игра 1 на 1 в локальной сети");
        subtitle.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        subtitle.setForeground(TEXT_MUTED);
        subtitle.setAlignmentX(Component.CENTER_ALIGNMENT);
        root.add(subtitle);
        root.add(Box.createVerticalStrut(14));

        // Панель 1: Хост
        JPanel hostPanel = makeCardPanel("1. Создать игру на этом ПК (Хост)");
        hostNameField = makeInput("ПК Игрок");
        hostPanel.add(hostNameField);
        hostPanel.add(Box.createVerticalStrut(8));

        startBtn = makeButton("Запустить сервер и открыть игру", ACCENT_GOLD, new Color(25, 32, 38));
        startBtn.addActionListener(e -> startServerAndOpen());
        hostPanel.add(startBtn);

        JPanel runningRow = new JPanel(new GridLayout(1, 3, 8, 0));
        runningRow.setOpaque(false);
        runningRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        openOwnBtn = makeButton("Открыть стол", ACCENT_GOLD, new Color(25, 32, 38));
        openOwnBtn.addActionListener(e -> openUrl("http://127.0.0.1:" + (server != null ? server.getPort() : 8080) + "/"));
        copyUrlBtn = makeButton("Копировать IP", new Color(70, 102, 134), TEXT_LIGHT);
        copyUrlBtn.addActionListener(e -> copyShareUrl());
        stopBtn = makeButton("Стоп", ACCENT_RED, Color.WHITE);
        stopBtn.addActionListener(e -> stopServer());
        runningRow.add(openOwnBtn);
        runningRow.add(copyUrlBtn);
        runningRow.add(stopBtn);
        openOwnBtn.setEnabled(false);
        copyUrlBtn.setEnabled(false);
        stopBtn.setEnabled(false);
        hostPanel.add(Box.createVerticalStrut(8));
        hostPanel.add(runningRow);

        statusLabel = new JLabel("Сервер остановлен");
        statusLabel.setForeground(TEXT_MUTED);
        statusLabel.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        statusLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        hostPanel.add(Box.createVerticalStrut(8));
        hostPanel.add(statusLabel);

        ipLabel = new JLabel(" ");
        ipLabel.setForeground(new Color(172, 236, 200));
        ipLabel.setFont(new Font("Consolas", Font.BOLD, 13));
        ipLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        hostPanel.add(ipLabel);

        root.add(hostPanel);
        root.add(Box.createVerticalStrut(12));

        // Панель 2: Поиск в сети Wi-Fi
        JPanel joinPanel = makeCardPanel("2. Подключиться к Android / ПК в Wi-Fi");
        scanBtn = makeButton("Найти игру в сети Wi-Fi", ACCENT_GREEN, Color.WHITE);
        scanBtn.addActionListener(e -> scanLan());
        joinPanel.add(scanBtn);
        joinPanel.add(Box.createVerticalStrut(8));

        hostsPanel = new JPanel();
        hostsPanel.setLayout(new BoxLayout(hostsPanel, BoxLayout.Y_AXIS));
        hostsPanel.setOpaque(false);
        hostsPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel emptyHint = new JLabel("Нажмите «Найти игру», когда друг запустит сервер.");
        emptyHint.setForeground(TEXT_MUTED);
        emptyHint.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        hostsPanel.add(emptyHint);

        JScrollPane scroll = new JScrollPane(hostsPanel);
        scroll.setOpaque(false);
        scroll.getViewport().setOpaque(false);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.setPreferredSize(new Dimension(380, 105));
        scroll.setMaximumSize(new Dimension(Integer.MAX_VALUE, 120));
        scroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        joinPanel.add(scroll);
        joinPanel.add(Box.createVerticalStrut(8));

        JPanel manualRow = new JPanel(new BorderLayout(8, 0));
        manualRow.setOpaque(false);
        manualRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        manualRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        manualIpField = makeInput("192.168.1.42:8080");
        JButton connectBtn = makeButton("Войти", new Color(70, 102, 134), TEXT_LIGHT);
        connectBtn.setPreferredSize(new Dimension(92, 36));
        connectBtn.addActionListener(e -> connectManual());
        manualRow.add(manualIpField, BorderLayout.CENTER);
        manualRow.add(connectBtn, BorderLayout.EAST);
        joinPanel.add(manualRow);

        root.add(joinPanel);

        setContentPane(root);
    }

    private JPanel makeCardPanel(String heading) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBackground(PANEL_BG);
        p.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(255, 255, 255, 36), 1, true),
                new EmptyBorder(12, 14, 12, 14)
        ));
        p.setAlignmentX(Component.CENTER_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 260));

        JLabel lbl = new JLabel(heading);
        lbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        lbl.setForeground(TEXT_MUTED);
        lbl.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.add(lbl);
        p.add(Box.createVerticalStrut(8));
        return p;
    }

    private JTextField makeInput(String text) {
        JTextField tf = new JTextField(text);
        tf.setFont(new Font("Segoe UI", Font.PLAIN, 14));
        tf.setBackground(new Color(28, 46, 65));
        tf.setForeground(TEXT_LIGHT);
        tf.setCaretColor(TEXT_LIGHT);
        tf.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(255, 255, 255, 50), 1),
                new EmptyBorder(6, 10, 6, 10)
        ));
        tf.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        tf.setAlignmentX(Component.LEFT_ALIGNMENT);
        return tf;
    }

    private JButton makeButton(String text, Color bg, Color fg) {
        JButton b = new JButton(text);
        b.setFont(new Font("Segoe UI", Font.BOLD, 13));
        b.setBackground(bg);
        b.setForeground(fg);
        b.setFocusPainted(false);
        b.setBorder(new EmptyBorder(8, 12, 8, 12));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        b.setAlignmentX(Component.LEFT_ALIGNMENT);
        return b;
    }

    private void startServerAndOpen() {
        try {
            if (server == null || !server.isRunning()) {
                String name = hostNameField.getText().trim();
                server = new DesktopServer(gameHtmlBytes, name.isEmpty() ? "ПК Хост" : name);
                int port = server.start(8080);
                discovery.startBeacon(port, server.getHostName());

                List<String> ips = DesktopLanDiscovery.getLocalIps();
                currentShareUrl = ips.isEmpty()
                        ? ("http://127.0.0.1:" + port)
                        : ("http://" + ips.get(0) + ":" + port);

                statusLabel.setText("Сервер запущен (порт " + port + "). Сообщите другу адрес:");
                ipLabel.setText(currentShareUrl);
                startBtn.setEnabled(false);
                openOwnBtn.setEnabled(true);
                copyUrlBtn.setEnabled(true);
                stopBtn.setEnabled(true);
            }
            openUrl("http://127.0.0.1:" + server.getPort() + "/");
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Ошибка запуска сервера: " + ex.getMessage(),
                    "Ошибка", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void stopServer() {
        discovery.stopBeacon();
        if (server != null) {
            server.stop();
            server = null;
        }
        currentShareUrl = "";
        if (statusLabel != null) {
            statusLabel.setText("Сервер остановлен");
            ipLabel.setText(" ");
            startBtn.setEnabled(true);
            openOwnBtn.setEnabled(false);
            copyUrlBtn.setEnabled(false);
            stopBtn.setEnabled(false);
        }
    }

    private void copyShareUrl() {
        if (currentShareUrl.isEmpty()) return;
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(currentShareUrl), null);
        statusLabel.setText("Скопировано в буфер: " + currentShareUrl);
    }

    private void scanLan() {
        scanBtn.setEnabled(false);
        scanBtn.setText("Поиск в Wi-Fi…");
        hostsPanel.removeAll();
        JLabel wait = new JLabel("Сканируем локальную сеть (2–3 сек)…");
        wait.setForeground(TEXT_MUTED);
        hostsPanel.add(wait);
        hostsPanel.revalidate();
        hostsPanel.repaint();

        new Thread(() -> {
            List<JSONObject> hosts = DesktopLanDiscovery.discoverHosts();
            SwingUtilities.invokeLater(() -> {
                scanBtn.setEnabled(true);
                scanBtn.setText("Найти игру в сети Wi-Fi");
                hostsPanel.removeAll();
                if (hosts.isEmpty()) {
                    JLabel none = new JLabel("Игры не найдены. Запустите сервер на другом устройстве.");
                    none.setForeground(TEXT_MUTED);
                    hostsPanel.add(none);
                } else {
                    for (JSONObject h : hosts) {
                        String url = h.optString("url");
                        String name = h.optString("name", "Дурак Wi-Fi");
                        int rooms = h.optInt("rooms", 0);
                        String info = name + " (" + h.optString("ip") + ":" + h.optInt("port") + ")"
                                + (rooms > 0 ? " · комнат: " + rooms : "");

                        JPanel row = new JPanel(new BorderLayout(8, 0));
                        row.setOpaque(false);
                        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
                        JLabel lbl = new JLabel(info);
                        lbl.setForeground(TEXT_LIGHT);
                        lbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
                        JButton join = makeButton("Войти", ACCENT_GOLD, new Color(25, 32, 38));
                        join.setPreferredSize(new Dimension(78, 30));
                        join.addActionListener(ev -> openUrl(url));
                        row.add(lbl, BorderLayout.CENTER);
                        row.add(join, BorderLayout.EAST);
                        hostsPanel.add(row);
                        hostsPanel.add(Box.createVerticalStrut(6));
                    }
                }
                hostsPanel.revalidate();
                hostsPanel.repaint();
            });
        }, "DurakDesktopScan").start();
    }

    private void connectManual() {
        String val = manualIpField.getText().trim();
        if (val.isEmpty()) return;
        if (!val.startsWith("http://") && !val.startsWith("https://")) val = "http://" + val;
        if (!val.substring(7).contains(":")) val = val + ":8080";
        if (!val.endsWith("/")) val = val + "/";
        openUrl(val);
    }

    private void openUrl(String url) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(url));
            } else {
                JOptionPane.showMessageDialog(this, "Откройте в браузере: " + url);
            }
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Не удалось открыть браузер. Откройте вручную:\n" + url);
        }
    }

    public static void main(String[] args) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        SwingUtilities.invokeLater(() -> {
            try {
                new DesktopApp().setVisible(true);
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(null, "Ошибка запуска: " + ex.getMessage(),
                        "Дурак Wi-Fi", JOptionPane.ERROR_MESSAGE);
            }
        });
    }
}
