package food.tucomida.pos;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.webkit.WebView;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

/**
 * Native Android alarm and notification controller for TuComida POS.
 * Drives loud USAGE_ALARM looping alerts, repeating vibration, brief screen wake,
 * and lock-screen heads-up notifications with a one-tap Mute button.
 */
public class TucomidaAlerts {

    private static final int REQ_NOTIF = 9301;
    public static final int NOTIF_ALARM_ID = 2002;
    private static final int NOTIF_INFO_BASE = 2100;

    private static volatile TucomidaAlerts activeInstance;

    private final Activity activity;
    private final WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private boolean monitoringWanted = false;
    private boolean permissionRequested = false;
    private MediaPlayer alarmPlayer;
    private Vibrator vibrator;
    private int infoSeq = 0;

    public TucomidaAlerts(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
        activeInstance = this;
        OrderAlertService.ensureChannels(activity);
    }

    public boolean isMonitoringActive() {
        return OrderAlertService.running;
    }

    public void setStaffPanelActive(boolean active) {
        monitoringWanted = active;
        if (active) {
            ensureNotificationPermission();
            if (!OrderAlertService.pausedByUser) {
                startMonitoringService();
            }
        } else {
            OrderAlertService.pausedByUser = false;
            stopOrderAlarm();
            stopMonitoringService();
        }
    }

