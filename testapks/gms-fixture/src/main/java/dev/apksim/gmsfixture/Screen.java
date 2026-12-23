package dev.apksim.gmsfixture;

import android.content.Intent;

/** One gmsfixture://NAME screen. MainActivity asks it for buttons and passes it the results the activity gets. */
abstract class Screen {
  final MainActivity activity;

  Screen(MainActivity activity) {
    this.activity = activity;
  }

  /** Adds the buttons and starts what needs no press. */
  abstract void open();

  void onPermissions(int requestCode, int[] grantResults) {}

  void resumed() {}

  void onResult(int requestCode, int resultCode, Intent data) {}

  void close() {}
}
