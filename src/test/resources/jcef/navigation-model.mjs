import { createServer } from "node:http";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";

const report = "Found: src/Other.kt:2 (sample.Widget)";
const projectPath = process.argv[3];
const fixture = [
  "[Existing file](src/Main.kt) · [Logging off](src/DisabledMiss.kt) · [Missing file](src/MissingFile.kt)",
  "",
  "Class reference: `sample.Widget`.",
].join("\n");

function toolCall(name, args, id = "call_navigation_fixture") {
  return {
    id,
    type: "function",
    function: { name, arguments: JSON.stringify(args) },
  };
}

async function listIdeDirectory(tools, turn) {
  const calls = turn.flatMap(message => message.tool_calls ?? []);
  const results = turn.filter(message => message.role === "tool");
  if (calls.length !== results.length || calls.some((call, index) =>
    call.id !== `call_discover_${index}` || results[index].tool_call_id !== call.id
  )) return;
  const args = { projectPath, directoryPath: "mcp-fixture", maxDepth: 2 };
  if (tools.includes("idea_list_directory_tree")) return toolCall("idea_list_directory_tree", args);
  if (!tools.includes("execute")) return;

  // Early 2.x can report "connected" before Code Mode publishes the IDE tools. Only repeat
  // catalog discovery, never a directory listing, even when the tool result is missing.
  const path = "tools.idea.list_directory_tree";
  const result = JSON.stringify(results.at(-1)?.content ?? "");
  if (result.includes("directory tool ready")) {
    return toolCall("execute", { code: `return await ${path}(${JSON.stringify(args)})` });
  }
  if (calls.length >= 4 || (calls.length && !result.includes("directory tool pending"))) return;
  if (calls.length) await delay(150);
  const code = `return search({query: "${path}"}).items.some(item => item.path === "${path}")
    ? "directory tool ready" : "directory tool pending"`;
  return toolCall("execute", { code }, `call_discover_${calls.length}`);
}

