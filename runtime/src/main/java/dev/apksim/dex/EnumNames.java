package dev.apksim.dex;

import java.util.HashMap;
import java.util.Map;

/**
 * The constant names of an enum's static fields. R8 renames a constant's field and keeps the name its constructor gets
 * ({@code sput-object} into field "b" of an object made with "PHONE"), and an annotation's enum value names the field:
 * ART looks the field up, the JDK calls {@code Enum.valueOf} with it, which failed ({@code AnnotationFormatError:
 * Invalid default}). Read from the enum's {@code <clinit>}: the name each constructed object's constructor hands to
 * {@code Enum.<init>}, which is followed through the enum's and a constant body's own constructors (R8 moves the name of
 * a constant with a body into its subclass's). A name that cannot be told is left as the field's: a wrong one would read
 * as another constant.
 */
final class EnumNames {
  private static final String ENUM = "Ljava/lang/Enum;";
  /** A constant body's constructor, the enum's (and one it delegates to), then Enum's. */
  private static final int MAX_CONSTRUCTORS = 4;

  private EnumNames() {}

  /** The constant name stored in the enum's static field {@code field}, or {@code field} when it cannot be told. */
  static String of(DexFile dex, int classDefIdx, String field) {
    int code = code(dex, classDefIdx, -1);
    if (code == 0) return field;
    String name = scan(dex, dex.className(classDefIdx), code, new HashMap<>(), -1, field, 0);
    return name == null ? field : name;
  }

  /** The code of the class's direct method: {@code method} by its index, or -1 for {@code <clinit>}; 0 for none. */
  private static int code(DexFile dex, int classDefIdx, int method) {
    int data = dex.i32(dex.classDefOffset(classDefIdx) + 24);
    if (data == 0) return 0;
    DexFile.Cursor cur = dex.new Cursor(data);
    int fields = cur.uleb() + cur.uleb(), direct = cur.uleb();
    cur.uleb();
    for (int i = 0; i < fields; i++) {
      cur.uleb();
      cur.uleb();
    }
    int idx = 0;
    for (int i = 0; i < direct; i++) {
      idx += cur.uleb();
      cur.uleb();
      int code = cur.uleb();
      if (method < 0 ? code != 0 && dex.method(idx).name().equals("<clinit>") : idx == method) return code;
    }
    return 0;
  }

  /**
   * Reads a method's instructions in order, keeping the strings registers hold ({@code strings}: a constructor's
   * parameters on entry). For {@code <clinit>} ({@code self} < 0) the name of the object stored into {@code field}; for a
   * constructor, whose object is register {@code self}, the name it hands on. Null when it cannot be told.
   */
  private static String scan(DexFile dex, String enumType, int code, Map<Integer, String> strings, int self, String field,
      int depth) {
    int size = dex.i32(code + 12), at = code + 16;
    Map<Integer, String> made = new HashMap<>();  // register: the constant name its object was made with
    for (int pc = 0; pc < size; ) {
      int unit = dex.u16(at + pc * 2), op = unit & 0xff, a = unit >>> 8;
      switch (op) {
        case 0x1a, 0x1b -> {  // const-string [/jumbo]
          made.remove(a);
          strings.put(a, dex.string(op == 0x1a ? dex.u16(at + pc * 2 + 2) : dex.i32(at + pc * 2 + 2)));
        }
        case 0x01, 0x07 -> move(strings, made, a & 0xf, a >>> 4);
        case 0x02, 0x08 -> move(strings, made, a, dex.u16(at + pc * 2 + 2));
        case 0x03, 0x09 -> move(strings, made, dex.u16(at + pc * 2 + 2), dex.u16(at + pc * 2 + 4));
        case 0x04, 0x05, 0x06 -> {  // move-wide [/from16, /16]: a pair, which holds no object
          int to = op == 0x04 ? a & 0xf : op == 0x05 ? a : dex.u16(at + pc * 2 + 2);
          forget(strings, made, to, 2);
        }
        case 0x70, 0x76 -> {  // invoke-direct [/range]
          int method = dex.u16(at + pc * 2 + 2);
          DexFile.MethodRef init = dex.method(method);
          if (!init.name().equals("<init>")) break;
          int regs = dex.u16(at + pc * 2 + 4);
          int[] args = new int[op == 0x70 ? a >>> 4 : a];
          for (int i = 0; i < args.length; i++) {
            args[i] = op == 0x76 ? regs + i : i < 4 ? regs >>> 4 * i & 0xf : a & 0xf;
          }
          if (self >= 0) {
            if (args[0] == self) return given(dex, enumType, method, args, strings, depth);
          } else {
            String name = given(dex, enumType, method, args, strings, depth);
            if (name == null) made.remove(args[0]);
            else made.put(args[0], name);
          }
        }
        case 0x69 -> {  // sput-object
          DexFile.FieldRef f = dex.field(dex.u16(at + pc * 2 + 2));
          if (self < 0 && f.name().equals(field) && f.owner().equals(enumType)) return made.get(a);
        }
        default -> {
          int to = written(op, a);
          if (to >= 0) forget(strings, made, to, wide(op) ? 2 : 1);
        }
      }
      pc += width(dex, at, pc, unit);
    }
    return null;
  }

