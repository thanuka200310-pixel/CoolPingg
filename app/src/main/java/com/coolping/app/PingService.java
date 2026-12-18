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
import android.net.NetworkInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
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
    private String host = "hutch.lk";
    private String label = "Hutch";
    private long intervalMs = 30_000L;
    private boolean ultraCool = true;
    private boolean lastOk = true;
    private int consecutiveFails = 0;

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

        host = cleanHost(intent.getStringExtra(EXTRA_HOST));
        label = intent.getStringExtra(EXTRA_LABEL);
        if (label == null) label = host;
        intervalMs = Math.max(10_000L, intent.getLongExtra(EXTRA_INTERVAL_MS, 30_000L));
        ultraCool = intent.getBooleanExtra(EXTRA_ULTRA_COOL, true);

        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("Active • " + label + " (Cool Mode)"));
        startPinging();
        return START_STICKY;
    }

    private void startPinging() {
        stopPinging();
        isRunning = true;
        consecutiveFails = 0;
        lastOk = true;

        // Single lightweight thread, NO CPU wakelock acquired
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduleNext(500L);
    }

    private void scheduleNext(long delayMs) {
        if (!isRunning || scheduler == null || scheduler.isShutdown()) return;
        scheduler.schedule(this::runOnePing, delayMs, TimeUnit.MILLISECONDS);
    }

    private void runOnePing() {
        if (!isRunning) return;

        // In Ultra-Cool mode, slow down when screen is off to save battery and prevent heating
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean screenOn = pm == null || pm.isInteractive();

        if (!isNetworkAvailable()) {
            logAndNotify(false, -1, "No network");
            scheduleNext(screenOn ? intervalMs : Math.max(intervalMs, 60_000L));
            return;
        }

        long latency = tcpPing(host, 443, 3000);
        if (latency < 0) {
            // Fallback to port 53 for DNS targets or port 80
            latency = tcpPing(host, host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") ? 53 : 80, 2500);
        }

        if (latency >= 0) {
            consecutiveFails = 0;
            logAndNotify(true, latency, "Ping OK");
        } else {
            consecutiveFails++;
            logAndNotify(false, -1, "Timeout");
        }

        long nextDelay = intervalMs;
        if (ultraCool && !screenOn) {
            nextDelay = Math.max(intervalMs * 2, 60_000L);
        } else if (consecutiveFails >= 3) {
            // Exponential backoff when offline to stop draining battery
            nextDelay = Math.min(intervalMs * 2, 90_000L);
        }
        scheduleNext(nextDelay);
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

        // Update notification ONLY when connection state changes (prevents heating!)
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
