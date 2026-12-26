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
    private String host = "www.hutch.lk";
    private String targetUrl = "https://www.hutch.lk/";
    private String label = "Hutch";
    private long intervalMs = 5_000L;
    private boolean ultraCool = true;
    private boolean lastOk = true;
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

        long requested = intent.getLongExtra(EXTRA_INTERVAL_MS, 15_000L);
        intervalMs = Math.max(5_000L, Math.min(requested, 15_000L));
        ultraCool = intent.getBooleanExtra(EXTRA_ULTRA_COOL, true);

        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("Turbo Active • " + label));
        startPinging();
        return START_STICKY;
    }

    private void startPinging() {
        stopPinging();
        isRunning = true;
        lastRxBytes = TrafficStats.getTotalRxBytes();

        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduleNext(200L);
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
        boolean activeDownload = deltaBytes > 50_000L;

        if (activeDownload) {
            acquireWakeLock(pm);
        } else {
            releaseWakeLock();
        }

        if (!isNetworkAvailable()) {
            logAndNotify(false, -1, "No network");
            scheduleNext(15_000L);
            return;
        }

        long latency = httpKeepAlivePing(targetUrl, 3500);
        if (latency < 0) {
            latency = icmpPing(host, 3);
        }

        if (latency >= 0) {
            logAndNotify(true, latency, activeDownload ? "Turbo OK" : "Ping OK");
        } else {
            logAndNotify(false, -1, "Timeout");
        }

        long nextDelay;
        if (activeDownload) {
            nextDelay = 5_000L;
        } else if (ultraCool && !screenOn) {
            nextDelay = 20_000L;
        } else {
            nextDelay = intervalMs;
        }
        scheduleNext(nextDelay);
    }

    private void acquireWakeLock(PowerManager pm) {
        if (pm == null) return;
        try {
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CoolPing::TurboLock");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire(10 * 60 * 1000L);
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
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) Chrome/120.0");
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty("Range", "bytes=0-1024");

            int code = conn.getResponseCode();
            InputStream is = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            if (is != null) {
                byte[] buf = new byte[1024];
                is.read(buf);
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

    private long icmpPing(String targetHost, int timeoutSec) {
        long start = System.currentTimeMillis();
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[]{"/system/bin/ping", "-c", "1", "-W", String.valueOf(timeoutSec), targetHost});
            int code = p.waitFor();
            if (code == 0) {
                return System.currentTimeMillis() - start;
            }
            return -1;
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
