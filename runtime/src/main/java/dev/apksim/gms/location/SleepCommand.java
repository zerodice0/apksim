package dev.apksim.gms.location;

import android.os.Parcel;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import dev.apksim.gms.RestartState;
import java.util.List;

/** `gms sleep [classify CONFIDENCE [MOTION [LIGHT]] | segment MINUTES [STATUS]]`: the Sleep API's events. */
public final class SleepCommand implements GmsCommand, RestartState.Restorer {
  private static final String USAGE = "error: usage: gms sleep [classify CONFIDENCE 0-100 [MOTION [LIGHT]]"
      + " | segment MINUTES [SUCCESSFUL|MISSING_DATA|NOT_DETECTED]]";
  /** By SleepSegmentEvent's status. */
  private static final List<String> STATUSES = List.of("SUCCESSFUL", "MISSING_DATA", "NOT_DETECTED");

  @Override
  public String run(Gms gms, String[] args) {
    Sleep sleep = Sleep.of(gms);
    if (args.length == 1) return sleep.status();
    if (args[1].equals("classify") && args.length >= 3 && args.length <= 5 && args[2].matches("100|[0-9]{1,2}")) {
      int motion = args.length > 3 ? small(args[3]) : 1;
      int light = args.length > 4 ? small(args[4]) : 1;
      if (motion < 0 || light < 0) return USAGE;
      sleep.classify(Integer.parseInt(args[2]), motion, light);
      return "ok";
    }
    if (args[1].equals("segment") && args.length >= 3 && args.length <= 4 && args[2].matches("[0-9]{1,4}")) {
      int status = args.length > 3 ? STATUSES.indexOf(args[3]) : 0;
      if (status < 0) return USAGE;
      sleep.segment(Integer.parseInt(args[2]), status);
      return "ok";
    }
    return USAGE;
  }

  /** A request Sleep held, from a restart or a checkpoint. */
  @Override
  public void restore(Gms gms, Parcel in) {
    Sleep.of(gms).restore(in);
  }

  /** One or two digits, or -1. */
  private static int small(String word) {
    return word.matches("[0-9]{1,2}") ? Integer.parseInt(word) : -1;
  }
}
