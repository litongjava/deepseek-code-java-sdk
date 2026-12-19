package nexus.io.agent.sdk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import nexus.io.agent.sdk.hook.HookEvent;
import nexus.io.agent.sdk.hook.HookMatcher;
import nexus.io.agent.sdk.json.Json;
import nexus.io.agent.sdk.json.JsonMaps;
import nexus.io.agent.sdk.mcp.SdkMcpServer;
import nexus.io.agent.sdk.mcp.SdkTool;
import nexus.io.agent.sdk.mcp.ToolResult;
import nexus.io.agent.sdk.message.AssistantMessage;
import nexus.io.agent.sdk.message.Message;
import nexus.io.agent.sdk.message.Messages;
import nexus.io.agent.sdk.message.RawMessage;
import nexus.io.agent.sdk.message.ResultMessage;
import nexus.io.agent.sdk.message.SystemMessage;
import nexus.io.agent.sdk.message.ToolResultBlock;
import nexus.io.agent.sdk.message.ToolUseBlock;
import nexus.io.agent.sdk.message.UserMessage;
import nexus.io.agent.sdk.permission.HttpScope;
import nexus.io.agent.sdk.permission.PermissionResult;

public class AgentClientProtocolTest {

  private static Map<String, Object> success(Map<String, Object> request, Map<String, Object> body) {
    return JsonMaps.of("type", "control_response", "response",
        JsonMaps.of("subtype", "success", "request_id", request.get("request_id"), "response", body));
  }

  private static String subtype(Map<String, Object> frame) {
    return JsonMaps.string(JsonMaps.object(frame, "request"), "subtype");
  }

