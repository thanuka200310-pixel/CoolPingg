package com.coolping.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.TrafficStats;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class PingService extends Service {
    public static final String ACTION_START = "com.coolping.app.START";
    public static final String ACTION_STOP = "com.coolping.app.STOP";
    public static final String ACTION_LOG = "com.coolping.app.LOG";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_LABEL = "label";
    public static final String EXTRA_INTERVAL_MS = "interval_ms";
    public static final String EXTRA_ULTRA_COOL = "ultra_cool";

    private static final String CHANNEL_ID = "coolping_channel";
    private static final int NOTIF_ID = 1001;
    private static final int MAX_LOGS = 25;

    private static final String FAST_204_GOOGLE = "https://connectivitycheck.gstatic.com/generate_204";
    private static final String FAST_204_CLOUDFLARE = "https://cp.cloudflare.com/generate_204";

    public static volatile boolean isRunning = false;
    private static final Deque<String> LOG_BUFFER = new ArrayDeque<>();

    private ScheduledExecutorService scheduler;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback networkCallback;

    private String host = "www.google.com";
    private String targetUrl = FAST_204_GOOGLE;
    private String label = "Google";
    private boolean lastOk = true;
    private long lastRxBytes = 0L;
    private int cycle = 0;

    static {
        // Force persistent HTTP/1.1 socket pool reuse
        System.setProperty("http.keepAlive", "true");
        System.setProperty("http.maxConnections", "6");
    }

    public static synchronized String getLogsText() {
        StringBuilder sb = new StringBuilder();
        for (String line : LOG_BUFFER) {
            sb.append(line).append("\n");
        }
        return sb.toString().trim();
    }

    private static synchronized void appendLog(String line) {
        LOG_BUFFER.addFirst(line);
        while (LOG_BUFFER.size() > MAX_LOGS) {
            LOG_BUFFER.removeLast();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;

        if (ACTION_STOP.equals(intent.getAction())) {
            stopPinging();
            stopSelf();
            return START_NOT_STICKY;
        }

        String rawHost = intent.getStringExtra(EXTRA_HOST);
        host = cleanHost(rawHost);
        targetUrl = buildOptimalUrl(rawHost, host);
        label = intent.getStringExtra(EXTRA_LABEL);
        if (label == null) label = host;

        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("ULTIMATE • " + label));
        startPinging();
        return START_STICKY;
    }

    private void startPinging() {
        stopPinging();
        isRunning = true;
        cycle = 0;
        lastOk = true;
        lastRxBytes = TrafficStats.getTotalRxBytes();

        acquireWakeLock();
        bindActiveNetwork();
        registerNetworkWatcher();

        // 3-thread pool: HTTP Keep-Alive + UDP DNS Uplink + Warm-up / Recovery
        scheduler = Executors.newScheduledThreadPool(3);

        // Startup 3-packet warm-up burst to immediately wake LTE RRC_CONNECTED & CA
        scheduler.execute(() -> {
            udpDnsBeacon("1.1.1.1", 1200);
            httpPersistentPing(FAST_204_GOOGLE, 2000);
            udpDnsBeacon("8.8.8.8", 1200);
        });

        scheduleNext(300L);
    }

    private void bindActiveNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    cm.bindProcessToNetwork(active);
                }
            }
        } catch (Exception ignored) {}
    }

    private void registerNetworkWatcher() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            cm.bindProcessToNetwork(network);
                        }
                    } catch (Exception ignored) {}
                    if (isRunning && scheduler != null && !scheduler.isShutdown()) {
                        scheduler.execute(() -> {
                            udpDnsBeacon("1.1.1.1", 1200);
                            httpPersistentPing(FAST_204_GOOGLE, 2000);
                        });
                    }
                }
            };
            cm.registerNetworkCallback(req, networkCallback);
        } catch (Exception ignored) {}
    }

    private void unregisterNetworkWatcher() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                if (networkCallback != null) {
                    cm.unregisterNetworkCallback(networkCallback);
                    networkCallback = null;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    cm.bindProcessToNetwork(null);
                }
            }
        } catch (Exception ignored) {}
    }

    private void scheduleNext(long delayMs) {
        if (!isRunning || scheduler == null || scheduler.isShutdown()) return;
        scheduler.schedule(this::runUltimateCycle, delayMs, TimeUnit.MILLISECONDS);
    }

    private void runUltimateCycle() {
        if (!isRunning) return;
        cycle++;
        acquireWakeLock();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean screenOn = pm == null || pm.isInteractive();

        long nowRx = TrafficStats.getTotalRxBytes();
        long deltaBytes = (nowRx >= 0 && lastRxBytes >= 0) ? (nowRx - lastRxBytes) : 0L;
        lastRxBytes = nowRx;
        boolean activeTraffic = deltaBytes > 15_000L;

        if (!isNetworkAvailable()) {
            logAndNotify(false, -1, "No network");
            scheduleNext(3_000L);
            return;
        }

        // Parallel Channel A: 28-byte real UDP DNS beacon (keeps LTE uplink grant & NAT warm)
        final String dnsIp = (cycle % 2 == 0) ? "1.1.1.1" : "8.8.8.8";
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.execute(() -> udpDnsBeacon(dnsIp, 1500));
        }

        // Parallel Channel B: alternating Cloudflare 204 keep-alive every 2nd cycle
        if (cycle % 2 == 0 && scheduler != null && !scheduler.isShutdown()) {
            scheduler.execute(() -> httpPersistentPing(FAST_204_CLOUDFLARE, 2000));
        }

        // Primary Channel: True persistent HTTP/1.1 Keep-Alive (no socket teardown!)
        long latency = httpPersistentPing(targetUrl, 2500);
        if (latency < 0) {
            latency = lowLatencyTcpPing(host, 443, 1800);
        }
        if (latency < 0) {
            latency = icmpPing(host, 2);
        }

        boolean needRecovery = false;
        if (latency >= 0) {
            String tag = activeTraffic ? "ULTIMATE" : "Active";
            logAndNotify(true, latency, tag);
            if (latency > 800) needRecovery = true;
        } else {
            logAndNotify(false, -1, "Boost Retry");
            needRecovery = true;
        }

        // Anti-DRX Timing: 2s beats 4G LTE DRX sleep timer during downloads/screen-on
        long nextDelay;
        if (needRecovery) {
            nextDelay = 1_000L;
        } else if (activeTraffic || screenOn) {
            nextDelay = 2_000L;
        } else {
            nextDelay = 8_000L;
        }
        scheduleNext(nextDelay);
    }

    private long httpPersistentPing(String urlString, int timeoutMs) {
        HttpURLConnection conn = null;
        long start = System.currentTimeMillis();
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) Chrome/124.0");
            conn.setRequestProperty("Connection", "keep-alive");
            if (!urlString.contains("generate_204")) {
                conn.setRequestProperty("Range", "bytes=0-1024");
            }

            int code = conn.getResponseCode();
            // Fully drain & close stream WITHOUT calling conn.disconnect() so socket stays pooled!
            InputStream is = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            if (is != null) {
                byte[] buf = new byte[1024];
                while (is.read(buf) != -1) {
                    // drain cleanly for keep-alive reuse
                }
                is.close();
            }
            if (code >= 100 && code < 500) {
                return System.currentTimeMillis() - start;
            }
            return -1;
        } catch (Exception e) {
            if (conn != null) conn.disconnect();
            return -1;
        }
    }

    private long udpDnsBeacon(String dnsServerIp, int timeoutMs) {
        long start = System.currentTimeMillis();
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setSoTimeout(timeoutMs);
            socket.setTrafficClass(0x10); // IPTOS_LOWDELAY

            // Valid 28-byte DNS A-record query for google.com
            byte tx = (byte) (cycle & 0xFF);
            byte[] query = new byte[]{
                    tx, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                    0x06, 'g', 'o', 'o', 'g', 'l', 'e',
                    0x03, 'c', 'o', 'm', 0x00,
                    0x00, 0x01, 0x00, 0x01
            };
            InetAddress addr = InetAddress.getByName(dnsServerIp);
            DatagramPacket out = new DatagramPacket(query, query.length, addr, 53);
            socket.send(out);

            byte[] respBuf = new byte[128];
            DatagramPacket in = new DatagramPacket(respBuf, respBuf.length);
            socket.receive(in);
            return System.currentTimeMillis() - start;
        } catch (Exception e) {
            return -1;
        } finally {
            if (socket != null) socket.close();
        }
    }

    private long lowLatencyTcpPing(String targetHost, int port, int timeoutMs) {
        long start = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.setTrafficClass(0x10); // IPTOS_LOWDELAY
            socket.connect(new InetSocketAddress(targetHost, port), timeoutMs);
            return System.currentTimeMillis() - start;
        } catch (Exception e) {
            return -1;
        }
    }

    private long icmpPing(String targetHost, int timeoutSec) {
        long start = System.currentTimeMillis();
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[]{"/system/bin/ping", "-c", "1", "-W", String.valueOf(timeoutSec), targetHost});
            return (p.waitFor() == 0) ? (System.currentTimeMillis() - start) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CoolPing::UltimateLock");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire(60 * 60 * 1000L);
            }
        } catch (Exception ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {}
    }

    private boolean isNetworkAvailable() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        NetworkInfo info = cm.getActiveNetworkInfo();
        return info != null && info.isConnected();
    }

    private void logAndNotify(boolean ok, long ms, String status) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        String line = ok ? (time + "  " + status + "   " + ms + " ms")
                         : (time + "  " + status + "   --");
        appendLog(line);

        if (ok != lastOk) {
            lastOk = ok;
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                String msg = ok ? ("ULTIMATE Online • " + label) : ("Reconnecting • " + label);
                nm.notify(NOTIF_ID, buildNotification(msg));
            }
        }

        Intent b = new Intent(ACTION_LOG);
        b.setPackage(getPackageName());
        sendBroadcast(b);
    }

    private String buildOptimalUrl(String raw, String cleanedHost) {
        if (raw != null && (raw.startsWith("http://") || raw.startsWith("https://"))) {
            return raw.trim();
        }
        if ("www.google.com".equalsIgnoreCase(cleanedHost) || "8.8.8.8".equals(cleanedHost)) {
            return FAST_204_GOOGLE;
        }
        if ("1.1.1.1".equals(cleanedHost)) {
            return FAST_204_CLOUDFLARE;
        }
        return "https://" + cleanedHost + "/";
    }

    private String cleanHost(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "www.google.com";
        String s = raw.trim();
        if (s.startsWith("http://") || s.startsWith("https://")) {
            try {
                String h = new URI(s).getHost();
                if (h != null && !h.isEmpty()) return h;
            } catch (Exception ignored) {}
        }
        if (s.contains("/")) s = s.substring(0, s.indexOf('/'));
        return s;
    }

    private void stopPinging() {
        isRunning = false;
        unregisterNetworkWatcher();
        releaseWakeLock();
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "CoolPing Service",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        return builder
                .setContentTitle("CoolPing ULTIMATE")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        stopPinging();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
