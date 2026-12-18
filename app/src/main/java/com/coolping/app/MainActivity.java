package com.coolping.app;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final String PREFS = "coolping_prefs";

    private Button btnPower;
    private TextView tvStatusBadge;
    private TextView tvLog;
    private Spinner spinnerTarget;
    private Spinner spinnerInterval;
    private EditText etCustomUrl;
    private CheckBox cbPauseScreenOff;
    private SharedPreferences prefs;

    private final BroadcastReceiver logReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateUI();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        }

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        btnPower = findViewById(R.id.btnPower);
        tvStatusBadge = findViewById(R.id.tvStatusBadge);
        tvLog = findViewById(R.id.tvLog);
        spinnerTarget = findViewById(R.id.spinnerTarget);
        spinnerInterval = findViewById(R.id.spinnerInterval);
        etCustomUrl = findViewById(R.id.etCustomUrl);
        cbPauseScreenOff = findViewById(R.id.cbPauseScreenOff);

        ArrayAdapter<String> targetAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_dropdown_item, TargetPresets.NAMES);
        spinnerTarget.setAdapter(targetAdapter);
        spinnerTarget.setSelection(prefs.getInt("target_idx", 5)); // Default: Hutch

        ArrayAdapter<String> intervalAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_dropdown_item, TargetPresets.INTERVAL_LABELS);
        spinnerInterval.setAdapter(intervalAdapter);
        spinnerInterval.setSelection(prefs.getInt("interval_idx", 0)); // Default: Relax Mode

        cbPauseScreenOff.setChecked(prefs.getBoolean("ultra_cool", true));

        spinnerTarget.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.edit().putInt("target_idx", pos).apply();
                String h = TargetPresets.HOSTS[pos];
                if (h.startsWith("custom_")) {
                    etCustomUrl.setVisibility(View.VISIBLE);
                    etCustomUrl.setText(prefs.getString(h, ""));
                } else {
                    etCustomUrl.setVisibility(View.GONE);
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        spinnerInterval.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.edit().putInt("interval_idx", pos).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        cbPauseScreenOff.setOnCheckedChangeListener((b, checked) ->
                prefs.edit().putBoolean("ultra_cool", checked).apply());

        btnPower.setOnClickListener(v -> toggleService());
        updateUI();
    }

    private void toggleService() {
        if (PingService.isRunning) {
            Intent stop = new Intent(this, PingService.class);
            stop.setAction(PingService.ACTION_STOP);
            startService(stop);
            btnPower.postDelayed(this::updateUI, 150);
            return;
        }

        int tIdx = spinnerTarget.getSelectedItemPosition();
        int iIdx = spinnerInterval.getSelectedItemPosition();
        String host = TargetPresets.HOSTS[tIdx];
        String label = TargetPresets.NAMES[tIdx];

        if (host.startsWith("custom_")) {
            String custom = etCustomUrl.getText().toString().trim();
            if (custom.isEmpty()) custom = "www.google.com";
            prefs.edit().putString(host, custom).apply();
            host = custom;
        }

        Intent start = new Intent(this, PingService.class);
        start.setAction(PingService.ACTION_START);
        start.putExtra(PingService.EXTRA_HOST, host);
        start.putExtra(PingService.EXTRA_LABEL, label);
        start.putExtra(PingService.EXTRA_INTERVAL_MS, TargetPresets.INTERVAL_MS[iIdx]);
        start.putExtra(PingService.EXTRA_ULTRA_COOL, cbPauseScreenOff.isChecked());

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(start);
        } else {
            startService(start);
        }
        btnPower.postDelayed(this::updateUI, 200);
    }

    private void updateUI() {
        if (PingService.isRunning) {
            btnPower.setBackgroundResource(R.drawable.bg_power_on);
            btnPower.setText("STOP");
            tvStatusBadge.setText("● Pinging Active (Cool Mode)");
            tvStatusBadge.setTextColor(0xFF22C55E);
        } else {
            btnPower.setBackgroundResource(R.drawable.bg_power_off);
            btnPower.setText("START");
            tvStatusBadge.setText("● Stopped");
            tvStatusBadge.setTextColor(0xFF8B949E);
        }

        String logs = PingService.getLogsText();
        if (!logs.isEmpty()) {
            tvLog.setText(logs);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(PingService.ACTION_LOG);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(logReceiver, filter, RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(logReceiver, filter);
        }
        updateUI();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(logReceiver);
        } catch (Exception ignored) {}
    }
}
