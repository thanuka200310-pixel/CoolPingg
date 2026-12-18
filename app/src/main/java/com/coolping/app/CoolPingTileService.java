package com.coolping.app;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public class CoolPingTileService extends TileService {
    private static final String PREFS = "coolping_prefs";

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTileState();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (PingService.isRunning) {
            Intent stop = new Intent(this, PingService.class);
            stop.setAction(PingService.ACTION_STOP);
            startService(stop);
            setTile(false);
        } else {
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            int tIdx = prefs.getInt("target_idx", 5);
            int iIdx = prefs.getInt("interval_idx", 0);
            boolean ultraCool = prefs.getBoolean("ultra_cool", true);

            if (tIdx < 0 || tIdx >= TargetPresets.HOSTS.length) tIdx = 5;
            if (iIdx < 0 || iIdx >= TargetPresets.INTERVAL_MS.length) iIdx = 0;

            String host = TargetPresets.HOSTS[tIdx];
            String label = TargetPresets.NAMES[tIdx];
            if (host.startsWith("custom_")) {
                String custom = prefs.getString(host, "").trim();
                host = custom.isEmpty() ? "www.google.com" : custom;
            }

            Intent start = new Intent(this, PingService.class);
            start.setAction(PingService.ACTION_START);
            start.putExtra(PingService.EXTRA_HOST, host);
            start.putExtra(PingService.EXTRA_LABEL, label);
            start.putExtra(PingService.EXTRA_INTERVAL_MS, TargetPresets.INTERVAL_MS[iIdx]);
            start.putExtra(PingService.EXTRA_ULTRA_COOL, ultraCool);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(start);
            } else {
                startService(start);
            }
            setTile(true);
        }
    }

    private void updateTileState() {
        setTile(PingService.isRunning);
    }

    private void setTile(boolean active) {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(active ? "CoolPing ON" : "CoolPing");
        tile.setIcon(Icon.createWithResource(
                this,
                android.R.drawable.ic_lock_idle_charging
        ));
        tile.updateTile();
    }
}