  @Test
  public void initializeCarriesHooksAgentsAndSdkServersThenStreamsTypedMessages() {
    ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
      if ("initialize".equals(subtype(frame))) {
        cli.emit(success(frame, JsonMaps.of("commands", Arrays.asList(), "models", Arrays.asList())));
      } else if ("user".equals(frame.get("type"))) {
        cli.emitLine("not json");
        cli.emit(JsonMaps.of("type", "system", "subtype", "init", "session_id", "s1", "tools", Arrays.asList("Read", "ToolLoad")));
        cli.emit(JsonMaps.of("type", "text", "delta", "legacy event"));
        cli.emit(JsonMaps.of("type", "assistant", "session_id", "s1", "message", JsonMaps.of("id", "m1", "content",
            Arrays.asList(JsonMaps.of("type", "tool_use", "id", "t1", "name", "Read", "input", JsonMaps.of("file_path", "a")),
                JsonMaps.of("type", "tool_use", "id", "t2", "name", "ToolLoad", "input",
                    JsonMaps.of("names", Arrays.asList("ListDir", "LSP")))))));
        cli.emit(JsonMaps.of("type", "result", "subtype", "success", "result", "done", "num_turns", 1L, "num_requests", 2L,
            "total_cost_usd", 0.5, "session_id", "s1"));
      }
    });
    List<String> stderr = new ArrayList<String>();
    AgentOptions options = new AgentOptions().agent("reviewer", new AgentDefinition("Reviews code", "Review.")
        .set("skills", Arrays.asList("task-template")))
        .hook(HookEvent.PreToolUse, HookMatcher.of("Bash", (input, id) -> JsonMaps.of()))
        .mcpServer(SdkMcpServer.of("calc")).initializeField("promptSuggestions", true).stderr(stderr::add);
    try (AgentClient client = new AgentClient(options, transport)) {
      client.connect();
      Map<String, Object> initialize = JsonMaps.object(transport.written.get(0), "request");
      assertEquals(Arrays.asList("calc"), initialize.get("sdkMcpServers"));
      assertEquals(Boolean.TRUE, initialize.get("promptSuggestions"));
      Map<String, Object> reviewer = JsonMaps.object(JsonMaps.object(initialize, "agents"), "reviewer");
      assertEquals("Reviews code", reviewer.get("description"));
      assertEquals(Arrays.asList("task-template"), reviewer.get("skills"));
      Map<String, Object> hook = JsonMaps.objects(JsonMaps.object(initialize, "hooks"), "PreToolUse").get(0);
      assertEquals("Bash", hook.get("matcher"));
      assertEquals(Arrays.asList("hook_0"), hook.get("hookCallbackIds"));
      assertTrue(client.getServerInfo().containsKey("commands"));

      String uuid = client.query("hello");
      Map<String, Object> user = transport.written.get(1);
      assertEquals(uuid, user.get("uuid"));
      assertFalse("no session id unless requested", user.containsKey("session_id"));
      List<Message> messages = new ArrayList<Message>();
      for (Message message : client.receiveResponse()) {
        messages.add(message);
      }
      assertEquals(3, messages.size());
      SystemMessage init = (SystemMessage) messages.get(0);
      assertTrue(init.isInit());
      assertEquals(Arrays.asList("Read", "ToolLoad"), init.getTools());
      List<ToolUseBlock> calls = ((AssistantMessage) messages.get(1)).getToolUses();
      ToolUseBlock use = calls.get(0);
      assertEquals("Read", use.getName());
      assertEquals("a", use.getInput().get("file_path"));
      assertEquals("ToolLoad", calls.get(1).getName());
      assertEquals(Arrays.asList("ListDir", "LSP"), calls.get(1).getInput().get("names"));
      ResultMessage result = (ResultMessage) messages.get(2);
      assertEquals("done", result.getResult());
      assertNull(result.getStopReason());
      assertEquals(1, result.getNumTurns());
      assertEquals(2, result.getNumRequests());
      assertEquals(Double.valueOf(0.5), result.getTotalCostUsd());
      assertEquals(Arrays.asList("[non-JSON stdout] not json"), stderr);
    }
  }

  private static ToolResultBlock parseToolResult(String id, String content, boolean isError) {
    Map<String, Object> block = JsonMaps.of("type", "tool_result", "tool_use_id", id,
        "content", content, "is_error", isError);
    UserMessage message = (UserMessage) Messages.parse(JsonMaps.of("type", "user",
        "message", JsonMaps.of("role", "user", "content", Arrays.asList(block))));
    return (ToolResultBlock) message.getContent().get(0);
  }

  @Test
  public void toolLoadResultRetainsStructuredContentAndLoadOrder() {
    List<String> names = Arrays.asList("LSP", "ListDir");
    String content = "Loaded LSP, ListDir. Available from the next request.";
    List<Map<String, Object>> tools = Arrays.asList(
        JsonMaps.of("name", "LSP", "input_schema", JsonMaps.of("type", "object")),
        JsonMaps.of("name", "ListDir", "input_schema", JsonMaps.of("type", "object")));
    String raw = Json.stringify(JsonMaps.of("success", true, "content", content,
        "loaded_tools", names, "already_available", Arrays.asList(), "tools", tools));

    ToolResultBlock block = parseToolResult("load-1", raw, false);
    Map<String, Object> result = Json.parseObject(block.getContentText());
    assertEquals("load-1", block.getToolUseId());
    assertFalse(block.isError());
    assertEquals(content, result.get("content"));
    assertEquals(names, result.get("loaded_tools"));
    assertEquals(tools, result.get("tools"));
  }

  @Test(timeout = 5000)
  public void resumedClientReceivesSavedSuggestionBeforeSubmittingATurn() throws InterruptedException {
    ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
      if ("initialize".equals(subtype(frame))) {
        assertEquals(Boolean.TRUE, JsonMaps.object(frame, "request").get("promptSuggestions"));
        cli.emit(success(frame, JsonMaps.of()));
        cli.emit(JsonMaps.of("type", "prompt_suggestion", "uuid", "event-1",
            "session_id", "s1", "suggestion", "run the tests"));
      }
    });
    AgentOptions options = new AgentOptions().resume("s1").includeRawFrames(true)
        .initializeField("promptSuggestions", true);
    try (AgentClient client = new AgentClient(options, transport)) {
      client.connect();
      Message suggestion = client.nextMessage(2, TimeUnit.SECONDS);
      assertTrue(suggestion instanceof RawMessage);
      assertEquals("prompt_suggestion", suggestion.getType());
      assertEquals("s1", suggestion.getSessionId());
      assertEquals("event-1", suggestion.getUuid());
      assertEquals("run the tests", suggestion.getRaw().get("suggestion"));
    }
  }

  @Test
  public void foregroundShellEventRetainsRawOutputAndErrorFlag() {
    String raw = Json.stringify(JsonMaps.of("exit_code", 0, "stdout", "hello\n", "stderr", "", "success", true));
    ToolResultBlock success = parseToolResult("bash-1", raw, false);
    assertEquals("bash-1", success.getToolUseId());
    assertFalse(success.isError());
    assertEquals(raw, success.getContentText());

    String error = "Error: " + Json.stringify(JsonMaps.of("exit_code", 7, "success", false));
    ToolResultBlock failed = parseToolResult("bash-2", error, true);
    assertTrue(failed.isError());
    assertEquals(error, failed.getContentText());
  }

  @Test
  public void taskGetPreservesCompactShellTextAndStructuredConsoleOutcomes() {
    String console = Json.stringify(JsonMaps.of("exit_code", 0, "cleanup_complete", true,
        "final_drain_complete", true));
    for (String output : Arrays.asList("hello\n", "(Completed with no output)", "Exit code: 7", console)) {
      boolean pty = output.equals(console);
      String status = output.equals("Exit code: 7") ? "failed" : "completed";
      String snapshot = Json.stringify(JsonMaps.of("task_id", "task-1", "status", status,
          "retrieval_status", "success", "metadata", pty ? JsonMaps.of("interaction", "pty") : JsonMaps.of(),
          "output", output, "result", output));
      ToolResultBlock block = parseToolResult("get-1", snapshot, false);
      Map<String, Object> task = Json.parseObject(block.getContentText());
      assertFalse(block.isError());
      assertEquals("get-1", block.getToolUseId());
      assertEquals(status, task.get("status"));
      assertEquals(output, task.get("output"));
      assertEquals(output, task.get("result"));
      if (pty) {
        assertEquals(Boolean.TRUE, Json.parseObject((String) task.get("output")).get("cleanup_complete"));
      }
    }
  }

  @Test(timeout = 5000)
  public void resourceAlertsAndContextResetsAreDeliveredAsRawFrames() {
    String details = "Check memory usage before starting another process.";
    ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
      if ("initialize".equals(subtype(frame))) {
        cli.emit(success(frame, JsonMaps.of()));
      } else if ("user".equals(frame.get("type"))) {
        cli.emit(JsonMaps.of("type", "resource_alert", "kind", "memory", "summary", "Low memory", "details", details));
        cli.emit(JsonMaps.of("type", "context_reset", "session_id", "s1", "boundary_id", "b1", "reason", "auto_compact"));
        cli.emit(JsonMaps.of("type", "result", "subtype", "success", "result", "done", "session_id", "s1"));
      }
    });
    try (AgentClient client = new AgentClient(new AgentOptions().includeRawFrames(true), transport)) {
      client.connect();
      client.query("continue");
      List<Message> events = new ArrayList<Message>();
      assertEquals("done", client.awaitResult(events::add).getResult());
      RawMessage alert = (RawMessage) events.get(0);
      assertEquals("resource_alert", alert.getType());
      assertEquals("memory", alert.getRaw().get("kind"));
      assertEquals(details, alert.getRaw().get("details"));
      RawMessage reset = (RawMessage) events.get(1);
      assertEquals("context_reset", reset.getType());
      assertEquals("s1", reset.getSessionId());
      assertEquals("b1", reset.getRaw().get("boundary_id"));
      assertEquals("auto_compact", reset.getRaw().get("reason"));
    }
  }

  @Test(timeout = 5000)
  public void manualCompactSendsUserTextAndReceivesTheCommandResult() {
    String command = "/compact Keep the API decisions";
    String report = "Compacted in 1s: 4 messages summarized; the original transcript remains in /history.";
    ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
      if ("initialize".equals(subtype(frame))) {
        cli.emit(success(frame, JsonMaps.of()));
      } else {
        assertEquals("user", frame.get("type"));
        Map<String, Object> message = JsonMaps.object(frame, "message");
        assertEquals("user", message.get("role"));
        assertEquals(command, message.get("content"));
        cli.emit(JsonMaps.of("type", "context_reset", "session_id", "s1", "boundary_id", "b1", "reason", "manual_compact"));
        cli.emit(JsonMaps.of("type", "compaction_notice", "message", report));
        cli.emit(JsonMaps.of("type", "result", "subtype", "success", "is_error", false,
            "result", report, "session_id", "s1", "num_requests", 0L));
      }
    });
    try (AgentClient client = new AgentClient(new AgentOptions().resume("s1"), transport)) {
      client.connect();
      client.query(command);
      ResultMessage result = client.awaitResult(null);
      assertEquals("success", result.getSubtype());
      assertFalse(result.isError());
      assertEquals("s1", result.getSessionId());
      assertEquals(report, result.getResult());
      assertEquals(0, result.getNumRequests());
    }
  }

  @Test(timeout = 5000)
  public void compactionWarningIsOptInAndTheTurnContinuesToItsResult() {
    String warning = "Automatic compaction failed: HTTP 429. Continuing with the existing context.";
    for (boolean includeRawFrames : new boolean[] {false, true}) {
      ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
        if ("initialize".equals(subtype(frame))) {
          cli.emit(success(frame, JsonMaps.of()));
        } else if ("user".equals(frame.get("type"))) {
          cli.emit(JsonMaps.of("type", "compaction_notice", "message", warning));
          cli.emit(JsonMaps.of("type", "result", "subtype", "success", "result", "done", "session_id", "s1"));
        }
      });
      try (AgentClient client = new AgentClient(new AgentOptions().includeRawFrames(includeRawFrames), transport)) {
        client.connect();
        client.query("continue");
        List<Message> events = new ArrayList<Message>();
        ResultMessage result = client.awaitResult(events::add);
        assertEquals(includeRawFrames ? 2 : 1, events.size());
        if (includeRawFrames) {
          RawMessage notice = (RawMessage) events.get(0);
          assertEquals("compaction_notice", notice.getType());
          assertEquals(warning, notice.getRaw().get("message"));
        }
        assertEquals(result, events.get(events.size() - 1));
        assertFalse(result.isError());
        assertEquals("done", result.getResult());
      }
    }
  }

  @Test(timeout = 5000)
  public void forwardsOptInAttemptNoticesAndReceivesAnotherTurnAfterStreamError() {
    for (boolean includeRawFrames : new boolean[] {false, true}) {
      ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
        if ("initialize".equals(subtype(frame))) {
          cli.emit(success(frame, JsonMaps.of()));
        } else if ("user".equals(frame.get("type"))) {
          String content = JsonMaps.string(JsonMaps.object(frame, "message"), "content");
          if ("stall".equals(content)) {
            cli.emit(JsonMaps.of("type", "request_attempt", "requestId", "r1", "outcome", "retry_wait"));
            cli.emit(JsonMaps.of("type", "request_attempt", "requestId", "r1", "outcome", "post_content_retry"));
            cli.emit(JsonMaps.of("type", "result", "subtype", "error_during_execution", "is_error", true,
                "stop_reason", "stream_error", "result", "partial", "session_id", "s1"));
          } else {
            cli.emit(JsonMaps.of("type", "result", "subtype", "success", "stop_reason", "stop",
                "result", "done", "session_id", "s1"));
          }
        }
      });
      try (AgentClient client = new AgentClient(new AgentOptions().includeRawFrames(includeRawFrames), transport)) {
        client.connect();
        client.query("stall");
        List<String> outcomes = new ArrayList<String>();
        ResultMessage failed = client.awaitResult(message -> {
          if (message instanceof RawMessage) {
            assertEquals("request_attempt", message.getType());
            assertEquals("r1", message.getRaw().get("requestId"));
            outcomes.add(JsonMaps.string(message.getRaw(), "outcome"));
          }
        });
        assertEquals(includeRawFrames ? Arrays.asList("retry_wait", "post_content_retry") : Arrays.asList(), outcomes);
        assertTrue(failed.isError());
        assertEquals("stream_error", failed.getStopReason());
        assertEquals("partial", failed.getResult());

        client.query("continue");
        ResultMessage completed = client.awaitResult(null);
        assertFalse(completed.isError());
        assertEquals("stop", completed.getStopReason());
        assertEquals("done", completed.getResult());
        assertEquals(failed.getSessionId(), completed.getSessionId());
      }
    }
  }

  @Test(timeout = 5000)
  public void httpPermissionCallbackReturnsOnlyTheSelectedScope() {
    List<String> offers = Arrays.asList("http_once", "http_session", "http_project", "http_user", "unknown");
    for (HttpScope choice : HttpScope.values()) {
      ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
        if ("initialize".equals(subtype(frame))) {
          cli.emit(success(frame, JsonMaps.of()));
        } else if ("user".equals(frame.get("type"))) {
          cli.emit(JsonMaps.of("type", "control_request", "request_id", "http", "request", JsonMaps.of(
              "subtype", "can_use_tool", "tool_name", "WebFetchHttp", "httpScopes", offers,
              "input", JsonMaps.of("origin", "http://example.test"))));
        } else if ("control_response".equals(frame.get("type"))) {
          cli.emit(JsonMaps.of("type", "result", "subtype", "success", "result", "done"));
        }
      });
      AgentOptions options = new AgentOptions().canUseTool((tool, input, context) -> {
        assertEquals("WebFetchHttp", tool);
        assertEquals(Arrays.asList(HttpScope.ONCE, HttpScope.SESSION, HttpScope.PROJECT, HttpScope.USER), context.getHttpScopes());
        return PermissionResult.allowHttp(choice);
      });
      try (AgentClient client = new AgentClient(options, transport)) {
        client.connect();
        client.query("fetch");
        client.awaitResult(null);
        Map<String, Object> reply = JsonMaps.object(transport.written.get(2), "response");
        assertEquals("http", reply.get("request_id"));
        assertEquals(JsonMaps.of("behavior", "allow", "httpScope", offers.get(choice.ordinal())), reply.get("response"));
      }
    }
  }

  @Test
  public void answersPermissionHookMcpAndElicitationRequestsFromTheCli() throws Exception {
    final CountDownLatch answered = new CountDownLatch(4);
    final List<Map<String, Object>> responses = new ArrayList<Map<String, Object>>();
    ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
      if ("initialize".equals(subtype(frame))) {
        cli.emit(success(frame, JsonMaps.of()));
        cli.emit(JsonMaps.of("type", "control_request", "request_id", "p1", "request", JsonMaps.of("subtype",
            "can_use_tool", "tool_name", "Write", "input", JsonMaps.of("file_path", "x"), "tool_use_id", "w1")));
        cli.emit(JsonMaps.of("type", "control_request", "request_id", "h1", "request", JsonMaps.of("subtype",
            "hook_callback", "callback_id", "hook_0", "input", JsonMaps.of("tool_name", "Bash"), "tool_use_id", "b1")));
        cli.emit(JsonMaps.of("type", "control_request", "request_id", "m1", "request", JsonMaps.of("subtype",
            "mcp_message", "server_name", "calc", "message", JsonMaps.of("jsonrpc", "2.0", "method", "notifications/initialized"))));
        cli.emit(JsonMaps.of("type", "control_request", "request_id", "e1", "request", JsonMaps.of("subtype", "elicitation")));
      } else if ("control_response".equals(frame.get("type"))) {
        synchronized (responses) {
          responses.add(JsonMaps.object(frame, "response"));
        }
        answered.countDown();
      }
    });
    AgentOptions options = new AgentOptions()
        .canUseTool((tool, input, context) -> "w1".equals(context.getToolUseId())
            ? PermissionResult.allow(JsonMaps.of("file_path", "y"))
            : PermissionResult.deny("unexpected"))
        .hook(HookEvent.PreToolUse, HookMatcher.all((input, id) -> JsonMaps.of("decision", "block", "reason", id)))
        .mcpServer(SdkMcpServer.of("calc", new SdkTool("add", "", null, arguments -> ToolResult.text("0"))));
    try (AgentClient client = new AgentClient(options, transport)) {
      client.connect();
      assertTrue(answered.await(5, TimeUnit.SECONDS));
    }
    Map<String, Map<String, Object>> byId = new java.util.HashMap<String, Map<String, Object>>();
    for (Map<String, Object> response : responses) {
      byId.put(JsonMaps.string(response, "request_id"), JsonMaps.object(response, "response"));
    }
    assertEquals(JsonMaps.of("behavior", "allow", "updatedInput", JsonMaps.of("file_path", "y")), byId.get("p1"));
    assertEquals(JsonMaps.of("decision", "block", "reason", "b1"), byId.get("h1"));
    assertTrue(byId.get("m1").containsKey("mcp_response"));
    assertEquals(JsonMaps.of("action", "cancel"), byId.get("e1"));
  }

  @Test
  public void controlErrorsAndEndedOutputFailPendingCalls() {
    ScriptedTransport transport = new ScriptedTransport((cli, frame) -> {
      if ("initialize".equals(subtype(frame))) {
        cli.emit(success(frame, JsonMaps.of()));
      } else if ("set_model".equals(subtype(frame))) {
        cli.emit(JsonMaps.of("type", "control_response", "response", JsonMaps.of("subtype", "error", "request_id",
            frame.get("request_id"), "error", "Control changes require an idle session")));
      } else if ("mcp_status".equals(subtype(frame))) {
        cli.endInput();
      }
    });
    try (AgentClient client = new AgentClient(new AgentOptions(), transport)) {
      client.connect();
      try {
        client.setModel("other");
        fail("error response must throw");
      } catch (AgentException expected) {
        assertTrue(expected.getMessage().contains("idle session"));
      }
      try {
        client.mcpStatus();
        fail("ended output must fail the pending request");
      } catch (AgentException expected) {
        assertTrue(expected.getMessage(), expected.getMessage().contains("ended"));
      }
      assertFalse(client.receiveMessages().iterator().hasNext());
    }
  }
}
