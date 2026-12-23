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


# Where GL_TEXTURE_EXTERNAL_OES (a target) or GL_TEXTURE_BINDING_EXTERNAL_OES (a query) is an argument, and what maps it
# while the external-texture extension is emulated: (argument index, mapping function in OES_PRELUDE). glBindTexture and
# glGetTexParameter* map theirs in wrapper(), which answers more for them.
OES_ARG_MAP = {
    "glTexParameteri": [(0, "oes_target")],
    "glTexParameterf": [(0, "oes_target")],
    "glTexParameteriv": [(0, "oes_target")],
    "glTexParameterfv": [(0, "oes_target")],
    "glEGLImageTargetTexture2DOES": [(0, "oes_target")],
    "glEGLImageTargetTexStorageEXT": [(0, "oes_target")],
    "glGetBooleanv": [(0, "oes_pname")],
    "glGetFloatv": [(0, "oes_pname")],
    "glGetInteger64v": [(0, "oes_pname")],
}

# Emulation of GL_OES_EGL_image_external and GL_OES_EGL_image_external_essl3 for a library without them (ANGLE's Metal
# contexts have GL_OES_EGL_image, which imports an EGLImage into a 2D texture, but not these two; Mesa has them, and
# nothing here applies to it). Flutter's Impeller, among others, binds imported images to GL_TEXTURE_EXTERNAL_OES and
# samples them with samplerExternalOES. Here an external texture is a 2D one: the target is mapped, the shader's
# extension line dropped and the sampler type replaced, and both extensions are advertised.
# Limit: the target is the only difference between the two kinds, so a texture unit that has a 2D texture and an external
# one bound at once sees only the one bound last. The EGLImage behind an external texture is imported as a 2D one.
OES_PRELUDE = r"""
// ---- GL_OES_EGL_image_external emulation (see the generator: the library lacks the extension)
#define OES_TEXTURE_EXTERNAL 0x8D65u
#define OES_TEXTURE_BINDING_EXTERNAL 0x8D67u
#define OES_REQUIRED_TEXTURE_IMAGE_UNITS 0x8D68u
#define GL_TEXTURE_2D_ENUM 0x0DE1u
#define GL_TEXTURE_BINDING_2D_ENUM 0x8069u
#define GL_EXTENSIONS_ENUM 0x1F03u
#define GL_NUM_EXTENSIONS_ENUM 0x821Du
#define OES_EXTENSION_COUNT 2

static volatile int oes_state;  // 0: not decided, 1: emulated, 2: the library has the extensions

static int oes_has_token(const char *list, const char *name) {
  size_t n = strlen(name);
  for (const char *p = list; (p = strstr(p, name)); p += n) {
    if ((p == list || p[-1] == ' ') && (p[n] == ' ' || p[n] == 0)) return 1;
  }
  return 0;
}

// Whether the extensions are emulated: decided once, by the first call made while a context is current (before that the
// library has no extension string to read, and the answer is no without being kept).
static int oes_emulated(void) {
  int s = oes_state;
  if (s) return s == 1;
  const unsigned char *(*gs)(unsigned) = (const unsigned char *(*)(unsigned))egl_angle_real("glGetString");
  if (!gs) return 0;
  egl_angle_lock();
  const char *ext = (const char *)gs(GL_EXTENSIONS_ENUM);
  int known = ext != NULL, has = known && oes_has_token(ext, "GL_OES_EGL_image_external");
  egl_angle_unlock();
  if (!known) return 0;
  oes_state = has ? 2 : 1;
  return !has;
}

static unsigned oes_target(unsigned t) { return t == OES_TEXTURE_EXTERNAL && oes_emulated() ? GL_TEXTURE_2D_ENUM : t; }
static unsigned oes_pname(unsigned p) { return p == OES_TEXTURE_BINDING_EXTERNAL && oes_emulated() ? GL_TEXTURE_BINDING_2D_ENUM : p; }

static const char *const oes_names[OES_EXTENSION_COUNT] = {"GL_OES_EGL_image_external", "GL_OES_EGL_image_external_essl3"};

// The extension string with ours appended: one copy per distinct string of the library, kept for the process (the
// caller holds the pointer without freeing it, as with the library's own).
struct oes_ext { char *src, *out; struct oes_ext *next; };
static const unsigned char *oes_extensions(const unsigned char *lib) {
  static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
  static struct oes_ext *list;
  const unsigned char *out = lib;
  pthread_mutex_lock(&mu);
  struct oes_ext *e = list;
  while (e && strcmp(e->src, (const char *)lib)) e = e->next;
  if (!e && (e = malloc(sizeof *e))) {
    size_t n = strlen((const char *)lib), a = strlen(oes_names[0]), b = strlen(oes_names[1]);
    e->src = malloc(n + 1);
    e->out = malloc(n + a + b + 3);
    if (!e->src || !e->out) {
      free(e->src);
      free(e->out);
      free(e);
      e = NULL;
    } else {
      memcpy(e->src, lib, n + 1);
      char *o = e->out;
      memcpy(o, lib, n);
      o += n;
      *o++ = ' ';
      memcpy(o, oes_names[0], a);
      o += a;
      *o++ = ' ';
      memcpy(o, oes_names[1], b + 1);
      e->next = list;
      list = e;
    }
  }
  if (e) out = (const unsigned char *)e->out;
  pthread_mutex_unlock(&mu);
  return out;
}

// glGetStringi(GL_EXTENSIONS, i): ours take the two indices after the library's.
static const unsigned char *oes_extension_at(unsigned i) {
  void (*gi)(unsigned, int *) = (void (*)(unsigned, int *))egl_angle_real("glGetIntegerv");
  int n = -1;
  if (!gi) return NULL;
  egl_angle_lock();
  gi(GL_NUM_EXTENSIONS_ENUM, &n);
  egl_angle_unlock();
  if (n < 0 || i < (unsigned)n || i >= (unsigned)n + OES_EXTENSION_COUNT) return NULL;
  return (const unsigned char *)oes_names[i - (unsigned)n];
}

static int oes_ident(char c) { return c == '_' || (c >= '0' && c <= '9') || ((c | 32) >= 'a' && (c | 32) <= 'z'); }
static size_t oes_skip_blank(const char *s, size_t i, size_t e) {
  while (i < e && (s[i] == ' ' || s[i] == '\t')) i++;
  return i;
}
// Whether s[i, e) starts with the word w (not followed by more of an identifier); returns the index after it, or 0.
static size_t oes_word(const char *s, size_t i, size_t e, const char *w) {
  size_t n = strlen(w);
  if (e - i < n || memcmp(s + i, w, n) || (i + n < e && oes_ident(s[i + n]))) return 0;
  return i + n;
}

// The shader source s[0, n) without the "#extension GL_OES_EGL_image_external[_essl3] : behavior" lines (each becomes an
// empty line, so the line numbers of the library's error log stay) and with samplerExternalOES as sampler2D. NULL when
// nothing changes; else a malloc'd, NUL-terminated copy, whose length is *outn (it never grows).
static char *oes_rewrite(const char *s, size_t n, size_t *outn) {
  char *out = malloc(n + 1);
  size_t o = 0;
  int changed = 0;
  if (!out) return NULL;
  for (size_t i = 0; i < n;) {
    size_t e = i;
    while (e < n && s[e] != '\n') e++;
    size_t k = oes_skip_blank(s, i, e), drop = 0;
    if (k < e && s[k] == '#' && (k = oes_word(s, oes_skip_blank(s, k + 1, e), e, "extension"))) {
      k = oes_skip_blank(s, k, e);
      size_t w = oes_word(s, k, e, "GL_OES_EGL_image_external");
      if (!w) w = oes_word(s, k, e, "GL_OES_EGL_image_external_essl3");
      drop = w;
    }
    if (drop) {
      changed = 1;  // the line's text goes, its newline stays
    } else {
      for (size_t j = i; j < e;) {
        size_t w = (j == i || !oes_ident(s[j - 1])) ? oes_word(s, j, e, "samplerExternalOES") : 0;
        if (w) {
          memcpy(out + o, "sampler2D", 9);
          o += 9;
          j = w;
          changed = 1;
        } else {
          out[o++] = s[j++];
        }
      }
    }
    if (e < n) out[o++] = '\n';
    i = e + 1;
  }
  if (!changed) {
    free(out);
    return NULL;
  }
  out[o] = 0;
  *outn = o;
  return out;
}

static void oes_free_sources(int count, const char *const *src, char **strs, int *lens) {
  for (int i = 0; i < count; i++) {
    if (strs[i] != src[i]) free(strs[i]);  // the unchanged ones are the caller's own
  }
  free(strs);
  free(lens);
}

// glShaderSource's strings with the extension rewritten: 1 and the array of strings and the array of lengths for the
// library in *strs and *lens (the changed strings are copies, the others the caller's own), or 0 when no string changes.
// A negative or absent length means NUL-terminated.
static int oes_rewrite_sources(int count, const char *const *src, const int *len, char ***strs, int **lens) {
  char **copies = calloc((size_t)count, sizeof *copies);
  int *newlens = calloc((size_t)count, sizeof *newlens);
  int any = 0;
  if (!copies || !newlens) {
    free(copies);
    free(newlens);
    return 0;
  }
  for (int i = 0; i < count; i++) {
    size_t n = !src[i] ? 0 : (len && len[i] >= 0) ? (size_t)len[i] : strlen(src[i]), m = 0;
    char *c = src[i] ? oes_rewrite(src[i], n, &m) : NULL;
    if (c) {
      copies[i] = c;
      newlens[i] = (int)m;
      any = 1;
    } else {
      newlens[i] = (int)n;
    }
  }
  if (!any) {
    free(copies);
    free(newlens);
    return 0;
  }
  // The library takes one array of strings: the unchanged ones point at the caller's.
  char **all = copies;
  for (int i = 0; i < count; i++) {
    if (!all[i]) all[i] = (char *)src[i];
  }
  *strs = all;
  *lens = newlens;
  return 1;
}
"""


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
    if name == "glLinkProgram":
        return head + lookup + "  if (f) egl_angle_link_program(f, a0);\n}\n"
    if name == "glGetString":
        return (head + lookup + "  const unsigned char *s = NULL;\n"
                "  // Not under the lock: it reads strings the library made with the context.\n"
                "  if (f) s = f(a0);\n  if (s && a0 == GL_EXTENSIONS_ENUM && oes_emulated()) s = oes_extensions(s);\n"
                "  return s ? s : gl_stub_string(a0);\n}\n")
    if name == "glShaderSource":
        return (head + lookup + "  if (!f) return;\n"
                "  // A shader of the external-texture extension is rewritten outside the lock: it touches nothing shared.\n"
                "  char **strs = NULL;\n  int *lens = NULL;\n"
                "  if (a1 > 0 && a2 && oes_emulated() && oes_rewrite_sources(a1, (const char *const *)a2, a3, &strs, &lens)) {\n"
                "    egl_angle_lock();\n    f(a0, a1, (const char *const *)strs, lens);\n    egl_angle_unlock();\n"
                "    oes_free_sources(a1, (const char *const *)a2, strs, lens);\n    return;\n  }\n"
                "  egl_angle_lock();\n  f(a0, a1, a2, a3);\n  egl_angle_unlock();\n}\n")
    if name == "glBindTexture":
        return (head + lookup + "  if (!f) return;\n"
                "  if (a0 != OES_TEXTURE_EXTERNAL || !a1 || !oes_emulated()) {\n"
                "    egl_angle_lock();\n    f(a0, a1);\n    egl_angle_unlock();\n    return;\n  }\n"
                "  // An external texture starts with linear filtering and edge clamping, where a 2D one starts with a mipmapped\n"
                "  // filter and repeat: without that, an image's texture (no mipmaps) an app never set filters on would sample\n"
                "  // as incomplete, black. A name becomes a texture at its first bind, which is when the defaults are set.\n"
                "  static void *volatile is_fn, *volatile param_fn;\n"
                "  unsigned char (*is_texture)(unsigned) = (unsigned char (*)(unsigned))is_fn;\n"
                "  void (*param)(unsigned, unsigned, int) = (void (*)(unsigned, unsigned, int))param_fn;\n"
                "  if (!is_texture) is_fn = (void *)(is_texture = (unsigned char (*)(unsigned))egl_angle_real(\"glIsTexture\"));\n"
                "  if (!param) param_fn = (void *)(param = (void (*)(unsigned, unsigned, int))egl_angle_real(\"glTexParameteri\"));\n"
                "  egl_angle_lock();\n  int fresh = is_texture && param && !is_texture(a1);\n  f(GL_TEXTURE_2D_ENUM, a1);\n"
                "  if (fresh) {\n"
                "    param(GL_TEXTURE_2D_ENUM, 0x2801 /* GL_TEXTURE_MIN_FILTER */, 0x2601 /* GL_LINEAR */);\n"
                "    param(GL_TEXTURE_2D_ENUM, 0x2802 /* GL_TEXTURE_WRAP_S */, 0x812F /* GL_CLAMP_TO_EDGE */);\n"
                "    param(GL_TEXTURE_2D_ENUM, 0x2803 /* GL_TEXTURE_WRAP_T */, 0x812F);\n  }\n"
                "  egl_angle_unlock();\n}\n")
    if name in ("glGetTexParameteriv", "glGetTexParameterfv"):
        one = "1.0f" if name.endswith("fv") else "1"
        return (head + lookup + "  if (!f) return;\n"
                "  if (a0 == OES_TEXTURE_EXTERNAL && a1 == OES_REQUIRED_TEXTURE_IMAGE_UNITS && a2 && oes_emulated()) {\n"
                f"    *a2 = {one};  // a 2D texture's sampler reads one unit\n    return;\n  }}\n"
                "  a0 = oes_target(a0);\n  egl_angle_lock();\n  f(a0, a1, a2);\n  egl_angle_unlock();\n}\n")
    if name == "glGetIntegerv":
        return (head + lookup + "  if (!f) return;\n"
                "  if (a1 && a0 == GL_NUM_EXTENSIONS_ENUM && oes_emulated()) {\n"
                "    // The library leaves the answer alone when it has none (an ES 2 context): put that back.\n"
                "    int old = *a1;\n    *a1 = INT32_MIN;\n    egl_angle_lock();\n    f(a0, a1);\n    egl_angle_unlock();\n"
                "    if (*a1 == INT32_MIN) *a1 = old;\n    else *a1 += OES_EXTENSION_COUNT;\n    return;\n  }\n"
                "  a0 = oes_pname(a0);\n  egl_angle_lock();\n  f(a0, a1);\n  egl_angle_unlock();\n}\n")
    if name == "glGetStringi":
        return (head + lookup + "  if (!f) return NULL;\n"
                "  if (a0 == GL_EXTENSIONS_ENUM && oes_emulated()) {\n"
                "    const unsigned char *e = oes_extension_at(a1);\n    if (e) return e;\n  }\n"
                "  egl_angle_lock();\n  const unsigned char *r = f(a0, a1);\n  egl_angle_unlock();\n  return r;\n}\n")
    if name == "glFinish":
        return (head + lookup + "  if (!f) return;\n  // It waits for the GPU, perhaps for what another thread has yet to submit: only the flush\n"
                "  // before it takes the lock (egl_angle.c).\n  gles_flush_locked();\n  f();\n}\n")
    if name == "glClientWaitSync":
        return (head + lookup + "  if (!f) return 0;\n  // The same: only the flush that the call asks for is under the lock, and the wait itself touches nothing shared.\n"
                "  if (a1 & 1 /* GL_SYNC_FLUSH_COMMANDS_BIT */) gles_flush_locked();\n"
                "  return f(a0, a1 & ~1u, a2);\n}\n")
    # The argument is rewritten before the lock is taken: oes_emulated() takes it itself.
    pre = "".join(f"  a{i} = {fn}(a{i});\n" for i, fn in OES_ARG_MAP.get(name, []))
    if void:
        return head + lookup + f"  if (!f) return;\n{pre}  egl_angle_lock();\n  f({args});\n  egl_angle_unlock();\n}}\n"
    return (head + lookup + f"  if (!f) return ({ret})0;\n{pre}  egl_angle_lock();\n  {ret} r = f({args});\n  egl_angle_unlock();\n  return r;\n}}\n")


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
           "#include <pthread.h>\n#include <stddef.h>\n#include <stdint.h>\n#include <stdlib.h>\n#include <string.h>\n\n#include \"egl_angle.h\"\n\n"]
    for t in sorted(used):
        out.append(f"typedef {TYPES[t]} {t};\n")
    out.append(OES_PRELUDE + "\n")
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
