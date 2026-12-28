package ph.opendtv.server;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import ph.opendtv.ServerActivity;
import ph.opendtv.tv.TunerHub;

/** Keeps the USB tuner and local HTTP server alive without a video-player activity. */
public final class HeadlessServerService extends Service implements TunerHub.Owner {
    private static final String TAG = "OpenDTV-Server";
    private static final int NOTIFICATION_ID = 41;
    private static final String CHANNEL_ID = "opendtv_server";
    private HttpTvServer httpServer;
    private TunerHub tunerHub;

    public static void start(Context context) {
        Intent intent = new Intent(context, HeadlessServerService.class);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
        else context.startService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        tunerHub = TunerHub.get(this);
        tunerHub.acquire(this);
        httpServer = new HttpTvServer(this, tunerHub);
        httpServer.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (httpServer != null) httpServer.close();
        if (tunerHub != null) {
            tunerHub.detachSink(this);
            tunerHub.release(this);
            tunerHub.shutdown();
        }
        super.onDestroy();
    }

    @Override
    public void onPreempted() {
        Log.w(TAG, "USB tuner was taken by another owner");
        if (httpServer != null) httpServer.onTunerPreempted();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "OpenDTV Server",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Keeps the local TV tuner server running");
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, ServerActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pending = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return builder.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("OpenDTV Server is running")
                .setContentText("HTTP tuner service on port 8787")
                .setContentIntent(pending)
                .setOngoing(true)
                .build();
    }
}