    public void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (!permissionRequested) {
            permissionRequested = true;
            ActivityCompat.requestPermissions(
                activity,
                new String[] { Manifest.permission.POST_NOTIFICATIONS },
                REQ_NOTIF
            );
        }
    }

    public boolean onPermissionResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_NOTIF) {
            return false;
        }
        if (grantResults != null && grantResults.length > 0
            && grantResults[0] == PackageManager.PERMISSION_GRANTED
            && monitoringWanted
            && !OrderAlertService.pausedByUser) {
            startMonitoringService();
        }
        return true;
    }

    private void startMonitoringService() {
        try {
            Intent intent = new Intent(activity, OrderAlertService.class);
            intent.setAction(OrderAlertService.ACTION_START);
            ContextCompat.startForegroundService(activity, intent);
        } catch (Exception ignored) {}
    }

    private void stopMonitoringService() {
        try {
            Intent intent = new Intent(activity, OrderAlertService.class);
            intent.setAction(OrderAlertService.ACTION_STOP);
            activity.startService(intent);
        } catch (Exception ignored) {}
    }

    public void startOrderAlarm(final String title, final String body) {
        mainHandler.post(() -> {
            OrderAlertService.ensureChannels(activity);
            String safeTitle = (title != null && !title.trim().isEmpty())
                ? title.trim()
                : activity.getString(R.string.notif_default_order_title);
            String safeBody = (body != null) ? body.trim() : "";

            postAlarmNotification(safeTitle, safeBody);
            startLoopingAlarmAudio();
            startRepeatingVibration();
            wakeScreenBriefly();
        });
    }

    public void stopOrderAlarm() {
        mainHandler.post(() -> {
            stopAlarmAudioAndVibration();
            try {
                NotificationManagerCompat.from(activity).cancel(NOTIF_ALARM_ID);
            } catch (Exception ignored) {}
        });
    }

    public void notifyOnce(final String title, final String body) {
        mainHandler.post(() -> {
            if (!canPostNotifications(activity)) {
                return;
            }
            OrderAlertService.ensureChannels(activity);
            String safeTitle = (title != null && !title.trim().isEmpty())
                ? title.trim()
                : activity.getString(R.string.notif_default_order_title);
            String safeBody = (body != null) ? body.trim() : "";

            PendingIntent contentPi = buildOpenAppIntent(211);
            NotificationCompat.Builder b = new NotificationCompat.Builder(activity, OrderAlertService.CHANNEL_INFO)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(safeTitle)
                .setContentText(safeBody)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(safeBody))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setContentIntent(contentPi);

            int nid = NOTIF_INFO_BASE + (infoSeq++ % 20);
            try {
                NotificationManagerCompat.from(activity).notify(nid, b.build());
            } catch (SecurityException ignored) {}
        });
    }

    public static void stopAlarmOnly(Context ctx) {
        TucomidaAlerts inst = activeInstance;
        if (inst != null) {
            inst.stopOrderAlarm();
        } else {
            try {
                NotificationManagerCompat.from(ctx).cancel(NOTIF_ALARM_ID);
            } catch (Exception ignored) {}
        }
    }

    public static void muteFromSystem(Context ctx) {
        TucomidaAlerts inst = activeInstance;
        if (inst != null) {
            inst.stopOrderAlarm();
            inst.notifyWebAlarmMuted();
        } else {
            try {
                NotificationManagerCompat.from(ctx).cancel(NOTIF_ALARM_ID);
            } catch (Exception ignored) {}
        }
    }

    private void notifyWebAlarmMuted() {
        webView.post(() -> {
            try {
                webView.evaluateJavascript("window.__tcNativeAlarmMuted&&window.__tcNativeAlarmMuted();", null);
            } catch (Exception ignored) {}
        });
    }

    private void postAlarmNotification(String title, String body) {
        if (!canPostNotifications(activity)) {
            return;
        }
        PendingIntent contentPi = buildOpenAppIntent(205);
        Intent muteIntent = new Intent(activity, OrderAlertService.class);
        muteIntent.setAction(OrderAlertService.ACTION_MUTE_ALARM);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent mutePi = PendingIntent.getService(activity, 206, muteIntent, piFlags);

        NotificationCompat.Builder b = new NotificationCompat.Builder(activity, OrderAlertService.CHANNEL_ALARM)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setContentIntent(contentPi)
            .addAction(0, activity.getString(R.string.notif_action_mute), mutePi);

        try {
            NotificationManagerCompat.from(activity).notify(NOTIF_ALARM_ID, b.build());
        } catch (SecurityException ignored) {}
    }

    private PendingIntent buildOpenAppIntent(int reqCode) {
        Intent openIntent = new Intent(activity, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(activity, reqCode, openIntent, piFlags);
    }

    private void startLoopingAlarmAudio() {
        if (alarmPlayer != null) {
            try {
                if (alarmPlayer.isPlaying()) {
                    return; // Already ringing; notification text was updated above.
                }
            } catch (Exception ignored) {}
            releaseMediaPlayer();
        }

        Uri alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (alarmUri == null) {
            alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
        }
        if (alarmUri == null) {
            alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        }
        if (alarmUri == null) {
            return;
        }

        try {
            MediaPlayer mp = new MediaPlayer();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                mp.setAudioAttributes(
                    new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                );
            }
            mp.setDataSource(activity, alarmUri);
            mp.setLooping(true);
            mp.setVolume(1.0f, 1.0f);
            mp.setOnErrorListener((player, what, extra) -> {
                releaseMediaPlayer();
                return true;
            });
            mp.prepare();
            mp.start();
            alarmPlayer = mp;
        } catch (Exception e) {
            releaseMediaPlayer();
        }
    }

    @SuppressLint("MissingPermission")
    private void startRepeatingVibration() {
        try {
            if (vibrator == null) {
                vibrator = (Vibrator) activity.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator == null || !vibrator.hasVibrator()) {
                return;
            }
            long[] pattern = new long[] { 0L, 450L, 180L, 450L, 180L, 450L };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
            } else {
                vibrator.vibrate(pattern, 0);
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void wakeScreenBriefly() {
        try {
            PowerManager pm = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                PowerManager.WakeLock screenLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "TuComidaPOS::OrderWake"
                );
                screenLock.setReferenceCounted(false);
                screenLock.acquire(8000L);
            }
        } catch (Exception ignored) {}
    }

    private void stopAlarmAudioAndVibration() {
        releaseMediaPlayer();
        try {
            if (vibrator != null) {
                vibrator.cancel();
            }
        } catch (Exception ignored) {}
    }

    private void releaseMediaPlayer() {
        if (alarmPlayer != null) {
            try {
                if (alarmPlayer.isPlaying()) {
                    alarmPlayer.stop();
                }
            } catch (Exception ignored) {}
            try {
                alarmPlayer.reset();
                alarmPlayer.release();
            } catch (Exception ignored) {}
            alarmPlayer = null;
        }
    }

    private static boolean canPostNotifications(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        }
        return NotificationManagerCompat.from(ctx).areNotificationsEnabled();
    }

    public void destroy() {
        mainHandler.removeCallbacksAndMessages(null);
        stopAlarmAudioAndVibration();
        try {
            NotificationManagerCompat.from(activity).cancel(NOTIF_ALARM_ID);
        } catch (Exception ignored) {}
        if (activeInstance == this) {
            activeInstance = null;
        }
        stopMonitoringService();
    }
}
