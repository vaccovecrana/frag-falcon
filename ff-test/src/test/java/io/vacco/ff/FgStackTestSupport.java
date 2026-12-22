package io.vacco.ff;

import io.vacco.ff.schema.FgService;
import io.vacco.ff.schema.FgStack;
import io.vacco.ff.service.FgStackValid;

import java.util.List;

final class FgStackTestSupport {

  private FgStackTestSupport() {
  }

  static FgService svc(String image) {
    var s = new FgService();
    s.image = image;
    return s;
  }

  static FgStack stack(String id, FgService... services) {
    var s = new FgStack().id(id);
    for (int i = 0; i < services.length; i++) {
      s.services.put("svc" + i, services[i]);
    }
    return s;
  }

  static List<String> keys(FgStack s) {
    return FgStackValid.validate(s).stream().map(v -> v.key).toList();
  }
}
