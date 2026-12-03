package com.starry.link.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try { LinkService.start(c, null, null); } catch (Exception ignored) {}
    }
}
