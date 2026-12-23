package dev.apksim.manifestfixture;

import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;

public class App extends Application {
  private final int inConstructor;
  private String beforeAttach;
  private String atAttach;

  /** Apps ask about their process this early, to tell which of their processes they are. */
  public App() {
    Facts.made("App");
    ActivityManager.RunningAppProcessInfo mine = new ActivityManager.RunningAppProcessInfo();
    ActivityManager.getMyMemoryState(mine);
    inConstructor = mine.importance;
  }

  @Override
  protected void attachBaseContext(Context base) {
    for (ActivityManager.RunningAppProcessInfo p : ((ActivityManager) base.getSystemService(Context.ACTIVITY_SERVICE)).getRunningAppProcesses()) {
      if (p.pid == android.os.Process.myPid()) beforeAttach = p.importance + " " + p.processName;
    }
    super.attachBaseContext(base);
    atAttach = Application.getProcessName() + " " + getApplicationInfo().processName;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    Facts.say("process at attachBaseContext", atAttach);
    Facts.say("importance in the constructor", inConstructor);
    Facts.say("process before super.attachBaseContext", beforeAttach);
    Facts.say("applications made", Facts.count("App"));
    Facts.say("onCreate.providers", Facts.count("TwoNames") + " own, " + Facts.count("OtherProvider") + " of :other");
  }
}
