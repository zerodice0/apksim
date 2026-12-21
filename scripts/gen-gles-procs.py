#!/usr/bin/env python3
"""Generates native/gles_procs.c: a wrapper for every GLES 2/3 function of the NDK's headers, from the library
native/egl_angle.c loads (ANGLE on the Mac, Mesa on Linux), for ELF code (gles_lookup, bionic_lookup) and for
eglGetProcAddress (gles_ext_proc), and for Java's downcalls (gles_host_proc). The file is checked in and needs no NDK to
build.

Reads GLES2/gl2.h, GLES2/gl2ext.h and GLES3/gl3.h, gl31.h, gl32.h of the newest NDK ($ANDROID_NDK_HOME, else the newest under
$ANDROID_HOME/ndk or ~/Library/Android/sdk/ndk) and scripts/native-census.tsv: gles_lookup answers the names the census
lists for libGLESv2 or libGLESv3 (GLES 1's alone stay out), gles_ext_proc every function of gl2ext.h.

Two callers reach a wrapper, with calling conventions that differ on an Apple arm64 Mac:
- w_NAME has the function's plain C signature: the host ABI, what Java's FFM downcalls use (gles_host_proc) and what
  Linux's ELF code uses (its ABIs match the compiler's).
- e_NAME, only where the two differ and only under __APPLE__ on arm64, has the signature Android's AAPCS64 gives the call and
  calls w_NAME. gles_lookup and gles_ext_proc (ELF code) answer it, so the lock and the special cases live in w_ alone.

Usage: scripts/gen-gles-procs.py
"""
import re, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
HEADERS = ["GLES2/gl2.h", "GLES3/gl3.h", "GLES3/gl31.h", "GLES3/gl32.h", "GLES2/gl2ext.h"]
OUT = ROOT / "native/gles_procs.c"

# The GL types the headers use, as C declarations of their own: the file builds without an NDK. Function pointers
# (GLDEBUGPROC and the like) and the opaque ones are pointers.
TYPES = {
    "GLenum": "unsigned int", "GLboolean": "unsigned char", "GLbitfield": "unsigned int", "GLbyte": "signed char",
    "GLshort": "short", "GLint": "int", "GLsizei": "int", "GLubyte": "unsigned char", "GLushort": "unsigned short",
    "GLuint": "unsigned int", "GLfloat": "float", "GLclampf": "float", "GLdouble": "double", "GLchar": "char",
    "GLintptr": "long", "GLsizeiptr": "long", "GLint64": "int64_t", "GLuint64": "uint64_t", "GLint64EXT": "int64_t",
    "GLuint64EXT": "uint64_t", "GLsync": "void *", "GLeglImageOES": "void *", "GLeglClientBufferEXT": "void *",
    "GLDEBUGPROC": "void *", "GLDEBUGPROCKHR": "void *", "GLVULKANPROCNV": "void *",
}
KEYWORDS = {"const", "void", "unsigned", "signed", "int", "char", "short", "long", "float", "double", "struct"}


