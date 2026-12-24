package wyre.messenger;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Alarm fired when an incoming call rang for the whole timeout without an answer or cancel. */
public class CallTimeoutReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !CallNotificationManager.ACTION_CALL_TIMEOUT.equals(intent.getAction())) return;
        String callId = intent.getStringExtra("callId");
        Log.i("WyrePush", "call ring timeout alarm");
        CallNotificationManager.handleTimeout(context, callId);
    }
}
