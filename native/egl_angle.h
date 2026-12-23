// egl_angle.c and gles_procs.c: libEGL.so, libGLESv2.so and libGLESv3.so for loaded ELF code, and the Java bindings
// (dev.apksim.gl) over the same functions: ANGLE on Metal on the Mac (the same dylibs dev.apksim.gl.Gl used to load
// for itself), Mesa's libEGL and libGLESv2 on Linux. One loaded library, one display and one lock for the process.
#pragma once

void *egl_lookup(const char *name);  // EGL and GLES names for ELF code; bionic_lookup asks it first among the graphics ones
void *gles_lookup(const char *name);  // generated (gles_procs.c): the GLES 2/3 names the NDK's libraries export
void *gles_ext_proc(const char *n);   // generated: extension functions, for eglGetProcAddress only
// generated: every GLES name above in the host's calling convention (what Java's downcalls use), where gles_lookup and
// gles_ext_proc answer the AAPCS64 one that ELF code calls with on the Mac.
void *gles_host_proc(const char *n);

// Loads the library once (the first call wins): DIR first when it is not NULL, else the places egl_angle.c lists. Returns
// what was loaded (a folder, or a sentence for the system's own), NULL when there is none.
const char *egl_angle_open(const char *dir);
// The library's own function, NULL if no library is loaded or it has none by that name.
void *egl_angle_real(const char *name);
// What Java's Gl.Native.proc answers: eglGetProcAddress's (ours, serialized, without the library's own functions as a last
// resort) with the GLES functions in the host's calling convention; NULL where the loaded library has no such function, or
// none is loaded.
const void *egl_angle_proc(const char *n);
// A pthread mutex on the Mac, where ANGLE's Metal display is not thread safe; nothing on Linux.
void egl_angle_lock(void);
void egl_angle_unlock(void);
// glLinkProgram (link: the library's) under the lock; on the Mac its shaders' Metal compiles run aside (metaldefer.c).
void egl_angle_link_program(void (*link)(unsigned), unsigned program);
#ifdef __APPLE__
// metaldefer.c: hooks ANGLE's Metal device (once), and while on for a thread, a library compiled there is compiled aside.
void apksim_metal_defer_install(void *device);
void apksim_metal_defer(int on);
// A file holding what this thread's glLinkProgram made (the cache's entry): removed if Metal refuses one of its sources.
void apksim_metal_defer_file(const char *path);
#endif
// glFlush under the lock, for the calls that then wait for the GPU without it.
void gles_flush_locked(void);
// jnigraphics.c: glGetString's answer when the library has none (Java's EGL is Robolectric's): GL_VERSION only.
const unsigned char *gl_stub_string(unsigned name);
