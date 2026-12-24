import java.nio.file.*;
import org.objectweb.asm.*;

/** build.sh: retargets the fixture's super calls (SuperCall$Impl's of SuperCall$Mid.who to SuperCall$Base.who, and the like) as R8 does. */
public class RetargetSuper {
  /** An enum's fields renamed as R8 renames them, the constants' names kept. */
  private static void renameEnumFields(Path dir) throws Exception {
    java.util.Map<String, String> fields = java.util.Map.of("SMALL", "a", "LARGE", "b");
    String type = "fixture/EnumAnnotations$Size";
    for (String c : new String[] {"EnumAnnotations$Size", "EnumAnnotations$Tag", "EnumAnnotations$Marked"}) {
      Path p = dir.resolve("fixture/" + c + ".class");
      if (!Files.exists(p)) return;
      ClassReader cr = new ClassReader(Files.readAllBytes(p));
      ClassWriter cw = new ClassWriter(0);
      cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
        private AnnotationVisitor renaming(AnnotationVisitor next) {
          return next == null ? null : new AnnotationVisitor(Opcodes.ASM9, next) {
            @Override
            public void visitEnum(String n, String d, String v) {
              super.visitEnum(n, d, fields.getOrDefault(v, v));
            }
          };
        }

        @Override
        public AnnotationVisitor visitAnnotation(String d, boolean visible) {
          return renaming(super.visitAnnotation(d, visible));
        }

        @Override
        public FieldVisitor visitField(int acc, String n, String d, String s, Object v) {
          return super.visitField(acc, c.endsWith("Size") ? fields.getOrDefault(n, n) : n, d, s, v);
        }

        @Override
        public MethodVisitor visitMethod(int acc, String n, String d, String s, String[] e) {
          return new MethodVisitor(Opcodes.ASM9, super.visitMethod(acc, n, d, s, e)) {
            @Override
            public AnnotationVisitor visitAnnotationDefault() {
              return renaming(super.visitAnnotationDefault());
            }

            @Override
            public void visitFieldInsn(int op, String o, String f, String fd) {
              super.visitFieldInsn(op, o, o.equals(type) ? fields.getOrDefault(f, f) : f, fd);
            }
          };
        }
      }, 0);
      Files.write(p, cw.toByteArray());
    }
  }

  public static void main(String[] a) throws Exception {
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
