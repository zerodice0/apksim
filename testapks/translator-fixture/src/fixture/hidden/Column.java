package fixture.hidden;

/**
 * A base class whose method and field build.sh makes protected after javac (RetargetSuper), as a library compiled against stubs
 * where it is public: play-services-wearable's row classes call DataBufferRef's protected getString on one another.
 */
public class Column {
  public String label;

  public String read(String column) {
    return "read " + column;
  }
}
