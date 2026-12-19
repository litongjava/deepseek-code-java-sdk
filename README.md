# agent-cli-sdk

用 Java 驱动 Agent CLI 的 SDK。SDK 通过子进程启动 CLI，在 stdin/stdout 上使用 stream-json 控制协议（NDJSON）通信，提供：

- 一次性查询与长连接会话（多轮对话、排队消息、中断）
- 类型化消息：`SystemMessage`、`AssistantMessage`、`UserMessage`、`ResultMessage`、`StreamEvent`
- 工具权限回调 `CanUseTool`，可改写工具输入、附带权限规则更新
- Hook 回调（`PreToolUse`、`PostToolUse`、`UserPromptSubmit` 等）
- 进程内 MCP 服务器：在 JVM 里实现工具，Agent 以 `mcp__<server>__<tool>` 调用
- 子 Agent 定义、结构化输出（JSON Schema）、部分消息流
- 会话控制：切换模型 / 权限模式、思考预算、MCP 状态与开关、上下文用量、设置查询、文件回退、停止后台任务、取消排队消息

SDK 不依赖任何第三方库，支持 Java 8 及以上版本。SDK 不绑定具体的 CLI：任何实现了 stream-json 控制协议的可执行文件都可以使用，路径通过 `AgentOptions.cliPath(...)` 或环境变量 `AGENT_CLI_PATH` 指定。

## 安装

```xml
<dependency>
  <groupId>nexus.io</groupId>
  <artifactId>agent-cli-sdk</artifactId>
  <version>1.0.0</version>
</dependency>
```

本地构建见 `build.txt`：

```bash
mvn clean install -DskipTests -Dgpg.skip
```

## 选择提供商与模型

CLI 可以同时保存多个提供商。用 `provider(...)` 指定提供商，用 `model(...)` 指定模型；只写模型 ID 而它在多个提供商下都存在时，CLI 会报 `Model exists in several providers`。也可以把两者写成 `provider::model`。

```java
AgentOptions options = new AgentOptions()
    .cliPath("dcl")
    .provider("opencode-go")
    .model("deepseek-v4.1-flash");
```

OpenCode Go 的模型分属四种协议，同一个提供商就能覆盖，切换模型即可，不需要改地址：

- `deepseek-v4.1-flash`：Chat Completions
- `grok-4.7`：Responses
- `minimax-m3`：Messages
- `gemini-4-argon`：Gemini

提供商需要先在 CLI 里保存，例如运行 `/provider add opencode-go`，或首次启动时选择 OpenCode Go。SDK 启动的子进程继承当前 JVM 的环境变量，因此在启动 JVM 前设置 `OPENCODE_API_KEY` 即可；需要从别处注入时用 `env("OPENCODE_API_KEY", key)`。

## 一次性查询

```java
import java.io.File;

import nexus.io.agent.sdk.Agent;
import nexus.io.agent.sdk.AgentOptions;
import nexus.io.agent.sdk.PermissionMode;
import nexus.io.agent.sdk.message.AssistantMessage;
import nexus.io.agent.sdk.message.ResultMessage;

public class QuickStart {
  public static void main(String[] args) {
    AgentOptions options = new AgentOptions()
        .cliPath("/usr/local/bin/my-agent")
        .cwd(new File("/path/to/project"))
        .permissionMode(PermissionMode.ACCEPT_EDITS)
        .allowedTools("Read", "Grep", "Glob");

    ResultMessage result = Agent.query("总结 README.md 的内容", options, message -> {
      if (message instanceof AssistantMessage) {
        System.out.print(((AssistantMessage) message).getText());
      }
    });
    System.out.println();
    System.out.println("结果: " + result.getResult());
    System.out.println("模型请求次数: " + result.getNumRequests() + "，费用(USD): " + result.getTotalCostUsd());
  }
}
```

## 多轮会话

`AgentClient` 保持一个 CLI 进程，可以连续提问，也可以在回合进行中查询状态或中断。

```java
import nexus.io.agent.sdk.AgentClient;
import nexus.io.agent.sdk.AgentOptions;
import nexus.io.agent.sdk.message.Message;
import nexus.io.agent.sdk.message.ResultMessage;
import nexus.io.agent.sdk.message.SystemMessage;

public class Conversation {
  public static void main(String[] args) {
    AgentOptions options = new AgentOptions().cliPath("/usr/local/bin/my-agent");
    try (AgentClient client = new AgentClient(options)) {
      client.connect();

      client.query("项目使用什么构建工具？");
      for (Message message : client.receiveResponse()) {
        if (message instanceof SystemMessage && ((SystemMessage) message).isInit()) {
          System.out.println("会话: " + message.getSessionId() + "，模型: " + ((SystemMessage) message).getModel());
        }
        if (message instanceof ResultMessage) {
          System.out.println(((ResultMessage) message).getResult());
        }
      }

      client.query("列出构建命令");
      ResultMessage second = client.awaitResult(null);
      System.out.println(second.getResult());
      System.out.println("上下文: " + client.getContextUsage().get("totalTokens") + " tokens");
    }
  }
}
```

