package com.example.screenshare;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1;
    private TextView info;
    private Button toggle;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(48, 48, 48, 48);
        root.setBackgroundColor(Color.WHITE);

        TextView title = new TextView(this);
        title.setText("Screen Share");
        title.setTextSize(28);
        title.setTextColor(Color.BLACK);
        title.setGravity(Gravity.CENTER);

        info = new TextView(this);
        info.setTextSize(17);
        info.setTextColor(Color.DKGRAY);
        info.setGravity(Gravity.CENTER);
        info.setPadding(0, 40, 0, 40);

        toggle = new Button(this);
        toggle.setOnClickListener(v -> {
            if (ScreenService.running) {
                startService(new Intent(this, ScreenService.class).setAction(ScreenService.ACTION_STOP));
                toggle.postDelayed(this::refresh, 400);
            } else {
                requestCapture();
            }
        });

        root.addView(title);
        root.addView(info);
        root.addView(toggle);
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        if (ScreenService.running) {
            toggle.setText("Stop sharing");
            List<String> ips = localIps();
            StringBuilder sb = new StringBuilder("Sharing is ON.\n\nOn your laptop, open a browser and go to:\n\n");
            if (ips.isEmpty()) sb.append("(no Wi-Fi / hotspot address found)");
            for (String ip : ips) sb.append("http://").append(ip).append(":").append(ScreenService.PORT).append("\n");
            sb.append("\nLaptop and phone must be on the same Wi-Fi (or the laptop is on this phone's hotspot).");
            info.setText(sb.toString());
        } else {
            toggle.setText("Start sharing");
            info.setText("Tap the button, then allow screen capture.\nYour laptop will then show your phone screen in its browser.");
        }
    }

    private void requestCapture() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CAPTURE && res == RESULT_OK && data != null) {
            Intent i = new Intent(this, ScreenService.class);
            i.setAction(ScreenService.ACTION_START);
            i.putExtra("code", res);
            i.putExtra("data", data);
            startForegroundService(i);
            toggle.postDelayed(this::refresh, 700);
        }
    }

    private static List<String> localIps() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        out.add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }
              }
