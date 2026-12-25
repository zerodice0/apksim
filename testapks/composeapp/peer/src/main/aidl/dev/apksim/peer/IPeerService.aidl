// The peer's service, bound by the test app's apksim://crossapp screen across apps (docs/multi-app.md phase 4).
// The test app compiles this same file (its build.gradle.kts adds this folder).
package dev.apksim.peer;

import android.os.ParcelFileDescriptor;
import android.app.PendingIntent;
import dev.apksim.peer.IPeerCallback;

interface IPeerService {
    /** A return value. */
    int add(int a, int b);

    /** A string each way, and which app answered. */
    String greet(String name);

    /** A one-way call with a callback: the service calls callback.pong(n + 1) from its own app. */
    oneway void ping(int n, IPeerCallback callback);

    /** The callback, handed back: the caller's own binder must come back as itself, not as a proxy. */
    IBinder echo(IBinder binder);

    /** A file of the peer's own, opened read-only: a ParcelFileDescriptor returned across apps. */
    ParcelFileDescriptor openNote();

    /** Reads what is left of a file the caller opened and handed over, from the descriptor's offset. */
    String readFile(in ParcelFileDescriptor file);

    /** Writes text at the descriptor's place (from its start, or its end when it appends): "written" or "refused". */
    String writeFile(in ParcelFileDescriptor file, String text);

    /** As a billing service's answer: "buy", a mutable PendingIntent for an activity that is not exported; "note", an
     * immutable one for a broadcast receiver that is not exported. */
    Bundle pendingIntents();

    /** Whether this is the service's own "buy" PendingIntent come back: the same object. */
    boolean isOwn(in PendingIntent sender);
}
