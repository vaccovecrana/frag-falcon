package io.vacco.ff.schema;

import java.util.LinkedHashMap;
import java.util.Map;

public class FgStackStatus {

  public String id;
  public FgStackState state = FgStackState.stopped;
  public Map<String, FgServiceStatus> services = new LinkedHashMap<>();
  public String error;

  public static FgStackStatus of(String id) {
    var s = new FgStackStatus();
    s.id = id;
    return s;
  }

  public FgStackStatus withError(String error) {
    this.error = error;
    return this;
  }

  public FgStackStatus withState(FgStackState state) {
    this.state = state;
    return this;
  }
}