const server = createServer(async (request, response) => {
  if (request.url !== "/v1/chat/completions") {
    response.writeHead(404).end();
    return;
  }
  let raw = "";
  for await (const chunk of request) raw += chunk;
  const body = JSON.parse(raw);
  const messages = body.messages ?? [];
  const tools = (body.tools ?? []).map((tool) => tool.function.name);
  // OpenAI Chat represents mid-turn catalog updates as user messages.
  const updatesOnly = text => /^(?:\s*<system-update>[^<]*<\/system-update>)+\s*$/.test(text);
  const latestUser = messages.findLast(message => {
    if (message.role !== "user") return false;
    return Array.isArray(message.content)
      ? message.content.some(part => !updatesOnly(part.text))
      : !updatesOnly(message.content);
  });
  const latestContent = JSON.stringify(latestUser?.content ?? "");
  if (latestContent.includes("Reject notification fixture")) {
    response.writeHead(400, { "content-type": "application/json" });
    response.end(JSON.stringify({
      error: { message: "private fixture response", type: "invalid_request_error", code: "invalid_argument" },
    }));
    return;
  }
  const turn = messages.slice(messages.lastIndexOf(latestUser) + 1);
  const result = turn.findLast(message => message.role === "tool");
  const analysis = latestContent.includes("Diagnose one failed OpenCode Web Panel navigation action");
  const allowed = tools.includes("glob")
    && tools.includes("grep")
    && tools.every((name) => ["glob", "grep", "invalid"].includes(name));
  // A failed or missing grep result is terminal, even when running offline.
  const searched = result || turn.some(message => message.tool_calls?.length);
  const search = analysis && !searched && allowed;
  const evidence = result?.tool_call_id === "call_diagnostic_grep" &&
    /Other\.kt[\s\S]*Line 2/.test(JSON.stringify(result.content));
  const searchFailure = searched
    ? "No matching line from grep. Check that ripgrep (rg) is on PATH for OpenCode 1.x."
    : `Unexpected search permissions: ${tools.join(",")}`;
  const repository = latestContent.match(/https:\/\/(?:github|gitlab)\.com\/[\w./-]+/)?.[0];
  const mcp = projectPath && latestContent.includes("Render navigation fixture");
  let call;
  if (mcp) {
    call = await listIdeDirectory(tools, turn);
    if (call?.id === "call_navigation_fixture") console.log(`MCP directory listing via ${call.function.name}`);
  } else if (latestContent.includes("Read the permission fixture") && tools.includes("read") && !result) {
    call = toolCall("read", { filePath: fileURLToPath(new URL("./src/Main.kt", import.meta.url)) });
  } else if (search) {
    call = toolCall("grep", { pattern: "class Widget", include: "*.kt" }, "call_diagnostic_grep");
  }
  const marker = mcp && result?.tool_call_id === "call_navigation_fixture"
    ? JSON.stringify(result.content ?? "").match(/\bocwp-ide-\d+\.txt\b/)?.[0]
    : undefined;
  if (mcp && !call && !marker) console.log(result ? "MCP marker missing" : "MCP tool unavailable");
  if (analysis) console.log(`analysis tools=${tools.join(",")} evidence=${evidence}`);
  if (analysis && !search && !evidence) console.log(`Diagnostic search failed: ${searchFailure}`);
  const recovering = latestContent.includes("Continue") && messages.some((message) =>
    message.role === "user" && JSON.stringify(message.content).includes("Hold recovery fixture"),
  );
  const content = recovering
    ? "Recovered fixture reply"
    : mcp
    ? `IDE tool result: ${marker ?? "unavailable"}\n\n${fixture}`
    : analysis
    ? evidence ? (repository ? `${report}\n\nRepository: ${repository}` : report) : searchFailure
    : latestContent.includes("Explain this JVM stack trace")
      ? "Stack trace explained: Main.kt:42"
      : latestContent.includes("Explain the selected code")
        ? "Selection explained: fun main() = Unit"
        : latestContent.includes("CUSTOM COMMAND FIXTURE") && latestContent.includes("\\nsecond argument")
          ? "Custom command completed"
          : latestContent.includes("GLOBAL COMMAND FIXTURE")
            ? "Global command completed"
            : latestContent.includes("JSON COMMAND FIXTURE")
              ? "Config command completed"
              : latestContent.includes("Render navigation fixture")
                ? (latestContent.includes("with mounted docs")
                    ? `${fixture}\n\n[Mounted file](/home/agent/ocwp-docs/Mounted.txt)`
                    : fixture)
                : "Navigation fixture";
  const message = call
    ? { role: "assistant", content: null, tool_calls: [call] }
    : { role: "assistant", content };
  const common = { id: "chat-navigation-fixture", created: 1700000000, model: "fixture-model" };
  const usage = { prompt_tokens: 20, completion_tokens: 10, total_tokens: 30 };
  const finish = call ? "tool_calls" : "stop";
  if (!body.stream) {
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({
      ...common,
      object: "chat.completion",
      choices: [{ index: 0, message, finish_reason: finish }],
      usage,
    }));
    return;
  }
  response.writeHead(200, { "content-type": "text/event-stream" });
  const chunk = (choices, extra = {}) =>
    `data: ${JSON.stringify({ ...common, object: "chat.completion.chunk", choices, ...extra })}\n\n`;
  if (!recovering && latestContent.includes("Hold recovery fixture")) {
    response.write(chunk([{ index: 0, delta: { role: "assistant", content: "Partial fixture reply" }, finish_reason: null }]));
    console.log("holding recovery request");
    return; // Stay in flight until the test stops this turn or closes its isolated server.
  }
  const delta = call ? { role: "assistant", tool_calls: [{ index: 0, ...call }] } : message;
  response.write(chunk([{ index: 0, delta, finish_reason: null }]));
  response.write(chunk([{ index: 0, delta: {}, finish_reason: finish }]));
  response.end(chunk([], { usage }) + "data: [DONE]\n\n");
});

server.listen(Number(process.argv[2] ?? "0"), "127.0.0.1", () => {
  console.log(`fixture port=${server.address().port}`);
});
