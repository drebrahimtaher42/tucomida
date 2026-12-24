package food.tucomida.pos;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;

/**
 * Keeps TuComida POS alive while the tablet screen is turned off so incoming
 * Firebase Realtime Database order alerts arrive immediately on both Owner
 * and Cashier panels.
 */
public class OrderAlertService extends Service {

    public static final String ACTION_START = "food.tucomida.pos.action.START_MONITOR";
    public static final String ACTION_STOP = "food.tucomida.pos.action.STOP_MONITOR";
    public static final String ACTION_PAUSE_BY_USER = "food.tucomida.pos.action.PAUSE_MONITOR";
    public static final String ACTION_MUTE_ALARM = "food.tucomida.pos.action.MUTE_ALARM";

    public static final String CHANNEL_MONITOR = "tc_pos_monitor";
    public static final String CHANNEL_ALARM = "tc_pos_order_alarm";
    public static final String CHANNEL_INFO = "tc_pos_order_info";

    public static final int NOTIF_MONITOR_ID = 2001;

    public static volatile boolean running = false;
    public static volatile boolean pausedByUser = false;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }

        if (nm.getNotificationChannel(CHANNEL_MONITOR) == null) {
            NotificationChannel chMonitor = new NotificationChannel(
                CHANNEL_MONITOR,
                ctx.getString(R.string.notif_channel_monitor),
                NotificationManager.IMPORTANCE_LOW
            );
            chMonitor.setSound(null, null);
            chMonitor.enableVibration(false);
            chMonitor.setShowBadge(false);
            chMonitor.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            nm.createNotificationChannel(chMonitor);
        }

        if (nm.getNotificationChannel(CHANNEL_ALARM) == null) {
            NotificationChannel chAlarm = new NotificationChannel(
                CHANNEL_ALARM,
                ctx.getString(R.string.notif_channel_alarm),
                NotificationManager.IMPORTANCE_HIGH
            );
            // TucomidaAlerts plays looping USAGE_ALARM audio directly via MediaPlayer.
            chAlarm.setSound(null, null);
            chAlarm.enableVibration(true);
            chAlarm.setShowBadge(true);
            chAlarm.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(chAlarm);
        }

        if (nm.getNotificationChannel(CHANNEL_INFO) == null) {
            NotificationChannel chInfo = new NotificationChannel(
                CHANNEL_INFO,
                ctx.getString(R.string.notif_channel_info),
                NotificationManager.IMPORTANCE_HIGH
            );
            chInfo.enableVibration(true);
            chInfo.setShowBadge(true);
            chInfo.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(chInfo);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannels(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureChannels(this);
        String action = (intent != null && intent.getAction() != null)
            ? intent.getAction()
            : ACTION_START;

        if (ACTION_MUTE_ALARM.equals(action)) {
            TucomidaAlerts.muteFromSystem(this);
            if (!running) {
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        if (ACTION_PAUSE_BY_USER.equals(action)) {
            pausedByUser = true;
            TucomidaAlerts.muteFromSystem(this);
            releaseLocks();
            running = false;
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_STOP.equals(action)) {
            TucomidaAlerts.stopAlarmOnly(this);
            releaseLocks();
            running = false;
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        // ACTION_START
        Notification notification = buildMonitorNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIF_MONITOR_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                );
            } else {
                startForeground(NOTIF_MONITOR_ID, notification);
            }
        } catch (Exception e) {
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }

        acquireLocks();
        running = true;
        pausedByUser = false;
        return START_STICKY;
    }

    private Notification buildMonitorNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentPi = PendingIntent.getActivity(this, 201, openIntent, piFlags);

        Intent pauseIntent = new Intent(this, OrderAlertService.class);
        pauseIntent.setAction(ACTION_PAUSE_BY_USER);
        PendingIntent pausePi = PendingIntent.getService(this, 202, pauseIntent, piFlags);

        return new NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notif_monitor_title))
            .setContentText(getString(R.string.notif_monitor_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPi)
            .addAction(0, getString(R.string.notif_action_pause), pausePi)
            .build();
    }

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TuComidaPOS::OrderMonitor");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Exception ignored) {}

        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    int mode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "TuComidaPOS::OrderWifi");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {}
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {}
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        running = false;
        TucomidaAlerts.stopAlarmOnly(this);
        releaseLocks();
        stopForegroundCompat();
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        TucomidaAlerts.stopAlarmOnly(this);
        releaseLocks();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
