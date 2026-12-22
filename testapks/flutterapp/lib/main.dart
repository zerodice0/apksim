// The Flutter fixture apksim runs to find what Flutter apps need: a list that scrolls, a text field, an animation
// and the three ways an AndroidView is composed. Each screen is a route, reached from the home list or from a link
// (`flutterfixture://open/<route>`, FlutterActivity's deep linking). docs/internals/flutter.md.
import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:webview_flutter/webview_flutter.dart';
import 'package:webview_flutter_android/webview_flutter_android.dart';

void main() {
  // One line per frame in logcat, so a run tells how far the engine got without a screenshot.
  WidgetsFlutterBinding.ensureInitialized();
  var frames = 0;
  WidgetsBinding.instance.addPersistentFrameCallback((_) {
    frames++;
    if (frames <= 3 || frames % 120 == 0) debugPrint('fixture: frame $frames');
  });
  debugPrint('fixture: main() mode=${kReleaseMode ? 'release' : kProfileMode ? 'profile' : 'debug'}');
  runApp(const FixtureApp());
}

/// The native view the platform-view screens show: Android's own view of this type, registered in MainActivity.
const nativeViewType = 'fixture/two-halves';

const screens = <String, String>{
  '/list': 'List',
  '/text': 'Text field',
  '/animation': 'Animation',
  '/hybrid': 'Platform view: Hybrid Composition',
  '/texture': 'Platform view: Texture Layer',
  '/virtual': 'Platform view: virtual display',
  '/webview': 'WebView: default composition',
  '/webview-hc': 'WebView: Hybrid Composition',
};

class FixtureApp extends StatelessWidget {
  const FixtureApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'flutterapp',
      theme: ThemeData(colorSchemeSeed: Colors.teal),
      initialRoute: '/',
      onGenerateRoute: (settings) {
        final name = Uri.parse(settings.name ?? '/').path;
        final Widget page = switch (name) {
          '/list' => const ListScreen(),
          '/text' => const TextScreen(),
          '/animation' => const AnimationScreen(),
          '/timed' => const TimedScreen(),
          '/hybrid' => const PlatformViewScreen(mode: 'hybrid'),
          '/texture' => const PlatformViewScreen(mode: 'texture'),
          '/virtual' => const PlatformViewScreen(mode: 'virtual'),
          '/webview' => const WebViewScreen(hybrid: false),
          '/webview-hc' => const WebViewScreen(hybrid: true),
          _ => const HomeScreen(),
        };
        debugPrint('fixture: route $name');
        return MaterialPageRoute(settings: settings, builder: (_) => page);
      },
    );
  }
}

class HomeScreen extends StatelessWidget {
  const HomeScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Flutter fixture')),
      body: ListView(
        children: [
          for (final entry in screens.entries)
            ListTile(
              title: Text(entry.value),
              onTap: () => Navigator.of(context).pushNamed(entry.key),
            ),
        ],
      ),
    );
  }
}

class ListScreen extends StatelessWidget {
  const ListScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('List')),
      body: ListView.builder(
        itemCount: 1000,
        itemExtent: 64,
        itemBuilder: (context, i) => ListTile(
          leading: CircleAvatar(backgroundColor: Colors.primaries[i % Colors.primaries.length], child: Text('${i % 100}')),
          title: Text('Row $i'),
          subtitle: Text('Subtitle of row $i'),
        ),
      ),
    );
  }
}

class TextScreen extends StatefulWidget {
  const TextScreen({super.key});

  @override
  State<TextScreen> createState() => _TextScreenState();
}

class _TextScreenState extends State<TextScreen> {
  final controller = TextEditingController();

  @override
  void initState() {
    super.initState();
    controller.addListener(() {
      debugPrint('fixture: text "${controller.text}"');
      setState(() {});
    });
  }

  @override
  void dispose() {
    controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Text field')),
      body: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            TextField(controller: controller, autofocus: true, decoration: const InputDecoration(labelText: 'Type here')),
            const SizedBox(height: 16),
            Text('Echo: ${controller.text}'),
          ],
        ),
      ),
    );
  }
}

class AnimationScreen extends StatefulWidget {
  const AnimationScreen({super.key});

  @override
  State<AnimationScreen> createState() => _AnimationScreenState();
}

class _AnimationScreenState extends State<AnimationScreen> with SingleTickerProviderStateMixin {
  late final AnimationController controller =
      AnimationController(vsync: this, duration: const Duration(seconds: 2))..repeat();

  @override
  void dispose() {
    controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Animation')),
      body: Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            RotationTransition(
              turns: controller,
              child: Container(width: 160, height: 160, color: Colors.deepOrange),
            ),
            const SizedBox(height: 32),
            const SizedBox(width: 240, child: LinearProgressIndicator()),
          ],
        ),
      ),
    );
  }
}

/// An animation that ends: five seconds of Dart time (the frame timestamps the engine hands the framework), then one log line
/// with how long that took by the Dart clock and by the wall clock. In a run on a display the two agree; in a test run the
/// frames' clock is the simulated one, which jumps over idle time (`flutterfixture://open/timed`; docs/internals/flutter.md
/// "Vsync clock"). Not in the home list.
class TimedScreen extends StatefulWidget {
  const TimedScreen({super.key});

  @override
  State<TimedScreen> createState() => _TimedScreenState();
}

class _TimedScreenState extends State<TimedScreen> with SingleTickerProviderStateMixin {
  final wall = Stopwatch()..start();
  Duration? firstFrame;
  // `preserve`: a test run's animation scale of 0 makes Flutter shorten an animation to nothing otherwise.
  late final AnimationController controller =
      AnimationController(vsync: this, duration: const Duration(seconds: 5), animationBehavior: AnimationBehavior.preserve);

