package dev.apksim.peer;

import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * An exported service another app binds (dev.apksim.peer.BIND), answering through AIDL (IPeerService): the test app's
 * apksim://crossapp screen calls it across apps (scripts/crossapp-check.py).
 */
public class PeerService extends Service {
  private PendingIntent buy;

  private final IPeerService.Stub binder = new IPeerService.Stub() {
    @Override
    public int add(int a, int b) {
      return a + b;
    }

    @Override
    public String greet(String name) {
      return "hello " + name + " from " + getPackageName();
    }

    @Override
    public void ping(int n, IPeerCallback callback) throws RemoteException {
      callback.pong(n + 1, getPackageName());
    }

    @Override
    public IBinder echo(IBinder b) {
      return b;
    }

    @Override
    public ParcelFileDescriptor openNote() throws RemoteException {
      try {
        File f = new File(getFilesDir(), "note.txt");
        try (FileOutputStream o = new FileOutputStream(f)) {
          o.write(("note from " + getPackageName()).getBytes(StandardCharsets.UTF_8));
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
      } catch (IOException e) {
        throw new RemoteException(e.toString());
      }
    }

    @Override
    public Bundle pendingIntents() {
      buy = PendingIntent.getActivity(PeerService.this, 0, new Intent(PeerService.this, BuyActivity.class),
          PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
      Bundle b = new Bundle();
      b.putParcelable("buy", buy);
      b.putParcelable("note", PendingIntent.getBroadcast(PeerService.this, 1,
          new Intent(PeerService.this, NoteReceiver.class), PendingIntent.FLAG_IMMUTABLE));
      return b;
    }

    @Override
    public boolean isOwn(PendingIntent sender) {
      return sender == buy;
    }

    @Override
    public String writeFile(ParcelFileDescriptor file, String text) {
      try (java.io.OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(file)) {
        out.write(text.getBytes("UTF-8"));
        return "written";
      } catch (IOException e) {
        return "refused";
      }
    }

    @Override
    public String readFile(ParcelFileDescriptor file) {
      try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(file)) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toString("UTF-8");
      } catch (IOException e) {
        return "failed: " + e;
      }
    }
  };

  @Override
  public IBinder onBind(Intent intent) {
    return binder;
  }
}
