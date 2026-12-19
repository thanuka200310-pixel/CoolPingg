package com.coolping.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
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
    private String host = "www.hutch.lk";
    private String targetUrl = "https://www.hutch.lk/";
    private String label = "Hutch";
    private long intervalMs = 15_000L;
    private boolean ultraCool = true;
    private boolean lastOk = true;
    private int consecutiveFails = 0;
    private long lastRxBytes = 0L;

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

        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopPinging();
            stopSelf();
            return START_NOT_STICKY;
        }

        String rawHost = intent.getStringExtra(EXTRA_HOST);
        host = cleanHost(rawHost);
        targetUrl = buildTargetUrl(rawHost, host);
        label = intent.getStringExtra(EXTRA_LABEL);
        if (label == null) label = host;

        long requested = intent.getLongExtra(EXTRA_INTERVAL_MS, 20_000L);
        // Default Relax mode uses ~15-20s like Z Pinger (never overly slow)
        intervalMs = Math.max(5_000L, Math.min(requested, 20_000L));
        ultraCool = intent.getBooleanExtra(EXTRA_ULTRA_COOL, true);

        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("Active • " + label + " (HTTP Cool)"));
        startPinging();
        return START_STICKY;
    }

    private void startPinging() {
        stopPinging();
        isRunning = true;
        consecutiveFails = 0;
        lastOk = true;
        lastRxBytes = TrafficStats.getTotalRxBytes();

        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduleNext(300L);
    }

    private void scheduleNext(long delayMs) {
        if (!isRunning || scheduler == null || scheduler.isShutdown()) return;
        scheduler.schedule(this::runOnePing, delayMs, TimeUnit.MILLISECONDS);
    }

    private void runOnePing() {
        if (!isRunning) return;

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean screenOn = pm == null || pm.isInteractive();

        long nowRx = TrafficStats.getTotalRxBytes();
        long deltaBytes = (nowRx >= 0 && lastRxBytes >= 0) ? (nowRx - lastRxBytes) : 0L;
        lastRxBytes = nowRx;
        // Consider downloading if > 100 KB received since last ping
        boolean activeDownload = deltaBytes > 100_000L;

        if (!isNetworkAvailable()) {
            logAndNotify(false, -1, "No network");
            scheduleNext(screenOn ? intervalMs : 30_000L);
            return;
        }

        // 1. Real lightweight HTTP/HTTPS ping (same effect as Z Pinger, ~1 byte body)
        long latency = httpPing(targetUrl, 4000);
        if (latency < 0) {
            // 2. Fallback to TCP handshake (DNS servers like 1.1.1.1 / 8.8.8.8)
            int port = host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") ? 53 : 443;
            latency = tcpPing(host, port, 3000);
        }

        if (latency >= 0) {
            consecutiveFails = 0;
            String tag = activeDownload ? "Boost OK" : "Ping OK";
            logAndNotify(true, latency, tag);
        } else {
            consecutiveFails++;
            logAndNotify(false, -1, "Timeout");
        }

        long nextDelay = intervalMs;
        if (activeDownload) {
            // Keep 4G tower in max throughput scheduling during 1DM+ / YouTube
            nextDelay = Math.min(intervalMs, 10_000L);
        } else if (ultraCool && !screenOn) {
            // Only relax when screen is off AND no download is running
            nextDelay = Math.max(intervalMs, 30_000L);
        } else if (consecutiveFails >= 3) {
            nextDelay = Math.min(intervalMs * 2, 45_000L);
        }
        scheduleNext(nextDelay);
    }

    private long httpPing(String urlString, int timeoutMs) {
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
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) CoolPing/1.1");
            conn.setRequestProperty("Range", "bytes=0-0");
            conn.setRequestProperty("Connection", "close");

            int code = conn.getResponseCode();
            InputStream is = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            if (is != null) {
                is.read(); // read at most 1 byte
                is.close();
            }
            if (code >= 100 && code < 500) {
                return System.currentTimeMillis() - start;
            }
            return -1;
        } catch (Exception e) {
            return -1;
        } finally {
            if (conn != null) conn.disconnect();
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
                String msg = ok ? ("Back online • " + label) : ("Connection drop • " + label);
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
                .setContentTitle("CoolPing")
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
