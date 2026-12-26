package com.example.a6000remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class ExitCompletedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        android.os.Process.killProcess(android.os.Process.myPid());
    }
}
