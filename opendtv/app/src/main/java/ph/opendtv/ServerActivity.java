package ph.opendtv;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;

import ph.opendtv.server.HeadlessServerService;
import ph.opendtv.tv.TunerHub;

/** Small local setup screen; day-to-day channel control is provided by the LAN web page. */
public final class ServerActivity extends Activity {
    private TextView status;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        HeadlessServerService.start(this);
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private void buildUi() {
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("OpenDTV Server");
        title.setTextSize(26);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(status);

        Button allowUsb = new Button(this);
        allowUsb.setText("Connect tuner / grant USB access");
        allowUsb.setAllCaps(false);
        allowUsb.setOnClickListener(v -> requestUsbAccess());
        root.addView(allowUsb);

        Button openWeb = new Button(this);
        openWeb.setText("Open server dashboard");
        openWeb.setAllCaps(false);
        openWeb.setOnClickListener(v -> {
            String ip = localIpv4();
            if (ip != null) {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("http://" + ip + ":8787/")));
            }
        });
        root.addView(openWeb);

        Button stop = new Button(this);
        stop.setText("Stop server");
        stop.setAllCaps(false);
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, HeadlessServerService.class));
            refreshStatus();
        });
        root.addView(stop);

        CheckBox autostart = new CheckBox(this);
        autostart.setText("Start server automatically after boot");
        autostart.setChecked(getSharedPreferences("opendtv_setup", MODE_PRIVATE).getBoolean("autostart", true));
        autostart.setOnCheckedChangeListener((button, checked) ->
                getSharedPreferences("opendtv_setup", MODE_PRIVATE).edit().putBoolean("autostart", checked).apply());
        root.addView(autostart);

        setContentView(root);
    }

    private void requestUsbAccess() {
        status.setText("Waiting for the Android USB permission prompt...");
        new Thread(() -> {
            TunerHub hub = TunerHub.get(this);
            boolean allowed = hub.ensurePermission(120_000);
            runOnUiThread(() -> {
                if (allowed) {
                    HeadlessServerService.start(this);
                    status.setText("USB access granted. " + dashboardAddress());
                } else {
                    status.setText(hub.lastMessage());
                }
            });
        }, "OpenDtvUsbPermission").start();
    }

    private void refreshStatus() {
        status.setText("HTTP server: " + dashboardAddress()
                + "\nUSB tuner: " + (TunerHub.get(this).isTunerPresent() ? "connected" : "not found")
                + "\nOpen the dashboard from any device on your home network.");
    }

    private String dashboardAddress() {
        String ip = localIpv4();
        return ip == null ? "network address unavailable" : "http://" + ip + ":8787/";
    }

    private static String localIpv4() {
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp() || network.isLoopback()) continue;
                for (java.net.InetAddress address : Collections.list(network.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) return address.getHostAddress();
                }
            }
        } catch (SocketException e) {
            return null;
        }
        return null;
    }
}
