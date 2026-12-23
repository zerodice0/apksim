package dev.apksim.gms;

/**
 * A feature a service says it has (the client library's Feature): a client picks its transactions by these, and fails a
 * request whose feature is missing.
 */
public record Feature(String name, long version) {
  public static final Feature[] NONE = {};
}
