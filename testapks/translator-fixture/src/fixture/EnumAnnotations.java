package fixture;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Enum values in annotations of an R8 build: the annotation names the enum's field, which R8 renames while the constant
 * keeps its name (RetargetSuper renames SMALL to "a" and LARGE to "b" after javac). The translator wrote the field's
 * name, and reading the annotation threw AnnotationFormatError ("Invalid default").
 *
 * <p>Shape has a constant with a body, whose name R8 moves into that subclass's constructor (RetargetSuper does the same):
 * the enum's {@code <clinit>} then holds no string for it, and the register it was made in still has the name of the
 * constant before it, which the translator gave it.
 */
public final class EnumAnnotations {
  public enum Size { SMALL, LARGE }

  public enum Shape {
    FIRST,
    SECOND {
      @Override
      int sides() {
        return 4;
      }
    },
    THIRD;

    int sides() {
      return 0;
    }
  }

  @Retention(RetentionPolicy.RUNTIME)
  public @interface Tag {
    Size value() default Size.SMALL;

    Shape[] shapes() default {Shape.FIRST};
  }

  @Tag
  public static final class Plain {}

  @Tag(value = Size.LARGE, shapes = {Shape.SECOND, Shape.THIRD})
  public static final class Marked {}

  static String sizes() {
    return Plain.class.getAnnotation(Tag.class).value().name() + "," + Marked.class.getAnnotation(Tag.class).value().name();
  }

  static String shapes() {
    StringBuilder out = new StringBuilder();
    for (Class<?> c : new Class<?>[] {Plain.class, Marked.class}) {
      for (Shape s : c.getAnnotation(Tag.class).shapes()) out.append(out.length() == 0 ? "" : ",").append(s.name());
    }
    return out.toString();
  }
}
