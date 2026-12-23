package dev.apksim.gms;

/**
 * Who connected: GetServiceRequest's fields for a broker service; the calling package alone for a direct one (the other
 * fields are then 0, null or empty). The caller is always the app itself: it runs in this process.
 */
public record GmsCall(Gms gms, String callingPackage, int clientLibraryVersion, android.os.Bundle extras,
    String[] scopes, android.accounts.Account account, Feature[] clientFeatures) {}