  /**
   * The name the constructor {@code method} (arguments in the registers {@code args}) gives its object: the string
   * {@code Enum.<init>} gets, followed there through the constructors of the enum and of its constants' own classes.
   */
  private static String given(DexFile dex, String enumType, int method, int[] args, Map<Integer, String> strings,
      int depth) {
    DexFile.MethodRef init = dex.method(method);
    if (init.owner().equals(ENUM)) return args.length == 3 ? strings.get(args[1]) : null;
    if (depth >= MAX_CONSTRUCTORS) return null;
    int def = dex.classDefIndex(init.ownerInternal());
    if (def < 0) return null;
    if (!init.owner().equals(enumType)
        && !enumType.equals("L" + dex.superclassOf(def) + ";")) return null;  // another class's object
    int code = code(dex, def, method);
    if (code == 0) return null;
    int self = dex.u16(code) - dex.u16(code + 2);  // the parameters are the last registers, this first
    Map<Integer, String> parameters = new HashMap<>();
    for (int i = 1; i < args.length; i++) {
      String s = strings.get(args[i]);
      if (s != null) parameters.put(self + i, s);
    }
    return scan(dex, enumType, code, parameters, self, null, depth + 1);
  }

  private static void move(Map<Integer, String> strings, Map<Integer, String> made, int to, int from) {
    String s = strings.get(from), m = made.get(from);
    if (s == null) strings.remove(to);
    else strings.put(to, s);
    if (m == null) made.remove(to);
    else made.put(to, m);
  }

  private static void forget(Map<Integer, String> strings, Map<Integer, String> made, int from, int count) {
    for (int r = from; r < from + count; r++) {
      strings.remove(r);
      made.remove(r);
    }
  }

  /**
   * The register an instruction (whose second byte is {@code a}) writes, or -1 when none; const-string and moves are read
   * where they are. check-cast keeps what its register holds.
   */
  private static int written(int op, int a) {
    if (op >= 0x0a && op <= 0x0d || op >= 0x13 && op <= 0x19 || op == 0x1c || op == 0x22 || op >= 0x2d && op <= 0x31
        || op >= 0x44 && op <= 0x4a || op >= 0x60 && op <= 0x66 || op >= 0x90 && op <= 0xaf || op >= 0xd8 && op <= 0xe2
        || op == 0xfe || op == 0xff) return a;
    if (op == 0x12 || op == 0x20 || op == 0x21 || op == 0x23 || op >= 0x52 && op <= 0x58 || op >= 0x7b && op <= 0x8f
        || op >= 0xb0 && op <= 0xd7) return a & 0xf;
    return -1;
  }

  /** Whether the register {@link #written} is a pair's first. */
  private static boolean wide(int op) {
    return op == 0x0b || op >= 0x16 && op <= 0x19 || op == 0x45 || op == 0x53 || op == 0x61
        || op == 0x7d || op == 0x7e || op == 0x80 || op == 0x81 || op == 0x83 || op == 0x86 || op == 0x88 || op == 0x89
        || op == 0x8b || op >= 0x9b && op <= 0xa5 || op >= 0xab && op <= 0xaf || op >= 0xbb && op <= 0xc5
        || op >= 0xcb && op <= 0xcf;
  }

  /** An instruction's length in 16-bit units (the DEX formats), payloads included. */
  private static int width(DexFile dex, int at, int pc, int unit) {
    int op = unit & 0xff;
    if (op == 0x00 && unit != 0) {
      int n = dex.u16(at + pc * 2 + 2);
      return switch (unit) {
        case 0x0100 -> n * 2 + 4;
        case 0x0200 -> n * 4 + 2;
        default -> (int) (((long) (dex.i32(at + pc * 2 + 4)) * n + 1) / 2) + 4;
      };
    }
    if (op == 0x18) return 5;
    if (op == 0xfa || op == 0xfb) return 4;
    if (op == 0x03 || op == 0x06 || op == 0x09 || op == 0x14 || op == 0x17 || op == 0x1b || op >= 0x24 && op <= 0x26
        || op >= 0x2a && op <= 0x2c || op >= 0x6e && op <= 0x72 || op >= 0x74 && op <= 0x78 || op == 0xfc || op == 0xfd) {
      return 3;
    }
    if (op == 0x02 || op == 0x05 || op == 0x08 || op == 0x13 || op == 0x15 || op == 0x16 || op == 0x19 || op == 0x1a
        || op == 0x1c || op == 0x1f || op == 0x20 || op == 0x22 || op == 0x23 || op == 0x29 || op >= 0x2d && op <= 0x3d
        || op >= 0x44 && op <= 0x6d || op >= 0x90 && op <= 0xaf || op >= 0xd0 && op <= 0xe2 || op == 0xfe || op == 0xff) {
      return 2;
    }
    return 1;
  }
}
