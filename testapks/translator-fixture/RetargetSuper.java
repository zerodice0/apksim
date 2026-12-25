import java.nio.file.*;
import org.objectweb.asm.*;

/** build.sh: retargets the fixture's super calls (SuperCall$Impl's of SuperCall$Mid.who to SuperCall$Base.who, and the like) as R8 does. */
public class RetargetSuper {
  /**
   * An enum's fields renamed as R8 renames them, the constants' names kept; and the name of the constant with a body
   * (Shape.SECOND) moved from the enum's {@code <clinit>} into its subclass's constructor, as R8 moves it.
   */
  private static void renameEnumFields(Path dir) throws Exception {
    java.util.Map<String, java.util.Map<String, String>> enums = java.util.Map.of(
        "fixture/EnumAnnotations$Size", java.util.Map.of("SMALL", "a", "LARGE", "b"),
        "fixture/EnumAnnotations$Shape", java.util.Map.of("FIRST", "a", "SECOND", "b", "THIRD", "c"),
        // The class cache's fixture: two builds that give field "a" to different constants.
        "fixture/CacheColor", java.util.Map.of("RED", "a", "BLUE", "a", "GREEN", "b"));
    String shape = "fixture/EnumAnnotations$Shape", body = shape + "$1", named = "(Ljava/lang/String;I)V";
    for (String c : new String[] {"EnumAnnotations$Size", "EnumAnnotations$Shape", "EnumAnnotations$Shape$1",
        "EnumAnnotations$Tag", "EnumAnnotations$Marked", "CacheColor", "CacheColorUse$Marked"}) {
      Path p = dir.resolve("fixture/" + c + ".class");
      if (!Files.exists(p)) continue;
      java.util.Map<String, String> own = enums.getOrDefault("fixture/" + c, java.util.Map.of());
      ClassReader cr = new ClassReader(Files.readAllBytes(p));
      ClassWriter cw = new ClassWriter(0);
      cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
        private AnnotationVisitor renaming(AnnotationVisitor next) {
          return next == null ? null : new AnnotationVisitor(Opcodes.ASM9, next) {
            @Override
            public void visitEnum(String n, String d, String v) {
              java.util.Map<String, String> fields = enums.getOrDefault(d.substring(1, d.length() - 1), java.util.Map.of());
              super.visitEnum(n, d, fields.getOrDefault(v, v));
            }

            @Override
            public AnnotationVisitor visitArray(String n) {
              return renaming(super.visitArray(n));
            }
          };
        }

        @Override
        public AnnotationVisitor visitAnnotation(String d, boolean visible) {
          return renaming(super.visitAnnotation(d, visible));
        }

        @Override
        public FieldVisitor visitField(int acc, String n, String d, String s, Object v) {
          return super.visitField(acc, own.getOrDefault(n, n), d, s, v);
        }

        @Override
        public MethodVisitor visitMethod(int acc, String n, String d, String s, String[] e) {
          if (c.equals("EnumAnnotations$Shape$1") && n.equals("<init>")) {
            MethodVisitor init = super.visitMethod(acc, n, "(I)V", null, e);
            init.visitCode();
            init.visitVarInsn(Opcodes.ALOAD, 0);
            init.visitLdcInsn("SECOND");
            init.visitVarInsn(Opcodes.ILOAD, 1);
            init.visitMethodInsn(Opcodes.INVOKESPECIAL, shape, "<init>", named, false);
            init.visitInsn(Opcodes.RETURN);
            init.visitMaxs(3, 2);
            init.visitEnd();
            return null;
          }
          return new MethodVisitor(Opcodes.ASM9, super.visitMethod(acc, n, d, s, e)) {
            @Override
            public AnnotationVisitor visitAnnotationDefault() {
              return renaming(super.visitAnnotationDefault());
            }

            @Override
            public void visitFieldInsn(int op, String o, String f, String fd) {
              super.visitFieldInsn(op, o, enums.getOrDefault(o, java.util.Map.of()).getOrDefault(f, f), fd);
            }

            @Override
            public void visitMethodInsn(int op, String o, String mn, String md, boolean itf) {
              if (o.equals(body) && mn.equals("<init>")) {
                super.visitInsn(Opcodes.SWAP);  // the name, under the ordinal
                super.visitInsn(Opcodes.POP);
                md = "(I)V";
              }
              super.visitMethodInsn(op, o, mn, md, itf);
            }
          };
        }
      }, 0);
      Files.write(p, cw.toByteArray());
    }
  }

  /** fixture.hidden.Column's method and field made protected, after the code using them on a sibling was compiled. */
  private static void protect(Path dir) throws Exception {
    Path p = dir.resolve("fixture/hidden/Column.class");
    if (!Files.exists(p)) return;
    ClassWriter cw = new ClassWriter(0);
    new ClassReader(Files.readAllBytes(p)).accept(new ClassVisitor(Opcodes.ASM9, cw) {
      @Override
      public MethodVisitor visitMethod(int acc, String n, String d, String s, String[] e) {
        if (n.equals("read")) acc = acc & ~Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED;
        return super.visitMethod(acc, n, d, s, e);
      }

      @Override
      public FieldVisitor visitField(int acc, String n, String d, String s, Object v) {
        if (n.equals("label")) acc = acc & ~Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED;
        return super.visitField(acc, n, d, s, v);
      }
    }, 0);
    Files.write(p, cw.toByteArray());
  }

  public static void main(String[] a) throws Exception {
    protect(Path.of(a[0]));
    renameEnumFields(Path.of(a[0]));
    for (String c : new String[] {"SuperCall$Impl.class", "SuperCall2$Impl.class", "SuperCall3$Impl.class", "SuperCall4$Impl.class", "MultiImpl$Impl.class"}) {
    Path p = Path.of(a[0], "fixture", c);
    if (!Files.exists(p)) continue;
    ClassReader cr = new ClassReader(Files.readAllBytes(p));
    ClassWriter cw = new ClassWriter(0);
    cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
      @Override
      public MethodVisitor visitMethod(int acc, String n, String d, String s, String[] e) {
        return new MethodVisitor(Opcodes.ASM9, super.visitMethod(acc, n, d, s, e)) {
          @Override
          public void visitMethodInsn(int op, String o, String mn, String md, boolean itf) {
            if (op == Opcodes.INVOKESPECIAL && o.equals("fixture/SuperCall$Mid")) o = "fixture/SuperCall$Base";
            if (op == Opcodes.INVOKESPECIAL && o.equals("fixture/SuperCall2$J")) { o = "fixture/SuperCall2$Base"; itf = true; }
            if (op == Opcodes.INVOKESPECIAL && o.equals("fixture/SuperCall3$S") && mn.equals("who")) { o = "fixture/SuperCall3$K"; itf = true; }
            if (op == Opcodes.INVOKESPECIAL && o.equals("fixture/SuperCall4$C") && mn.equals("who")) o = "fixture/SuperCall4$B";
            if (op == Opcodes.INVOKESPECIAL && o.equals("fixture/MultiImpl$J")) { o = "fixture/MultiLib$Base"; itf = true; }
            super.visitMethodInsn(op, o, mn, md, itf);
          }
        };
      }
    }, 0);
    Files.write(p, cw.toByteArray());
    }
  }
}