`receiveResponse()` 返回到下一条 `ResultMessage`（含）为止的消息；`receiveMessages()` 返回直到 CLI 结束的全部消息；`awaitResult(consumer)` 把每条消息交给回调并返回结果。

接收 dcl 的输入建议时，同时设置 `initializeField("promptSuggestions", true)` 和 `includeRawFrames(true)`。有可用建议时，`RawMessage.getType()` 为 `prompt_suggestion`，`getRaw().get("suggestion")` 是建议文本，`getSessionId()` 标识会话。建议可在本轮 `result` 之后到达；在长连接上用 `nextMessage(...)` 或 `receiveMessages()` 继续读取。恢复时 dcl 可再次发送尚有效的建议，无需发起新的模型请求。

使用 `includeRawFrames(true)` 时，`RawMessage.getType()` 也可返回 `resource_alert`。从 `getRaw()` 读取 `kind`、`summary` 和 `details`。

收到 `compaction_notice` 类型的 `RawMessage` 时，用 `getRaw().get("message")` 读取提示文字。自动压缩失败而本轮仍能继续时，可以把警告显示给用户，然后继续读取到 `ResultMessage`。上下文实际重置时另有 `context_reset` 帧。

用 dcl 手动压缩已有历史的会话时，等上一轮结束，再用同一个 `AgentClient` 发送 `/compact`。命令后可以写明希望摘要保留的内容：

```java
client.query("/compact 保留接口设计的决定");
ResultMessage compact = client.awaitResult(null);
if (compact.isError()) {
  System.err.println(compact.getError());
} else {
  System.out.println(compact.getResult());
}
```

成功时 `getNumRequests()` 为 `0`，`getResult()` 包含压缩报告。开启 `includeRawFrames(true)` 后，回调还可在最终结果前收到 `reason` 为 `manual_compact` 的 `context_reset` 和 `compaction_notice`。摘要生成失败时，`getError()` 给出原因，原有历史仍可使用。

## 查询已保存的会话历史

使用 dcl 时，会话 ID 可从 `SystemMessage` 或 `ResultMessage` 的 `getSessionId()` 取得。恢复或交接会话会沿用保存的提供商和模型，需要切换时再显式指定模型。

在与 SDK 子进程相同的数据目录下，用 `dcl sessions list` 查看已保存会话，用 `dcl sessions export <id> --output session.jsonl` 导出其中一个。自定义目录时，两条命令都加上相同的 `--data-dir`。dcl 用 `global.db` 保存清单，用 `data/sessions/<storage_key>/session.db` 保存各会话历史。升级前的 `deepseek_code.db` 仍供旧版读取，新布局从空清单开始。导出文件是带 `header` 和校验记录 `end` 的 v1 JSONL 快照，需与实时 stream-json 消息分开读取。

需要找回压缩前的路径、决定或报错时，dcl 的 SDK 持久会话也可使用 `ContextSearch`。模型先用 `ToolLoad` 加载 `{"names":["ContextSearch"]}`，再查询当前会话。应用可从返回的摘录中读取 `message_id` 和可用的 `tool_call_id`，定位原始记录。

## 读取 Shell 任务结果

dcl 在 stream-json 的 `user` 消息里发送 `tool_result` 块。通过 `ToolResultBlock.getToolUseId()` 与之前的 `ToolUseBlock.getId()` 关联，按调用的工具名选择解析方式。前台 `Bash` 成功时，SDK 通常收到含 `stdout`、`stderr` 和 `exit_code` 的原始 JSON 文本。模型下一次请求收到的则是精简文本，例如只含标准输出，或静默成功时的 `(Completed with no output)`。长命令的模型预览可能附带 `Omitted output:`，SDK 应按原始结果字段读取。`Bash`、Shell 的 `TaskGet` 及 `Monitor` 的长 Base64 在模型上下文中显示为含文件路径和行号的占位符；Java 端仍按相应工具原有的结果格式读取，无需解析占位符。调用失败时先检查 `isError()`，正文可能带有 `Error: ` 前缀。

