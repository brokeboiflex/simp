package com.anytech.simp.core;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** Steps a capability needs from the phone's user, shown on the main screen and as a notification. */
public final class SetupAlerts {
    public static final class Alert {
        public final String key, title, text, actionLabel;
        public final Intent action;
        public Alert(String key, String title, String text, String actionLabel, Intent action) {
            this.key = key; this.title = title; this.text = text; this.actionLabel = actionLabel; this.action = action;
        }
        boolean sameContent(Alert other) {
            return other != null && title.equals(other.title) && text.equals(other.text) && actionLabel.equals(other.actionLabel) && action.filterEquals(other.action);
        }
    }
    private static final String CHANNEL = "simp_setup";
    private static final Map<String, Alert> alerts = new LinkedHashMap<>();
    private static final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private SetupAlerts() {}

    public static void show(Context context, Alert alert) {
        synchronized (alerts) { if (alert.sameContent(alerts.put(alert.key, alert))) return; }
        post(context.getApplicationContext(), alert);
        for (Runnable listener : listeners) listener.run();
    }
    public static void clear(Context context, String key) {
        synchronized (alerts) { if (alerts.remove(key) == null) return; }
        NotificationManagerCompat.from(context).cancel(key, 0);
        for (Runnable listener : listeners) listener.run();
    }
    public static List<Alert> active() { synchronized (alerts) { return new ArrayList<>(alerts.values()); } }
    public static void addListener(Runnable listener) { listeners.add(listener); }
    public static void removeListener(Runnable listener) { listeners.remove(listener); }

    private static void post(Context context, Alert alert) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "Setup required", NotificationManager.IMPORTANCE_HIGH);
            channel.setDescription("Steps needed before a gateway feature can work, such as starting Shizuku after a reboot");
            context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
        Intent action = new Intent(alert.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent open = PendingIntent.getActivity(context, Objects.hash(alert.key), action, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(alert.title)
            .setContentText(alert.text)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(alert.text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(open)
            .addAction(0, alert.actionLabel, open)
            .setAutoCancel(false);
        if (Build.VERSION.SDK_INT < 33
                || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED) {
            try { NotificationManagerCompat.from(context).notify(alert.key, 0, builder.build()); }
            catch (SecurityException ignored) { /* Notifications denied: the main screen still shows the alert. */ }
        }
    }
}
