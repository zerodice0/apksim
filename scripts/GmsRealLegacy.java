import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.TypeKind;
import java.lang.classfile.constantpool.MethodRefEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * scripts/gms-real-setup.py's copy of the org.apache.http.legacy classes: {@code java GmsRealLegacy.java ANDROID_ALL OUT
 * COMMENT PREFIX...}. They were compiled against Android's core library, whose calls OpenJDK has no method for:
 * System.arraycopy of two arrays of one primitive type (every request the Play Store sent this way failed with
 * NoSuchMethodError) becomes the public arraycopy, and ConnectException(String, Throwable) the String one with initCause.
 */
public class GmsRealLegacy {
  private static final ClassDesc SYSTEM = ClassDesc.of("java.lang.System");
  private static final ClassDesc CONNECT = ClassDesc.of("java.net.ConnectException");
  private static final MethodTypeDesc ARRAYCOPY = MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;ILjava/lang/Object;II)V");
  private static final MethodTypeDesc WITH_CAUSE = MethodTypeDesc.ofDescriptor("(Ljava/lang/String;Ljava/lang/Throwable;)V");
  private static final MethodTypeDesc MESSAGE = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String);
  private static final MethodTypeDesc INIT_CAUSE =
      MethodTypeDesc.of(ConstantDescs.CD_Throwable, ConstantDescs.CD_Throwable);

  private static final CodeTransform CALLS = (code, element) -> {
    if (element instanceof InvokeInstruction call) {
      ClassDesc owner = call.owner().asSymbol();
      String name = call.name().stringValue();
      if (owner.equals(SYSTEM) && name.equals("arraycopy")) {
        code.invokestatic(SYSTEM, "arraycopy", ARRAYCOPY);
        return;
      }
      if (owner.equals(CONNECT) && name.equals("<init>") && call.typeSymbol().equals(WITH_CAUSE)) {
        int cause = code.allocateLocal(TypeKind.REFERENCE);
        code.astore(cause)
            .invokespecial(CONNECT, "<init>", MESSAGE)
            .dup()  // the new object, under the one initCause returns
            .aload(cause)
            .invokevirtual(CONNECT, "initCause", INIT_CAUSE)
            .pop();
        return;
      }
    }
    code.with(element);
  };

  /** Whether a call of the class is one CALLS rewrites; the others are copied as they are. */
  private static boolean needs(ClassModel parsed) {
    for (PoolEntry entry : parsed.constantPool()) {
      if (!(entry instanceof MethodRefEntry method)) continue;
      String owner = method.owner().asInternalName();
      String name = method.name().stringValue();
      if (owner.equals("java/lang/System") && name.equals("arraycopy")
          && !method.typeSymbol().equals(ARRAYCOPY)) return true;
      if (owner.equals("java/net/ConnectException") && name.equals("<init>")
          && method.typeSymbol().equals(WITH_CAUSE)) return true;
    }
    return false;
  }

  public static void main(String[] args) throws IOException {
    // The stack maps of a rewritten class are computed again, which asks for its classes' superclasses.
    ClassFile classFile = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(ClassHierarchyResolver.ofClassLoading(
        new URLClassLoader(new URL[] {Path.of(args[0]).toUri().toURL()}))));
    ClassTransform classes = ClassTransform.transformingMethods(MethodTransform.transformingCode(CALLS));
    try (ZipInputStream in = new ZipInputStream(Files.newInputStream(Path.of(args[0])));
        ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(Path.of(args[1])))) {
      out.setComment(args[2]);
      for (ZipEntry entry; (entry = in.getNextEntry()) != null;) {
        String name = entry.getName();
        boolean wanted = false;
        for (int i = 3; i < args.length; i++) wanted |= name.startsWith(args[i]);
        if (!wanted || entry.isDirectory()) continue;
        byte[] bytes = in.readAllBytes();
        if (name.endsWith(".class")) {
          ClassModel parsed = classFile.parse(bytes);
          if (needs(parsed)) bytes = classFile.transformClass(parsed, classes);
        }
        out.putNextEntry(new ZipEntry(name));
        out.write(bytes);
      }
    }
  }
}
