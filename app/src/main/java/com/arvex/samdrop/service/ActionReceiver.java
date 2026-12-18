package com.arvex.samdrop.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.arvex.samdrop.util.Logs;

/** Handles the Accept / Decline / Stop actions on notifications without opening the activity. */
public final class ActionReceiver extends BroadcastReceiver {

    public static final String ACTION_ACCEPT = "com.arvex.samdrop.ACCEPT";
    public static final String ACTION_DECLINE = "com.arvex.samdrop.DECLINE";
    public static final String ACTION_STOP = "com.arvex.samdrop.STOP_SERVICE";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return;
        Engine engine = Engine.get();
        switch (action) {
            case ACTION_ACCEPT:
                engine.answerPrompt(intent.getLongExtra("id", -1), true);
                break;
            case ACTION_DECLINE:
                engine.answerPrompt(intent.getLongExtra("id", -1), false);
                break;
            case ACTION_STOP:
                engine.stop();
                context.stopService(new Intent(context, ReceiverService.class));
                break;
            default:
                Logs.i("action", "unknown action " + action);
        }
    }
}
