package com.google.android.gles_jni;

import android.opengl.GLES20;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.IntBuffer;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import javax.microedition.khronos.egl.EGLContext;
import javax.microedition.khronos.opengles.GL;
import javax.microedition.khronos.opengles.GL10;
import javax.microedition.khronos.opengles.GL10Ext;
import javax.microedition.khronos.opengles.GL11;
import javax.microedition.khronos.opengles.GL11Ext;
import javax.microedition.khronos.opengles.GL11ExtensionPack;

/**
 * apksim's copy of the framework's EGLContextImpl (ahead of it on the class path): the framework's constructor makes a
 * GLImpl, whose class initializer is a native nothing here implements (issue 574), and EGL10's own constants are
 * EGLContextImpls. {@link #getGL()} answers a GL10/GL11 whose methods GLES20 has too call it; the others (OpenGL ES 1's
 * fixed functions) do nothing, as they do on a device's ES 2 context. There is no ES 1 rendering.
 */
public class EGLContextImpl extends EGLContext {
  private static final Map<Method, Optional<Method>> ES2 = new ConcurrentHashMap<>();

  long mEGLContext;
  private GL gl;

  public EGLContextImpl(long ctx) {
    mEGLContext = ctx;
  }

  @Override
  public GL getGL() {
    if (gl == null) {
      gl = (GL) Proxy.newProxyInstance(EGLContextImpl.class.getClassLoader(),
          new Class<?>[] {GL10.class, GL10Ext.class, GL11.class, GL11Ext.class, GL11ExtensionPack.class},
          EGLContextImpl::call);  // the interfaces the framework's GLImpl has
    }
    return gl;
  }

  private static Object call(Object proxy, Method method, Object[] args) throws Throwable {
    if (method.getDeclaringClass() == Object.class) {
      return switch (method.getName()) {
        case "equals" -> proxy == args[0];
        case "hashCode" -> System.identityHashCode(proxy);
        default -> "GL10";
      };
    }
    Method es2 = ES2.computeIfAbsent(method, m -> {
      try {
        return Optional.of(GLES20.class.getMethod(m.getName(), m.getParameterTypes()));
      } catch (NoSuchMethodException e) {
        System.err.println("[apksim] GL10." + m.getName() + " does nothing: apksim has no OpenGL ES 1");
        return Optional.empty();
      }
    }).orElse(null);
    if (es2 != null) {
      try {
        Object answer = es2.invoke(null, args);
        // Without --gles on there is no GL behind GLES20: a device's strings are never null with a context current.
        // Nor is its largest texture 0 (GL_MAX_TEXTURE_SIZE: an ES 2 device's is 4096 or more).
        if (args != null && method.getName().equals("glGetIntegerv") && (Integer) args[0] == GLES20.GL_MAX_TEXTURE_SIZE) {
          if (args[1] instanceof int[] out && out[(Integer) args[2]] == 0) out[(Integer) args[2]] = 4096;
          if (args[1] instanceof IntBuffer out && out.get(out.position()) == 0) out.put(out.position(), 4096);
        }
        if (answer != null || method.getReturnType() != String.class) return answer;
        return (Integer) args[0] == GLES20.GL_VERSION ? "OpenGL ES 3.0" : "";  // the stand-in's version
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    }
    Class<?> type = method.getReturnType();
    return type == int.class ? 0 : type == boolean.class ? false : null;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (o == null || getClass() != o.getClass()) return false;
    return mEGLContext == ((EGLContextImpl) o).mEGLContext;
  }

  @Override
  public int hashCode() {
    return (int) ((mEGLContext ^ (mEGLContext >>> 32)) & 0xffffffffL);
  }
}
