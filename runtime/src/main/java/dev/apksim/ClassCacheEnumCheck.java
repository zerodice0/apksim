package dev.apksim;

import java.nio.file.Path;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Checks that the class cache knows which enum names a translation used (scripts/check-class-cache-enum.sh): a class
 * whose annotation names another DEX file's enum (the app's own, or the app's when the class is a test APK's), one
 * process per launch. Arguments: the constant the annotation must name, whether the class must come from the cache
 * ({@code cached} or {@code translated}), the app's APK and, for a test run's pair, the test APK holding the class.
 */
final class ClassCacheEnumCheck {
  private ClassCacheEnumCheck() {}

  public static void main(String[] a) throws Exception {
    System.setProperty("apksim.quiet", "true");
    AppClasses classes = AppClasses.forHints(Path.of(a[2]), "p.app");
    if (a.length > 3) classes = AppClasses.forHints(Path.of(a[3]), classes, "p.test");
    String[] named = {null};
    new ClassReader(classes.translate("fixture/CacheColorUse$Marked")).accept(new ClassVisitor(Opcodes.ASM9) {
      @Override
      public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
        return new AnnotationVisitor(Opcodes.ASM9) {
          @Override
          public void visitEnum(String name, String type, String value) {
            named[0] = value;
          }
        };
      }
    }, 0);
    String from = classes.translated == 0 ? "cached" : "translated";
    ClassCache.flush();
    if (!a[0].equals(named[0]) || !a[1].equals(from)) {
      System.err.println("FAIL: the annotation names " + named[0] + " (" + from + "), wanted " + a[0] + " (" + a[1] + ")");
      System.exit(1);
    }
    System.exit(0);
  }
}
