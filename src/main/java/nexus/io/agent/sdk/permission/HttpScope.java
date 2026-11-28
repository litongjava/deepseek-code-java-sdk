package nexus.io.agent.sdk.permission;

/** Scope of a plaintext HTTP approval for the requested origin. */
public enum HttpScope {
  ONCE("http_once"), SESSION("http_session"), PROJECT("http_project"), USER("http_user");

  private final String value;

  HttpScope(String value) {
    this.value = value;
  }

  public String value() {
    return value;
  }
}
