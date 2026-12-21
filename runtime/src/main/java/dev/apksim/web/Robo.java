package dev.apksim.web;

/**
 * Robolectric adds {@code $$robo$getData()} to the framework classes it instruments, but javac does not see it (it is
 * synthetic) and asks a subclass of an abstract one for it. What it returns is the field Robolectric added.
 */
final class Robo {
  private Robo() {}

  static Object data(Class<?> framework, Object instance) {
    try {
      return framework.getField("__robo_data__").get(instance);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
