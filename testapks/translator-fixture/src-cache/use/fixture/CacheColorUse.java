package fixture;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * An annotation's enum value whose enum is in another DEX file (scripts/check-class-cache-enum.sh): built against v1's
 * CacheColor, so it names the field RetargetSuper renames RED to ("a"), which v2 gives BLUE.
 */
public final class CacheColorUse {
  @Retention(RetentionPolicy.RUNTIME)
  public @interface Of {
    CacheColor value();
  }

  @Of(CacheColor.RED)
  public static final class Marked {}
}
