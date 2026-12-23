package dev.apksim.gms;

/** `gms NAME ...`: a module's control command. args[0] is NAME; the answer is one line. Main thread. */
public interface GmsCommand {
  String run(Gms gms, String[] args);
}
