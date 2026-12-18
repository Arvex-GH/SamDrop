package com.arvex.samdrop;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import com.arvex.samdrop.service.Engine;

public final class App extends Application {

    public static final String CH_SERVICE = "service";
    public static final String CH_TRANSFERS = "transfers";

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            NotificationChannel service = new NotificationChannel(
                    CH_SERVICE, getString(R.string.notification_channel_service), NotificationManager.IMPORTANCE_LOW);
            service.setShowBadge(false);
            service.setDescription("Keeps the AirDrop listener running");
            nm.createNotificationChannel(service);

            NotificationChannel transfers = new NotificationChannel(
                    CH_TRANSFERS, getString(R.string.notification_channel_transfers), NotificationManager.IMPORTANCE_HIGH);
            transfers.setDescription("Incoming files and consent prompts");
            nm.createNotificationChannel(transfers);
        }
        Engine.init(this);
    }
}
