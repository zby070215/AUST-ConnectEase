package org.connectease.android;

import android.app.Application;

import com.google.android.material.color.DynamicColors;

public final class ConnectEaseApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        DynamicColors.applyToActivitiesIfAvailable(this);
    }
}
