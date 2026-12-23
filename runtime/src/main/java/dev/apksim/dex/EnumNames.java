package dev.apksim.dex;

import java.util.HashMap;
import java.util.Map;

/**
 * The constant names of an enum's static fields. R8 renames a constant's field and keeps the name its constructor gets
 * ({@code sput-object} into field "b" of an object made with "PHONE"), and an annotation's enum value names the field:
 * ART looks the field up, the JDK calls {@code Enum.valueOf} with it, which failed ({@code AnnotationFormatError:
 * Invalid default}). Read from the enum's {@code <clinit>}: the string each constructed object is given first.
 */
final class EnumNames {
  private EnumNames() {}

  /** The constant name stored in the enum's static field {@code field}, or {@code field} when it cannot be told. */
  static String of(DexFile dex, int classDefIdx, String field) {
    int data = dex.i32(dex.classDefOffset(classDefIdx) + 24);
    if (data == 0) return field;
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
      if (code != 0 && dex.method(idx).name().equals("<clinit>")) return scan(dex, code, dex.className(classDefIdx), field);
    }
    return field;
  }

  private static String scan(DexFile dex, int code, String owner, String field) {
    int size = dex.i32(code + 12), at = code + 16;
    Map<Integer, String> strings = new HashMap<>();  // register: the string it holds
    Map<Integer, String> made = new HashMap<>();  // register: the constant name its object was made with
    for (int pc = 0; pc < size; ) {
      int unit = dex.u16(at + pc * 2), op = unit & 0xff, a = unit >>> 8;
      switch (op) {
        case 0x1a -> strings.put(a, dex.string(dex.u16(at + pc * 2 + 2)));
        case 0x1b -> strings.put(a, dex.string(dex.i32(at + pc * 2 + 2)));
        case 0x07 -> move(strings, made, a & 0xf, a >>> 4);
        case 0x08 -> move(strings, made, a, dex.u16(at + pc * 2 + 2));
        case 0x70, 0x76 -> {  // invoke-direct [/range]: an <init> whose first argument is the name
          if (dex.method(dex.u16(at + pc * 2 + 2)).name().equals("<init>")) {
            int regs = dex.u16(at + pc * 2 + 4);
            int self = op == 0x70 ? regs & 0xf : regs, name = op == 0x70 ? regs >>> 4 & 0xf : regs + 1;
            int count = op == 0x70 ? a >>> 4 : a;
            if (count >= 2 && strings.containsKey(name)) made.put(self, strings.get(name));
          }
        }
        case 0x69 -> {  // sput-object
          DexFile.FieldRef f = dex.field(dex.u16(at + pc * 2 + 2));
          if (f.name().equals(field) && f.owner().equals(owner)) return made.getOrDefault(a, field);
        }
        default -> {
          // Other instructions may overwrite a tracked register only with what no sput of an enum's constant reads.
        }
      }
      pc += width(dex, at, pc, unit);
    }
    return field;
  }

  private static void move(Map<Integer, String> strings, Map<Integer, String> made, int to, int from) {
    String s = strings.get(from), m = made.get(from);
    if (s == null) strings.remove(to);
    else strings.put(to, s);
    if (m == null) made.remove(to);
    else made.put(to, m);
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
