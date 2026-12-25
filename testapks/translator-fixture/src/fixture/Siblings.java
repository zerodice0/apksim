package fixture;

import fixture.hidden.Column;

/** Uses of an inherited protected method and field on another subclass of the declaring class: ART allows them. */
public final class Siblings {
  private Siblings() {}

  public static final class Asset extends Column {}

  public static final class Item extends Column {
    public String asset(Asset asset) {
      return asset.read("asset_key");
    }

    public String label(Asset asset, String label) {
      asset.label = label;
      return asset.label;
    }
  }
}
