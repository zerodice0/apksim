package dev.apksim.flutterapp

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import android.view.View
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterShellArgs
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory

class MainActivity : FlutterActivity() {
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        flutterEngine.platformViewsController.registry
            .registerViewFactory("fixture/two-halves", TwoHalvesFactory())
    }

    // The profile build's manifest can ask for Skia's software rasterizer, a diagnostic only (docs/internals/flutter.md):
    // the engine reads that switch from the intent's extras, not from the manifest, so it is passed on from here.
    override fun getFlutterShellArgs(): FlutterShellArgs {
        val args = super.getFlutterShellArgs()
        val meta = packageManager.getActivityInfo(componentName, PackageManager.GET_META_DATA).metaData
        if (meta?.getBoolean("dev.apksim.flutterapp.SoftwareRendering") == true) {
            Log.i("fixture", "software rendering asked for by the manifest")
            args.add(FlutterShellArgs.ARG_ENABLE_SOFTWARE_RENDERING)
        }
        return args
    }
}

/** A native view whose top half is red and bottom half green, so a screenshot shows where it was composed. */
class TwoHalvesFactory : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        Log.i("fixture", "platform view $viewId created: $args")
        val view = object : View(context) {
            private val paint = Paint()

            override fun onDraw(canvas: Canvas) {
                paint.color = Color.RED
                canvas.drawRect(0f, 0f, width.toFloat(), height / 2f, paint)
                paint.color = Color.GREEN
                canvas.drawRect(0f, height / 2f, width.toFloat(), height.toFloat(), paint)
            }
        }
        return object : PlatformView {
            override fun getView(): View = view

            override fun dispose() {}
        }
    }
}
