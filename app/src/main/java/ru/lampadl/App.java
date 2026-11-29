package ru.lampadl;

import android.app.Application;

public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        AppLog.warn("LampaDL", "process start, version " + Updater.currentName(this));
    }
}