def ndk_include():
    sys.path.insert(0, str(ROOT / "scripts"))
    import importlib.util
    spec = importlib.util.spec_from_file_location("gen_ndk_returns", ROOT / "scripts/gen-ndk-returns.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    home = module.ndk()
    return home, next(home.glob("toolchains/llvm/prebuilt/*/sysroot/usr/include"))


def prototypes(include):
    """name -> (return type, [parameter types]), in the order of the headers."""
    found = {}
    for header in HEADERS:
        text = re.sub(r"/\*.*?\*/", "", (include / header).read_text(), flags=re.S)
        for m in re.finditer(r"GL_APICALL\s+([^;{}#]*?)\s*GL_APIENTRY\s+(\w+)\s*\(([^;{}#]*?)\)\s*;", text):
            ret, name, args = (re.sub(r"\s+", " ", g).strip() for g in m.groups())
            params = []
            if args != "void":
                for a in args.split(","):
                    a = a.strip()
                    array = re.fullmatch(r"(.*?)(\w+)\s*\[\s*\d*\s*\]", a)
                    if array:
                        params.append(array[1].strip() + " *")
                    else:
                        named = re.fullmatch(r"(.*?[\s*])(\w+)", a)
                        if not named:
                            sys.exit(f"{header}: {name}: cannot read parameter {a!r}")
                        params.append(re.sub(r"\s*\*", " *", named[1]).replace("* *", "**").strip())
            if name in found and found[name] != (ret, params):
                sys.exit(f"{name} is declared twice, differently")
            found.setdefault(name, (ret, params))
    return found


def used_types(protos):
    used = set()
    for ret, params in protos.values():
        for t in [ret, *params]:
            used |= {w for w in re.findall(r"[A-Za-z_]\w*", t) if w not in KEYWORDS}
    unknown = used - set(TYPES)
    if unknown:
        sys.exit(f"types without a C declaration: {sorted(unknown)}")
    return used


def census_names():
    """The names the census lists for libGLESv2 or libGLESv3."""
    names = set()
    for line in (ROOT / "scripts/native-census.tsv").read_text().splitlines():
        if line.startswith("#") or line.startswith("symbol\t"):
            continue
        symbol, library = line.split("\t")[:2]
        if set(library.split(",")) & {"GLESv2", "GLESv3"}:
            names.add(symbol)
    return names


SIZES = {"char": 1, "signed char": 1, "unsigned char": 1, "short": 2, "unsigned short": 2, "int": 4, "unsigned int": 4,
         "float": 4, "long": 8, "int64_t": 8, "uint64_t": 8, "double": 8, "void *": 8}
CHANGED = []  # the wrappers that have an e_ adapter


def aapcs_signature(params):
    """(signature, prologue) of the e_ adapter, as Apple's arm64 compiler must declare a function that ELF code calls with
    AAPCS64, or None when the plain signature already matches.

    ELF code calls the wrappers with AAPCS64. It differs from Apple's convention in two ways that reach these functions:
    a caller need not extend a register argument narrower than 32 bits (Apple's callee assumes it did), and every stack
    argument takes its own 8-byte slot (Apple packs them at their natural size). So a narrow register argument is declared
    as a 32-bit one and cut back, and a stack argument narrower than 8 bytes as a 64-bit one (a float's bits are in the
    slot's low half) and narrowed in the prologue. glibc's arm64 and x86-64 follow the same convention as the caller:
    nothing to do there."""
    ints = floats = 0
    sig, prologue, changed = [], [], False
    for i, p in enumerate(params):
        if "*" in p:
            ctype, size, flt = "void *", 8, False
        else:
            base = next(w for w in p.replace("const ", "").split() if w in TYPES)
            ctype = TYPES[base]
            size, flt = SIZES[ctype], ctype in ("float", "double")
        if flt:
            floats += 1
            stack = floats > 8
        else:
            ints += 1
            stack = ints > 8
        signed = "unsigned" not in ctype and ctype not in ("void *", "uint64_t") and "*" not in p
        if stack and size < 8:
            wide = "uint64_t" if flt or not signed else "int64_t"
            sig.append(f"{wide} x{i}")
            if flt:
                prologue.append(f"{ctype} a{i};\n  memcpy(&a{i}, &x{i}, sizeof a{i});\n")
            else:
                prologue.append(f"{ctype} a{i} = ({ctype})x{i};\n")
            changed = True
        elif not stack and not flt and size < 4:
            sig.append(f"{'int' if signed else 'unsigned int'} x{i}")
            prologue.append(f"{ctype} a{i} = ({ctype})x{i};\n")
            changed = True
        else:
            sig.append(f"{p} a{i}")
    if not changed:
        return None
    return ", ".join(sig), "".join(f"  {l}" for l in prologue)


def adapter(name, ret, params):
    """The e_ adapter of a wrapper, or "" when none is needed."""
    aapcs = aapcs_signature(params)
    if not aapcs:
        return ""
    CHANGED.append(name)
    args = ", ".join(f"a{i}" for i in range(len(params)))
    call = f"w_{name}({args})"
    return (f"#if defined(__APPLE__) && defined(__aarch64__)\nstatic {ret} e_{name}({aapcs[0]}) {{\n{aapcs[1]}"
            f"  {'' if ret == 'void' else 'return '}{call};\n}}\n#endif\n")


def wrapper(name, ret, params):
    sig = ", ".join(f"{t} a{i}" for i, t in enumerate(params)) or "void"
    types = ", ".join(params) or "void"
    args = ", ".join(f"a{i}" for i in range(len(params)))
    head = f"static {ret} w_{name}({sig}) {{\n"
    lookup = (f"  static void *volatile fn;\n  {ret} (*f)({types}) = ({ret} (*)({types}))fn;\n"
              f"  if (!f) fn = (void *)(f = ({ret} (*)({types}))egl_angle_real(\"{name}\"));\n")
    void = ret == "void"
    if name == "glGetString":
        return (head + lookup + "  const unsigned char *s = NULL;\n"
                "  // Not under the lock: it reads strings the library made with the context.\n"
                "  if (f) s = f(a0);\n  return s ? s : gl_stub_string(a0);\n}\n")
    if name == "glFinish":
        return (head + lookup + "  if (!f) return;\n  // It waits for the GPU, perhaps for what another thread has yet to submit: only the flush\n"
                "  // before it takes the lock (egl_angle.c).\n  gles_flush_locked();\n  f();\n}\n")
    if name == "glClientWaitSync":
        return (head + lookup + "  if (!f) return 0;\n  // The same: only the flush that the call asks for is under the lock, and the wait itself touches nothing shared.\n"
                "  if (a1 & 1 /* GL_SYNC_FLUSH_COMMANDS_BIT */) gles_flush_locked();\n"
                "  return f(a0, a1 & ~1u, a2);\n}\n")
    if void:
        return head + lookup + f"  if (!f) return;\n  egl_angle_lock();\n  f({args});\n  egl_angle_unlock();\n}}\n"
    return (head + lookup + f"  if (!f) return ({ret})0;\n  egl_angle_lock();\n  {ret} r = f({args});\n  egl_angle_unlock();\n  return r;\n}}\n")


def entry(name, adapted):
    """A table row, kept on one line in the form scripts/so-imports.py reads."""
    return f'      {{"{name}", (void *)ELF_ABI({name})}},\n' if adapted else f'      {{"{name}", (void *)w_{name}}},\n'


def main():
    home, include = ndk_include()
    version = home.name
    protos = prototypes(include)
    ext = set(prototypes_of_header(include, "GLES2/gl2ext.h"))
    wanted = census_names()
    core = sorted(n for n in wanted if n.startswith("gl") and n in protos)
    missing = sorted(n for n in wanted if n.startswith("gl") and n not in protos)
    if missing:
        print(f"census names of GLESv2/GLESv3 without a prototype in the headers (not wrapped): {missing}", file=sys.stderr)
    names = sorted(set(core) | ext)
    adapted = {n for n in names if aapcs_signature(protos[n][1])}
    used = used_types({n: protos[n] for n in names})
    out = [f"// Generated by scripts/gen-gles-procs.py from NDK {version}: do not edit.\n"
           "// The GLES 2 and 3 functions for loaded ELF code: each calls the library native/egl_angle.c loaded (ANGLE on Metal on the\n"
           "// Mac, Mesa on Linux) under its lock, and does nothing, returning 0, while none is loaded (no EGL context exists then).\n"
           "// w_NAME has the plain C signature: the host ABI, for Java's downcalls (gles_host_proc) and Linux's ELF code. Where the\n"
           "// Apple arm64 convention differs from AAPCS64 (narrow register arguments, stack arguments), e_NAME has the AAPCS64\n"
           "// shape and calls w_NAME, and the tables for ELF code answer it: see aapcs_signature in the generator.\n"
           "#include <stddef.h>\n#include <stdint.h>\n#include <string.h>\n\n#include \"egl_angle.h\"\n\n"]
    for t in sorted(used):
        out.append(f"typedef {TYPES[t]} {t};\n")
    out.append("\n")
    for n in names:
        ret, params = protos[n]
        out.append(wrapper(n, ret, params) + adapter(n, ret, params) + "\n")
    out.append("// ELF code's function for a wrapper that has an adapter: e_NAME where the conventions differ, else w_NAME.\n"
               "#if defined(__APPLE__) && defined(__aarch64__)\n#define ELF_ABI(n) e_##n\n#else\n#define ELF_ABI(n) w_##n\n#endif\n\n")
    out.append("// The names GLESv2 and GLESv3 export (scripts/native-census.tsv).\nvoid *gles_lookup(const char *name) {\n"
               "  static const struct { const char *name; void *fn; } core_table[] = {\n")
    out += [entry(n, n in adapted) for n in core]
    out.append("  };\n  for (size_t i = 0; i < sizeof core_table / sizeof core_table[0]; i++) {\n"
               "    if (!strcmp(name, core_table[i].name)) return core_table[i].fn;\n  }\n  return NULL;\n}\n\n")
    out.append("// The extension functions (GLES2/gl2ext.h), for eglGetProcAddress only: as the library, ELF code never imports them.\n"
               "void *gles_ext_proc(const char *n) {\n  static const struct { const char *proc; void *fn; } ext_table[] = {\n")
    out += [entry(n, n in adapted) for n in sorted(ext)]
    out.append("  };\n  for (size_t i = 0; i < sizeof ext_table / sizeof ext_table[0]; i++) {\n"
               "    if (!strcmp(n, ext_table[i].proc)) return ext_table[i].fn;\n  }\n  return NULL;\n}\n\n")
    out.append("// Every name above, as the host ABI has it: for Java's downcalls (egl_angle_proc), never for ELF code.\n"
               "void *gles_host_proc(const char *n) {\n  static const struct { const char *proc; void *fn; } host_table[] = {\n")
    out += [f'      {{"{n}", (void *)w_{n}}},\n' for n in sorted(set(core) | ext)]
    out.append("  };\n  for (size_t i = 0; i < sizeof host_table / sizeof host_table[0]; i++) {\n"
               "    if (!strcmp(n, host_table[i].proc)) return host_table[i].fn;\n  }\n  return NULL;\n}\n")
    OUT.write_text("".join(out))
    print(f"{OUT.relative_to(ROOT)}: {len(names)} wrappers, {len(core)} in gles_lookup, {len(ext)} in gles_ext_proc (NDK {version})")
    print(f"{len(CHANGED)} wrappers with an e_ adapter for Apple arm64: {' '.join(CHANGED)}")


def prototypes_of_header(include, header):
    global HEADERS
    saved, HEADERS = HEADERS, [header]
    try:
        return prototypes(include)
    finally:
        HEADERS = saved


if __name__ == "__main__":
    main()