下面的方法处理已按 ID 确认为 `TaskGet` 的普通受管 Shell 快照。查询调用成功仍可能查到失败的任务，应读取快照的 `status`。已结束任务的 `output` 和 `result` 保留命令输出和必要状态；成功时无需匹配 `Exit code: 0`。

```java
import java.util.Map;
import nexus.io.agent.sdk.json.Json;
import nexus.io.agent.sdk.message.ToolResultBlock;

class ShellTasks {
  static void showSnapshot(ToolResultBlock block) {
    if (block.isError()) {
      System.err.println(block.getContentText());
      return;
    }
    Map<String, Object> task = Json.parseObject(block.getContentText());
    System.out.println(task.get("task_id") + " " + task.get("status"));
    if (task.get("output") instanceof String) {
      System.out.print(task.get("output"));
    }
  }
}
```

对于 Linux PTY 或 Windows ConPTY 任务，`metadata.interaction` 为 `pty`。其终态 `output` / `result` 是 JSON 字符串，如需退出码或清理状态，可以再解析该字符串。普通 Shell 的输出即使命令恰好打印了 JSON，也按命令正文处理。

## 工具权限

不设置 `canUseTool` 时，所有需要确认的工具调用都会被拒绝。

```java
import java.util.Map;

import nexus.io.agent.sdk.AgentOptions;
import nexus.io.agent.sdk.PermissionMode;
import nexus.io.agent.sdk.permission.CanUseTool;
import nexus.io.agent.sdk.permission.PermissionResult;
import nexus.io.agent.sdk.permission.ToolPermissionContext;

public class Permissions {
  public static AgentOptions options() {
    CanUseTool policy = (String toolName, Map<String, Object> input, ToolPermissionContext context) -> {
      if ("Bash".equals(toolName) && String.valueOf(input.get("command")).contains("rm -rf")) {
        return PermissionResult.deny("禁止删除目录");
      }
      if ("Write".equals(toolName)) {
        // 允许，并采纳 CLI 建议的会话规则，之后同类写入不再询问
        return PermissionResult.allow(input, context.getSuggestions());
      }
      return PermissionResult.allow();
    };
    return new AgentOptions()
        .cliPath("/usr/local/bin/my-agent")
        .permissionMode(PermissionMode.DEFAULT)
        .canUseTool(policy);
  }
}
```

`PermissionResult.allow(updatedInput)` 可以改写工具输入；`denyAndInterrupt(message)` 拒绝并结束整个回合。

明文 HTTP 请求使用单独的 `WebFetchHttp` 确认。回调可向用户展示 `input.get("url")` 和 `input.get("origin")`，并用 `context.getHttpScopes()` 获取 CLI 提供的选项。用户选定后，返回 `PermissionResult.allowHttp(scope)`；普通 `allow()` 不会批准明文 HTTP。`HttpScope.ONCE` 只允许本次请求；`SESSION`、`PROJECT`、`USER` 分别允许当前会话、当前项目或当前用户跨项目访问同一来源。若用户拒绝或没有可用选项，返回 `PermissionResult.deny(message)`。

## Hook

```java
import java.util.Map;

import nexus.io.agent.sdk.AgentOptions;
import nexus.io.agent.sdk.hook.HookEvent;
import nexus.io.agent.sdk.hook.HookMatcher;
import nexus.io.agent.sdk.json.JsonMaps;

public class Hooks {
  public static AgentOptions options() {
    return new AgentOptions()
        .cliPath("/usr/local/bin/my-agent")
        .hook(HookEvent.PreToolUse, HookMatcher.of("Bash", (Map<String, Object> input, String toolUseId) -> {
          Map<String, Object> toolInput = JsonMaps.object(input, "tool_input");
          if (String.valueOf(toolInput.get("command")).startsWith("git push")) {
            return JsonMaps.of("hookSpecificOutput", JsonMaps.of(
                "hookEventName", "PreToolUse",
                "permissionDecision", "deny",
                "permissionDecisionReason", "推送需要人工确认"));
          }
          return JsonMaps.of();
        }).withTimeout(30))
        .hook(HookEvent.PostToolUse, HookMatcher.all((input, toolUseId) -> {
          System.out.println("工具完成: " + input.get("tool_name"));
          return JsonMaps.of();
        }));
  }
}
```

## 进程内 MCP 工具

