package com.coolping.app;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.*;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.InputStream;
import java.net.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;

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
    private static final String[] DNS = {"1.1.1.1", "8.8.8.8"};
    // Tiny DNS query: A record for google.com
    private static final byte[] QUERY = {0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            6, 'g', 'o', 'o', 'g', 'l', 'e', 3, 'c', 'o', 'm', 0, 0, 1, 0, 1};

    public static volatile boolean isRunning = false;
    private static final Deque<String> LOGS = new ArrayDeque<>();

    private ScheduledExecutorService scheduler;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback callback;

    private String targetUrl, host, label;
    private long intervalMs = 5000L;
    private boolean ultraCool;
    private volatile long beatMs = -1;
    private volatile int beatFails = 0;
    private int dnsIndex = 0;
    private long lastRx = 0;
    private long meterRx = 0, meterAt = 0;
    private volatile boolean busy = false;
    private boolean lastOk = true;

    public static synchronized String getLogsText() {
        StringBuilder sb = new StringBuilder();
        for (String s : LOGS) sb.append(s).append('\n');
        return sb.toString().trim();
    }

    private static synchronized void addLog(String s) {
        LOGS.addFirst(s);
        while (LOGS.size() > 25) LOGS.removeLast();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) intent = fromPrefs();
        if (ACTION_STOP.equals(intent.getAction())) {
            stopPinging();
            stopSelf();
            return START_NOT_STICKY;
        }
        String raw = intent.getStringExtra(EXTRA_HOST);
        if (raw == null || raw.trim().isEmpty()) raw = "www.google.com";
        raw = raw.trim();
        targetUrl = raw.startsWith("http") ? raw : "https://" + raw;
        host = Uri.parse(targetUrl).getHost();
        if (host == null) host = "www.google.com";
        if (host.equals("www.google.com") || host.equals("www.youtube.com")) {
            targetUrl = "https://" + host + "/generate_204";
        }
        label = intent.getStringExtra(EXTRA_LABEL);
        if (label == null) label = host;
        intervalMs = Math.max(2000L, Math.min(intent.getLongExtra(EXTRA_INTERVAL_MS, 5000L), 15000L));
        ultraCool = intent.getBooleanExtra(EXTRA_ULTRA_COOL, false);

        createChannel();
        startForeground(NOTIF_ID, notification("Extreme • " + label));
        startPinging();
        return START_STICKY;
    }

    private Intent fromPrefs() {
        SharedPreferences p = getSharedPreferences("coolping_prefs", MODE_PRIVATE);
        int t = p.getInt("target_idx", 5), i = p.getInt("interval_idx", 0);
        if (t < 0 || t >= TargetPresets.HOSTS.length) t = 5;
        if (i < 0 || i >= TargetPresets.INTERVAL_MS.length) i = 0;
        String h = TargetPresets.HOSTS[t];
        if (h.startsWith("custom_")) h = p.getString(h, "");
        return new Intent(ACTION_START)
                .putExtra(EXTRA_HOST, h)
                .putExtra(EXTRA_LABEL, TargetPresets.NAMES[t])
                .putExtra(EXTRA_INTERVAL_MS, TargetPresets.INTERVAL_MS[i])
                .putExtra(EXTRA_ULTRA_COOL, p.getBoolean("ultra_cool", true));
    }

    private void startPinging() {
        stopPinging();
        isRunning = true;
        lastOk = true;
        beatFails = 0;
        lastRx = TrafficStats.getTotalRxBytes();
        meterRx = lastRx;
        meterAt = System.nanoTime();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CoolPing::MaxLock");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(30 * 60 * 1000L);

        scheduler = Executors.newScheduledThreadPool(3);
        scheduler.execute(this::beat);
        scheduler.execute(this::web);

        try {
            callback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    ScheduledExecutorService s = scheduler;
                    if (s != null && !s.isShutdown()) s.execute(() -> httpPing());
                }
            };
            connectivity().registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback);
        } catch (Exception ignored) {}
    }

    // Fast lane: tiny UDP packet every 0.5s keeps the 4G radio awake
    private void beat() {
        long delay = 500;
        try {
            wakeLock.acquire(30 * 60 * 1000L); // renews the timeout
            long rx = TrafficStats.getTotalRxBytes();
            busy = rx - lastRx > 15000;
            lastRx = rx;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (!online()) {
                beatMs = -1;
                delay = 4000;
            } else { // never pause, even while downloading
                beatMs = udpPing(DNS[dnsIndex]);
                if (beatMs < 0) {
                    beatFails++;
                    dnsIndex = 1 - dnsIndex;
                    delay = beatFails > 5 ? 8000 : 500;
                } else {
                    beatFails = 0;
                }
            }
            if (ultraCool && !pm.isInteractive() && !busy) delay = Math.max(delay, 5000);
        } catch (Exception ignored) {}
        again(this::beat, delay);
    }

    // Second lane: HTTPS keep-alive to the selected target, plus status and log
    private void web() {
        long delay = intervalMs;
        try {
            long rx = TrafficStats.getTotalRxBytes();
            long now = System.nanoTime();
            // bytes * 8000 / nanoseconds = Mbps
            String speed = String.format(Locale.US, "%.1f Mbps",
                    Math.max(0, rx - meterRx) * 8000.0 / Math.max(1, now - meterAt));
            meterRx = rx;
            meterAt = now;
            String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            boolean ok = false;
            if (!online()) {
                addLog(time + "  No network");
            } else {
                long ms = httpPing();
                if (ms < 0) ms = tcpPing();
                ok = ms >= 0 || beatMs >= 0;
                addLog(time + "  " + speed + " | Beat " + show(beatMs) + " | Web " + show(ms));
            }
            if (ok != lastOk) {
                lastOk = ok;
                ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).notify(
                        NOTIF_ID, notification((ok ? "Extreme • " : "Reconnecting • ") + label));
            }
            sendBroadcast(new Intent(ACTION_LOG).setPackage(getPackageName()));
        } catch (Exception ignored) {}
        again(this::web, delay);
    }

    private void again(Runnable r, long delay) {
        ScheduledExecutorService s = scheduler;
        if (!isRunning || s == null) return;
        try {
            s.schedule(r, delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {}
    }

    private String show(long ms) {
        return ms < 0 ? "--" : ms + " ms";
    }

    private long udpPing(String server) {
        try (DatagramSocket s = new DatagramSocket()) {
            s.setSoTimeout(1500);
            s.connect(InetAddress.getByName(server), 53);
            long start = System.nanoTime();
            s.send(new DatagramPacket(QUERY, QUERY.length));
            s.receive(new DatagramPacket(new byte[512], 512));
            return (System.nanoTime() - start) / 1_000_000;
        } catch (Exception e) {
            return -1;
        }
    }

    private long httpPing() {
        HttpURLConnection c = null;
        long start = System.nanoTime();
        try {
            c = (HttpURLConnection) new URL(targetUrl).openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(3000);
            c.setReadTimeout(3000);
            c.setUseCaches(false);
            int code = c.getResponseCode();
            long ms = (System.nanoTime() - start) / 1_000_000;
            // Close without disconnect() so the connection is reused
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) in.close();
            return code < 500 ? ms : -1;
        } catch (Exception e) {
            if (c != null) c.disconnect();
            return -1;
        }
    }

    private long tcpPing() {
        long start = System.nanoTime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, 443), 2000);
            return (System.nanoTime() - start) / 1_000_000;
        } catch (Exception e) {
            return -1;
        }
    }

    private ConnectivityManager connectivity() {
        return (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    private boolean online() {
        NetworkInfo n = connectivity().getActiveNetworkInfo();
        return n != null && n.isConnected();
    }

    private void stopPinging() {
        isRunning = false;
        if (callback != null) {
            try { connectivity().unregisterNetworkCallback(callback); } catch (Exception ignored) {}
            callback = null;
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "CoolPing Service", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
    }

    private Notification notification(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("CoolPing MAX")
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
