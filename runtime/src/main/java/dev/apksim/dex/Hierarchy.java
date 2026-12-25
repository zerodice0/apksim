package dev.apksim.dex;

/**
 * What the translator may ask about the classes of the whole app, which one DEX file does not hold: R8 puts a class
 * and its superclass or interfaces in different files (classes4.dex and classes9.dex). {@code null} means the class is
 * not the app's (the framework, a library on the class path).
 */
@FunctionalInterface
public interface Hierarchy {
  /**
   * A class's superclass (null for none), its listed interfaces, and the access flags of the method or field
   * {@code name + descriptor} it declares itself (-1: it declares none). A method's descriptor starts with "(".
   */
  record Shape(String superclass, String[] interfaces, int access) {
    public boolean declares() {
      return access >= 0;
    }
  }

  Shape of(String internalName, String methodName, String descriptor);

  /** The constant name of an app enum's static field ({@link EnumNames}); the field's own when the app does not say. */
  default String enumName(String internalName, String field) {
    return field;
  }

  /**
   * An app's DEX files together, as the running app's translator sees them: {@code where} holds each class's file (an
   * index into {@code dexes}) and definition, the first file to define it winning. For scripts and checks.
   */
  static Hierarchy of(java.util.List<DexFile> dexes, java.util.Map<String, int[]> where) {
    return new Hierarchy() {
      @Override
      public Shape of(String cls, String name, String desc) {
        int[] at = where.get(cls);
        if (at == null) return null;
        DexFile d = dexes.get(at[0]);
        return new Shape(d.superclassOf(at[1]), d.interfacesOf(at[1]), d.memberAccess(at[1], name, desc));
      }

      @Override
      public String enumName(String cls, String field) {
        int[] at = where.get(cls);
        return at == null ? field : EnumNames.of(dexes.get(at[0]), at[1], field);
      }
    };
  }

  /** One DEX file's view: what the translator knew before the app's other files were consulted. */
  static Hierarchy of(DexFile dex) {
    return new Hierarchy() {
      @Override
      public Shape of(String cls, String name, String desc) {
        int def = dex.classDefIndex(cls);
        if (def < 0) return null;
        return new Shape(dex.superclassOf(def), dex.interfacesOf(def), dex.memberAccess(def, name, desc));
      }

      @Override
      public String enumName(String cls, String field) {
        int def = dex.classDefIndex(cls);
        return def < 0 ? field : EnumNames.of(dex, def, field);
      }
    };
  }
}