```java
import java.util.Arrays;

import nexus.io.agent.sdk.Agent;
import nexus.io.agent.sdk.AgentOptions;
import nexus.io.agent.sdk.PermissionMode;
import nexus.io.agent.sdk.json.JsonMaps;
import nexus.io.agent.sdk.mcp.SdkMcpServer;
import nexus.io.agent.sdk.mcp.SdkTool;
import nexus.io.agent.sdk.mcp.ToolResult;
import nexus.io.agent.sdk.message.ResultMessage;

public class InProcessTools {
  public static void main(String[] args) {
    SdkTool weather = new SdkTool("weather", "查询城市天气",
        JsonMaps.of("type", "object",
            "properties", JsonMaps.of("city", JsonMaps.of("type", "string")),
            "required", Arrays.asList("city")),
        arguments -> ToolResult.text(arguments.get("city") + "：晴，22°C"));

    AgentOptions options = new AgentOptions()
        .cliPath("/usr/local/bin/my-agent")
        .permissionMode(PermissionMode.BYPASS_PERMISSIONS)
        .mcpServer(SdkMcpServer.of("tools", weather));

    ResultMessage result = Agent.query("上海天气怎么样？", options, null);
    System.out.println(result.getResult());
  }
}
```

工具抛出的异常会作为 `isError` 结果返回给 Agent，不会中断会话。

使用 dcl 时，`SystemMessage.getTools()` 返回初始化消息中的工具名称清单。默认从第一次模型请求起便可直接使用 `TodoRead` 和 `TodoWrite`，按需目录中没有这两项。文件记忆通过普通文件工具维护；工具清单已移除 `memory_search` 和 `memory_ingest`。模型按需加载工具时，`ToolUseBlock.getName()` 返回 `ToolLoad`，`getInput().get("names")` 保留完整名称的数组，例如 `["ListDir","LSP"]`。名称区分大小写；若有未知或不可用的名称，dcl 在对应的 `tool_result` 中报告，整批都不会新增加载的工具。成功加载的新工具从下一次模型请求开始，按加载顺序追加在常驻工具之后。模型只看到一行确认，例如 `Loaded ListDir, LSP. Available from the next request.`。SDK 的 `ToolResultBlock.getContentText()` 仍保留结构化 JSON 文本；应用可按调用 ID 关联结果，再读取 `content`、`loaded_tools`、`already_available` 和 `tools`。

## 子 Agent 与结构化输出

```java
import java.util.Arrays;

import nexus.io.agent.sdk.Agent;
import nexus.io.agent.sdk.AgentDefinition;
import nexus.io.agent.sdk.AgentOptions;
import nexus.io.agent.sdk.json.JsonMaps;
import nexus.io.agent.sdk.message.ResultMessage;

public class Structured {
  public static void main(String[] args) {
    AgentOptions options = new AgentOptions()
        .cliPath("/usr/local/bin/my-agent")
        .agent("reviewer", new AgentDefinition("审查代码改动", "你是严格的代码审查员。")
            .tools(Arrays.asList("Read", "Grep")))
        .jsonSchema(JsonMaps.of("type", "object",
            "properties", JsonMaps.of("issues", JsonMaps.of("type", "integer")),
            "required", Arrays.asList("issues")));

    ResultMessage result = Agent.query("审查 src 目录并统计问题数量", options, null);
    System.out.println(result.getStructuredOutput());
  }
}
```

如果子代理还要向队员分派工作，可以在其定义里设置 `skills`。使用 dcl 时，下面的定义让协调代理在启动时就得到内置技能 `task-template` 的正文，用来写清问题、具体改动、验证方法和报告要求：

```java
AgentDefinition coordinator = new AgentDefinition("向队员分派工作", "为每位队员写明任务和验收条件。")
    .set("skills", Arrays.asList("task-template"));
AgentOptions options = new AgentOptions().cliPath("dcl").agent("coordinator", coordinator);
```

该字段随 `initialize` 的 `agents.coordinator.skills` 发送，预加载作用于这个子代理。要在普通交互会话中也能调用模板，可用 `dcl skills state task-template user` 启用。

## 会话控制

- `interrupt()`：中断正在运行的回合
- `setPermissionMode(mode)`：切换权限模式（回合中也可调用）
- `setModel(model)`：切换后续回合的模型（需空闲）
- `setMaxThinkingTokens(n)`：设置思考预算，`null` 恢复默认，`0` 关闭
- `mcpStatus()` / `mcpToggle()` / `mcpReconnect()`：MCP 服务器状态、启停、重连
- `getContextUsage()`：上下文窗口用量
- `getSettings()` / `applyFlagSettings()`：读取合并后的设置；应用会话级设置
- `rewindFiles(uuid, dryRun)`：回退某条用户消息之后的文件改动；`query` 返回的就是该 uuid
- `cancelQueuedMessage(uuid)`：取消尚未开始的排队消息
- `stopTask(id)`：停止后台任务
- `reloadPlugins()`：在空闲时刷新当前连接的插件，返回 `commands`、`agents`、`plugins` 和 `mcpServers` 等字段
- `control(request)`：发送任意控制请求

