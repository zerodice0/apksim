package dev.apksim.gmsfixture;

import com.google.android.gms.maps.CameraUpdateFactory;
import com.google.android.gms.maps.GoogleMapOptions;
import com.google.android.gms.maps.MapView;
import com.google.android.gms.maps.MapsInitializer;
import com.google.android.gms.maps.model.CameraPosition;
import com.google.android.gms.maps.model.LatLng;
import com.google.android.gms.maps.model.MarkerOptions;

/**
 * gmsfixture://maps: a MapView of the Maps SDK, whose code is a module Play services hands the app. Logs maps.init
 * (the module loaded: code=0), maps.renderer, maps.ready (a GoogleMap) and maps.loaded (its tiles drawn: needs an API
 * key that Google accepts, build.gradle.kts).
 */
final class MapsScreen extends Screen {
  private static final LatLng PLACE = new LatLng(37.4220, -122.0841);
  private MapView map;

  MapsScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    try {
      int code = MapsInitializer.initialize(activity.getApplicationContext(), MapsInitializer.Renderer.LATEST,
          renderer -> Report.line("maps.renderer", "ok " + renderer));
      Report.line("maps.init", "code=" + code);
      map = new MapView(activity,
          new GoogleMapOptions().camera(CameraPosition.fromLatLngZoom(PLACE, 12)));
      map.onCreate(null);
      activity.content(map, 420);
      map.onStart();
      map.onResume();
      map.getMapAsync(ready -> {
        ready.addMarker(new MarkerOptions().position(PLACE).title("gms-fixture"));
        ready.setOnMapLoadedCallback(() -> Report.line("maps.loaded", "ok"));
        Report.line("maps.ready", "ok type=" + ready.getMapType());
      });
      activity.button("Zoom in", () -> map.getMapAsync(ready -> ready.animateCamera(CameraUpdateFactory.zoomIn())));
    } catch (RuntimeException e) {
      Report.failure("maps.init", e);
    }
  }

  @Override
  void resumed() {
    if (map != null) map.onResume();
  }

  @Override
  void close() {
    if (map == null) return;
    map.onPause();
    map.onStop();
    map.onDestroy();
    map = null;
  }
}
