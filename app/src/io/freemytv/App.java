package io.freemytv;

import android.app.ActivityManager;
import android.app.Application;
import android.os.Process;

import java.util.List;

/** Gives Prefs a context in every process. */
public class App extends Application {
    @Override public void onCreate() {
        super.onCreate();
        Prefs.init(this);
        if (isHomeProcess()) Prefs.endSession();   // a home screen that starts again starts locked
    }

    /** Whether this process is the home screen's (:home): the PIN session belongs to it. */
    private boolean isHomeProcess() {
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> procs = am == null ? null : am.getRunningAppProcesses();
        if (procs != null) for (ActivityManager.RunningAppProcessInfo p : procs) {
            if (p.pid == Process.myPid()) return p.processName.endsWith(":home");
        }
        return false;
    }
}
