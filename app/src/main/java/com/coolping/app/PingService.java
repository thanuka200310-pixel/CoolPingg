package com.coolping.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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
import java.net.HttpURLConnection;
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

    public static volatile boolean isRunning = false;
    private static final Deque<String> LOG_BUFFER = new ArrayDeque<>();

    private ScheduledExecutorService scheduler;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback networkCallback;

    private String host = "www.google.com";
    private String targetUrl = "https://www.google.com/";
    private String label = "Google";
    private long baseIntervalMs = 5_000L;
    private boolean ultraCool = false;
    private boolean lastOk = true;
    private long lastRxBytes = 0L;
    private int pingCount = 0;
    private int failCount = 0;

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
        if (intent == null) intent = intentFromPrefs();

        if (ACTION_STOP.equals(intent.getAction())) {
            stopPinging();
            stopSelf();
            return START_NOT_STICKY;
        }

        String rawHost = intent.getStringExtra(EXTRA_HOST);
        host = cleanHost(rawHost);
        targetUrl = buildTargetUrl(rawHost, host);
        label = intent.getStringExtra(EXTRA_LABEL);
        if (label == null) label = host;

        long requested = intent.getLongExtra(EXTRA_INTERVAL_MS, 5_000L);
        baseIntervalMs = Math.max(2_000L, Math.min(requested, 15_000L));
        ultraCool = intent.getBooleanExtra(EXTRA_ULTRA_COOL, false);

        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("MAX Power • " + label));
        startPinging();
        return START_STICKY;
    }

    private Intent intentFromPrefs() {
        SharedPreferences prefs = getSharedPreferences("coolping_prefs", MODE_PRIVATE);
        int t = prefs.getInt("target_idx", 5);
        int i = prefs.getInt("interval_idx", 0);
        if (t < 0 || t >= TargetPresets.HOSTS.length) t = 5;
        if (i < 0 || i >= TargetPresets.INTERVAL_MS.length) i = 0;
        String h = TargetPresets.HOSTS[t];
        if (h.startsWith("custom_")) h = prefs.getString(h, "");
        return new Intent(ACTION_START)
                .putExtra(EXTRA_HOST, h)
                .putExtra(EXTRA_LABEL, TargetPresets.NAMES[t])
                .putExtra(EXTRA_INTERVAL_MS, TargetPresets.INTERVAL_MS[i])
                .putExtra(EXTRA_ULTRA_COOL, prefs.getBoolean("ultra_cool", true));
    }

    private void startPinging() {
        stopPinging();
        isRunning = true;
        pingCount = 0;
        lastOk = true;
        failCount = 0;
        lastRxBytes = TrafficStats.getTotalRxBytes();

        acquireWakeLock();
        registerNetworkWatcher();

        // 2-thread pool for parallel HTTP + DNS/ICMP dual-channel keep-alive
        scheduler = Executors.newScheduledThreadPool(2);
        scheduleNext(100L);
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
                    if (isRunning && scheduler != null && !scheduler.isShutdown()) {
                        scheduler.execute(() -> httpKeepAlivePing(targetUrl, 2500));
                    }
                }
            };
            cm.registerNetworkCallback(req, networkCallback);
        } catch (Exception ignored) {}
    }

    private void unregisterNetworkWatcher() {
        try {
            if (networkCallback != null) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
                networkCallback = null;
            }
        } catch (Exception ignored) {}
    }

    private void scheduleNext(long delayMs) {
        if (!isRunning || scheduler == null || scheduler.isShutdown()) return;
        scheduler.schedule(this::safeDualPing, delayMs, TimeUnit.MILLISECONDS);
    }

    // An unexpected error must not silently end the ping loop
    private void safeDualPing() {
        try {
            runDualPing();
        } catch (Exception e) {
            scheduleNext(baseIntervalMs);
        }
    }

    private void runDualPing() {
        if (!isRunning) return;
        pingCount++;

        // Keep wakelock alive safely
        acquireWakeLock();

        long nowRx = TrafficStats.getTotalRxBytes();
        long deltaBytes = (nowRx >= 0 && lastRxBytes >= 0) ? (nowRx - lastRxBytes) : 0L;
        lastRxBytes = nowRx;
        boolean heavyTraffic = deltaBytes > 30_000L;

        if (!isNetworkAvailable()) {
            logAndNotify(false, -1, "No network");
            scheduleNext(5_000L);
            return;
        }

        // Channel 2 (parallel): fast DNS/ICMP beacon to 1.1.1.1 or 8.8.8.8
        final String dnsTarget = (pingCount % 2 == 0) ? "1.1.1.1" : "8.8.8.8";
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.execute(() -> {
                long tcp = tcpPing(dnsTarget, 53, 1800);
                if (tcp < 0) icmpPing(dnsTarget, 2);
            });
        }

        // Channel 1 (primary): real HTTP Keep-Alive to selected target
        long latency = httpKeepAlivePing(targetUrl, 3000);
        if (latency < 0) {
            latency = icmpPing(host, 2);
        }
        if (latency < 0) {
            latency = tcpPing(host, 443, 2000);
        }

        boolean burstNeeded = false;
        if (latency >= 0) {
            String tag = heavyTraffic ? "MAX OK" : "Ping OK";
            logAndNotify(true, latency, tag);
            if (latency > 1200) burstNeeded = true;
        } else {
            logAndNotify(false, -1, "Retry");
            burstNeeded = true;
        }

        failCount = (latency >= 0) ? 0 : failCount + 1;

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean screenOff = pm != null && !pm.isInteractive();

        long nextDelay;
        if (burstNeeded && failCount <= 3) {
            nextDelay = 1_500L; // Quick re-check to wake a stalled route
        } else if (failCount > 3) {
            nextDelay = 8_000L; // Signal is really down: back off to avoid heating
        } else if (ultraCool && screenOff && !heavyTraffic) {
            nextDelay = Math.max(baseIntervalMs, 8_000L);
        } else {
            nextDelay = baseIntervalMs;
        }
        scheduleNext(nextDelay);
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CoolPing::MaxLock");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire(30 * 60 * 1000L);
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

    private long httpKeepAlivePing(String urlString, int timeoutMs) {
        long start = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlString).openConnection();
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) Chrome/124.0");

            int code = conn.getResponseCode();
            long ms = System.currentTimeMillis() - start;
            // Close the stream but do NOT disconnect(), so the socket is reused next time
            InputStream is = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            if (is != null) is.close();
            return (code < 500) ? ms : -1;
        } catch (Exception e) {
            if (conn != null) conn.disconnect();
            return -1;
        }
    }

    private long tcpPing(String targetHost, int port, int timeoutMs) {
        long start = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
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
                String msg = ok ? ("MAX Online • " + label) : ("Reconnecting • " + label);
                nm.notify(NOTIF_ID, buildNotification(msg));
            }
        }

        Intent b = new Intent(ACTION_LOG);
        b.setPackage(getPackageName());
        sendBroadcast(b);
    }

    private String buildTargetUrl(String raw, String cleanedHost) {
        if (raw != null && (raw.startsWith("http://") || raw.startsWith("https://"))) {
            return raw.trim();
        }
        if (cleanedHost.equals("www.google.com") || cleanedHost.equals("www.youtube.com")) {
            return "https://" + cleanedHost + "/generate_204";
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
                .setContentTitle("CoolPing MAX")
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
