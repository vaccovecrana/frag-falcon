package io.vacco.ff.api;

public final class FgRoute {

  private FgRoute() {
  }

  public static final String StackId = "stackId";

  public static final String
    apiRoot = "/api",
    apiV1Stack = "/api/v1/stack",
    apiV1StackId = "/api/v1/stack/{stackId}",
    apiV1StackStart = "/api/v1/stack/start",
    apiV1StackStop = "/api/v1/stack/stop",
    apiV1StackLogs = "/api/v1/stack/logs",
    apiV1Br = "/api/v1/br",
    apiV1Host = "/api/v1/host";
}
