package com.arvex.samdrop.service;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import com.arvex.samdrop.util.Logs;

/** Keeps the receiver alive (and the notification visible) while the app is backgrounded. */
public final class ReceiverService extends Service {

    public static final String ACTION_START = "com.arvex.samdrop.START";
    public static final String ACTION_STOP = "com.arvex.samdrop.STOP";

    @Override
    public void onCreate() {
        super.onCreate();
        Logs.i("service", "created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        Engine engine = Engine.get();
        if (ACTION_STOP.equals(action)) {
            engine.stop();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification notification = engine.serviceNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(Engine.NOTIF_SERVICE, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(Engine.NOTIF_SERVICE, notification);
        }
        engine.start(this);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        Logs.i("service", "destroyed");
        super.onDestroy();
    }
}