安装或修改 dcl 的 MCP 服务、插件和技能后，可以在同一连接上发起下一轮请求。等当前回合返回 `ResultMessage` 后再调用 `mcpToggle()`、`mcpReconnect()` 或 `reloadPlugins()`；执行中请求变更会收到控制错误，Java 端抛出 `AgentException`。

使用 dcl 时，调用 `interrupt()` 后继续读取当前回合的 `ResultMessage`，再发送下一轮。`interrupt()` 发送协议控制请求。直接给 dcl 子进程发送 `SIGINT` 时，被当前回合处理的信号只取消该回合，空闲时收到的信号则可能结束进程。

## dcl 流式超时与重试

dcl 在 CLI 工作目录的 `config/orchestration.toml` 读取 `[http]` 设置。用 `cwd(...)` 指定 CLI 的工作目录。`request_timeout_secs` 默认 `300`，表示流式读取的空闲时限，覆盖等待响应头和读取正文，必须是正整数。`post_content_timeout_recovery` 默认 `false`。开启后，符合条件的 Chat Completions 请求可在内容后空闲超时时重新请求当前未提交的模型步骤，每轮最多一次。启用期间，该步骤的文字与思考在步骤结束时才显示。正文在已有内容后提前结束（EOF）不会触发这项恢复。响应如果在产生内容前就结束，符合条件时仍可按常规规则在尝试额度内重试。

将 `includeRawFrames(true)` 加到选项后，`awaitResult(...)` 的回调可收到类型为 `request_attempt` 的 `RawMessage`。`retry_wait` 表示正在等待常规重试，例如收到 HTTP 503 后等待重连，`requestId` 是同一请求各次常规尝试共用的 ID。`post_content_retry` 表示即将重新请求当前尚未提交的模型步骤，`requestId` 是将被替换的原超时请求的 ID。

回合结束时读取 `ResultMessage`。以 dcl 的 Chat Completions 请求为例，等待响应头超时导致本轮失败时，`getStopReason()` 返回 `error`。如果在收到内容后因正文读取超时而失败，`getStopReason()` 可返回 `stream_error`，`getResult()` 可保留部分回复。两种失败的 `isError()` 都为 `true`，多轮会话仍可发送下一条消息。`getStopReason()` 读取 CLI 提供的 `stop_reason`，字段为 `null` 或省略时返回 `null`。

```java
AgentOptions options = new AgentOptions().cliPath("dcl").includeRawFrames(true);
ResultMessage result = Agent.query("解释这个模块", options, message -> {
  if ("request_attempt".equals(message.getType()) && message.getRaw().get("message") != null) {
    System.out.println(message.getRaw().get("message"));
  }
});
if (result.isError()) {
  System.err.println(result.getStopReason());
}
```

## 其它选项

- `includePartialMessages(true)`：接收 `StreamEvent`，`getTextDelta()` 取增量文本，适合打字机效果。
- `provider("opencode-go")`：选择已保存的提供商；与 `model(...)` 一起使用。
- `extraArg("flag", "value")`：传递 SDK 未建模的 CLI 参数（不带前导 `--`）。
- `env(name, value)`：为 CLI 进程设置环境变量。
- `stderr(consumer)`：接收 CLI 的 stderr 输出。
- `resume(sessionId)` / `continueConversation(true)` / `forkSession(true)`：恢复或分叉会话。
- `initializeField(name, value)`：向 `initialize` 请求添加字段，例如 `promptSuggestions`。

使用 Linux dcl 的本地协调时，在 CLI 数据目录的 `config/settings.json` 中加入 `localCoordination` 对象：

```json
{
  "localCoordination": { "enabled": true }
}
```

自定义协调目录可用 `extraArg("coordination-dir", path)` 或 `env("DEEPSEEK_CODE_COORDINATION_DIR", path)` 传给 CLI。在终端运行 `dcl sessions live --json` 可查看同一个协调目录中的登记。

## 测试

```bash
mvn test -Dgpg.skip
```

`CliEndToEndTest` 在 JVM 内启动一个 OpenAI 兼容的模拟模型，驱动真实 CLI 完成 MCP 工具、权限、Hook 与控制请求的完整流程。设置以下环境变量后启用：

- `AGENT_CLI_PATH`：CLI 路径
- `AGENT_CLI_MOCK_ARGS`：让 CLI 连接模拟模型的参数，`{url}` 替换为模拟服务地址，`{data}` 替换为临时数据目录

## 许可

Apache License 2.0
