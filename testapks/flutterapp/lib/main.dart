// The Flutter fixture apksim runs to find what Flutter apps need: a list that scrolls, a text field, an animation
// and the two ways an AndroidView is composed. Each screen is a route, reached from the home list or from a link
// (`flutterfixture://open/<route>`, FlutterActivity's deep linking). docs/internals/flutter.md.
import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';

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

/// The native view both platform-view screens show: Android's own view of this type, registered in MainActivity.
const nativeViewType = 'fixture/two-halves';

const screens = <String, String>{
  '/list': 'List',
  '/text': 'Text field',
  '/animation': 'Animation',
  '/hybrid': 'Platform view: Hybrid Composition',
  '/texture': 'Platform view: Texture Layer',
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
          '/hybrid' => const PlatformViewScreen(hybrid: true),
          '/texture' => const PlatformViewScreen(hybrid: false),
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

/// An Android view inside Flutter's tree. Hybrid Composition puts the Android view itself in the hierarchy
/// (`initExpensiveAndroidView`, a FlutterMutatorView over FlutterImageView layers); Texture Layer composition draws it
/// into a SurfaceTexture Flutter samples (`AndroidView`, falling back to a virtual display where TLHC cannot run).
class PlatformViewScreen extends StatelessWidget {
  const PlatformViewScreen({super.key, required this.hybrid});

  final bool hybrid;

  @override
  Widget build(BuildContext context) {
    final params = <String, dynamic>{'mode': hybrid ? 'hybrid' : 'texture'};
    final Widget view = hybrid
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
        : const AndroidView(
            viewType: nativeViewType,
            creationParams: <String, dynamic>{'mode': 'texture'},
            creationParamsCodec: StandardMessageCodec(),
          );
    return Scaffold(
      appBar: AppBar(title: Text(hybrid ? 'Hybrid Composition' : 'Texture Layer')),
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
