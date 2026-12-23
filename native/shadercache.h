// shadercache.c: EGL_ANDROID_blob_cache's two callbacks over a folder, which egl_angle.c gives ANGLE on the Mac.
#pragma once

// Chooses the folder for the library at this path (under $APKSIM_SHADER_CACHE_DIR) and makes it; 0 when there is none.
int apksim_shader_cache_open(const char *library);

// `used` is told each entry's file as it is stored or served: metaldefer.c removes one whose program Metal then refuses.
void apksim_shader_cache_watch(void (*used)(const char *path));

// EGLSetBlobFuncANDROID and EGLGetBlobFuncANDROID (EGLsizeiANDROID is long).
void apksim_shader_cache_set(const void *key, long key_size, const void *value, long value_size);
long apksim_shader_cache_get(const void *key, long key_size, void *value, long value_size);