  @override
  void initState() {
    super.initState();
    controller.addListener(() => firstFrame ??= WidgetsBinding.instance.currentFrameTimeStamp);
    controller.addStatusListener((status) {
      if (status != AnimationStatus.completed) return;
      final dartMs = (WidgetsBinding.instance.currentFrameTimeStamp - firstFrame!).inMilliseconds;
      debugPrint('fixture: timed done dart=$dartMs ms wall=${wall.elapsedMilliseconds} ms');
    });
    controller.forward();
  }

  @override
  void dispose() {
    controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Timed animation')),
      body: Center(
        child: SizedBox(
          width: 240,
          child: AnimatedBuilder(animation: controller, builder: (context, _) => LinearProgressIndicator(value: controller.value)),
        ),
      ),
    );
  }
}

/// The page the WebView screens load: a red block 300 CSS pixels high, with a text field and a button, over a green
/// block that makes it scroll. The field and the button tell the app through the `Fixture` channel.
const webViewPage = '''
<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
  body { margin: 0; }
  #red { position: relative; height: 300px; background: #ff0000; }
  #green { height: 2000px; background: #00ff00; }
  input, button { position: absolute; box-sizing: border-box; left: 50px; width: 140px; height: 50px; }
  input { top: 40px; }
  button { top: 140px; }
</style>
</head>
<body>
<div id="red">
  <input id="field" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false">
  <button onclick="Fixture.postMessage('click')">Send</button>
</div>
<div id="green"></div>
<script>
  document.getElementById('field').addEventListener('input', (e) => Fixture.postMessage('input=' + e.target.value));
</script>
</body>
</html>
''';

/// webview_flutter's WebView, composed as the plugin does by default (Texture Layer Hybrid Composition: the Android
/// WebView is drawn into a texture Flutter samples) or with Hybrid Composition (the WebView itself in the window).
class WebViewScreen extends StatefulWidget {
  const WebViewScreen({super.key, required this.hybrid});

  final bool hybrid;

  @override
  State<WebViewScreen> createState() => _WebViewScreenState();
}

class _WebViewScreenState extends State<WebViewScreen> {
  late final WebViewController controller = WebViewController()
    ..setJavaScriptMode(JavaScriptMode.unrestricted)
    ..addJavaScriptChannel('Fixture', onMessageReceived: (m) => debugPrint('fixture: webview message ${m.message}'))
    ..setNavigationDelegate(NavigationDelegate(onPageFinished: (url) async {
      debugPrint('fixture: webview finished');
      debugPrint('fixture: webview result ${await controller.runJavaScriptReturningResult('6*7')}');
    }))
    ..loadHtmlString(webViewPage);

  @override
  Widget build(BuildContext context) {
    final view = widget.hybrid
        ? WebViewWidget.fromPlatformCreationParams(
            params: AndroidWebViewWidgetCreationParams(
              controller: controller.platform,
              displayWithHybridComposition: true,
            ),
          )
        : WebViewWidget(controller: controller);
    return Scaffold(
      appBar: AppBar(title: Text(screens[widget.hybrid ? '/webview-hc' : '/webview']!)),
      body: Column(
        children: [
          const Padding(padding: EdgeInsets.all(8), child: Text('Flutter above the web view')),
          SizedBox(height: 450, child: view),
          const Padding(padding: EdgeInsets.all(8), child: Text('Flutter below the web view')),
        ],
      ),
    );
  }
}

/// An Android view inside Flutter's tree. Hybrid Composition puts the Android view itself in the hierarchy
/// (`initExpensiveAndroidView`, a FlutterMutatorView over FlutterImageView layers); Texture Layer composition draws it
/// into a texture Flutter samples (`AndroidView`). `virtual` is the same AndroidView around a view that holds a
/// SurfaceView, which Texture Layer composition cannot draw: Flutter falls back to a virtual display for it.
class PlatformViewScreen extends StatelessWidget {
  const PlatformViewScreen({super.key, required this.mode});

  final String mode;

  @override
  Widget build(BuildContext context) {
    final params = <String, dynamic>{'mode': mode};
    final Widget view = mode == 'hybrid'
        ? PlatformViewLink(
            viewType: nativeViewType,
            surfaceFactory: (context, controller) => AndroidViewSurface(
              controller: controller as AndroidViewController,
              gestureRecognizers: const <Factory<OneSequenceGestureRecognizer>>{},
              hitTestBehavior: PlatformViewHitTestBehavior.opaque,
            ),
            onCreatePlatformView: (params0) => PlatformViewsService.initExpensiveAndroidView(
              id: params0.id,
              viewType: nativeViewType,
              layoutDirection: TextDirection.ltr,
              creationParams: params,
              creationParamsCodec: const StandardMessageCodec(),
              onFocus: () => params0.onFocusChanged(true),
            )
              ..addOnPlatformViewCreatedListener(params0.onPlatformViewCreated)
              ..create(),
          )
        : AndroidView(
            viewType: nativeViewType,
            creationParams: params,
            creationParamsCodec: const StandardMessageCodec(),
          );
    return Scaffold(
      appBar: AppBar(title: Text(screens['/$mode']!)),
      body: Column(
        children: [
          const Padding(padding: EdgeInsets.all(8), child: Text('Flutter above the native view')),
          SizedBox(height: 300, child: view),
          const Padding(padding: EdgeInsets.all(8), child: Text('Flutter below the native view')),
        ],
      ),
    );
  }
}
