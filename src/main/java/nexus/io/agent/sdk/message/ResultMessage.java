package nexus.io.agent.sdk.message;

import java.util.Map;

import nexus.io.agent.sdk.json.JsonMaps;

/** The final message of a turn. */
public class ResultMessage extends Message {
  public ResultMessage(Map<String, Object> raw) {
    super(raw);
  }

  /** {@code success}, {@code error_max_requests}, {@code error_during_execution}, ... */
  public String getSubtype() {
    return JsonMaps.string(getRaw(), "subtype");
  }

  /** The CLI's stop reason (for example {@code stream_error}), or null if omitted. */
  public String getStopReason() {
    return JsonMaps.string(getRaw(), "stop_reason");
  }

  public boolean isError() {
    return JsonMaps.bool(getRaw(), "is_error");
  }

  /** The final answer text. */
  public String getResult() {
    return JsonMaps.string(getRaw(), "result");
  }

  /** The error description when {@link #isError()} is true and the CLI supplied one. */
  public String getError() {
    Object error = getRaw().get("error");
    return error == null ? null : String.valueOf(error);
  }

  public long getDurationMs() {
    Long value = JsonMaps.longValue(getRaw(), "duration_ms");
    return value == null ? 0 : value.longValue();
  }

  /** Turns run for this prompt so far: 1, plus any that continued automatically. */
  public int getNumTurns() {
    Long value = JsonMaps.longValue(getRaw(), "num_turns");
    return value == null ? 0 : value.intValue();
  }

  /** Model requests made for this prompt so far. */
  public int getNumRequests() {
    Long value = JsonMaps.longValue(getRaw(), "num_requests");
    return value == null ? 0 : value.intValue();
  }

  /** Cumulative session cost in USD, or null when the CLI does not report it. */
  public Double getTotalCostUsd() {
    return JsonMaps.doubleValue(getRaw(), "total_cost_usd");
  }

  public Map<String, Object> getUsage() {
    return JsonMaps.object(getRaw(), "usage");
  }

  /** The parsed value when a JSON schema was requested. */
  public Object getStructuredOutput() {
    return getRaw().get("structured_output");
  }
}
