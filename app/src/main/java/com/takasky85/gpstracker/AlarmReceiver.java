package com.takasky85.gpstracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        TrackerService s = TrackerService.running();
        if (s != null) s.onAlarm();
    }
}
