package fixture;

import fixture.hidden.Column;

/** A call to an inherited protected method on another subclass of the declaring class: ART allows it. */
public final class Siblings {
  private Siblings() {}

  public static final class Asset extends Column {}

  public static final class Item extends Column {
    public String asset(Asset asset) {
      return asset.read("asset_key");
    }
  }
}
