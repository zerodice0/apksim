# Keep the fixture's methods whole (not inlined into their callers, arguments not folded) but let R8 optimize their
# bodies and allocate registers as in a release app: register reuse across types is what the checks need.
-keep class fixture.** { *; }
-dontobfuscate
# The vsync check: a FlutterJNI whose private nativeOnVsync stays a separate method, and the stand-in clock.
-keep class io.flutter.embedding.engine.FlutterJNI { *; }
-keep class dev.apksim.VsyncClock { *; }
# The enum-annotation check reads runtime annotations and their defaults.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
