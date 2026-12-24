package fixture;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Enum values in annotations of an R8 build: the annotation names the enum's field, which R8 renames while the constant
 * keeps its name (RetargetSuper renames SMALL to "a" and LARGE to "b" after javac). The translator wrote the field's
 * name, and reading the annotation threw AnnotationFormatError ("Invalid default").
 */
public final class EnumAnnotations {
  public enum Size { SMALL, LARGE }

  @Retention(RetentionPolicy.RUNTIME)
  public @interface Tag {
    Size value() default Size.SMALL;
  }

  @Tag
  public static final class Plain {}

  @Tag(Size.LARGE)
  public static final class Marked {}

  static String sizes() {
    return Plain.class.getAnnotation(Tag.class).value().name() + "," + Marked.class.getAnnotation(Tag.class).value().name();
  }
}
