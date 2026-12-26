package com.coolping.app;

public class TargetPresets {
    public static final String[] NAMES = new String[]{
            "Google (Default)",
            "Cloudflare (1.1.1.1)",
            "Google DNS (8.8.8.8)",
            "YouTube",
            "Fast.com (Speed)",
            "Hutch",
            "Dialog",
            "Mobitel",
            "Airtel",
            "Custom URL 1",
            "Custom URL 2",
            "Custom URL 3"
    };

    // Hostnames and ports for ultra-lightweight TCP socket ping (only a few bytes, zero page download)
    public static final String[] HOSTS = new String[]{
            "www.google.com",
            "1.1.1.1",
            "8.8.8.8",
            "www.youtube.com",
            "fast.com",
            "hutch.lk",
            "www.dialog.lk",
            "www.mobitel.lk",
            "www.airtel.lk",
            "custom_1",
            "custom_2",
            "custom_3"
    };

    public static final String[] INTERVAL_LABELS = new String[]{
            "MAX (3s) - Recommended",
            "Turbo (2s) - Gaming, more battery",
            "Balanced (5s)",
            "Cool (8s)",
            "Saver (15s)"
    };

    public static final long[] INTERVAL_MS = new long[]{
            3_000L,
            2_000L,
            5_000L,
            8_000L,
            15_000L
    };
}
