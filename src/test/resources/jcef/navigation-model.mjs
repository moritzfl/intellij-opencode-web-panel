import { createServer } from "node:http";
import { fileURLToPath } from "node:url";

const report = "Found: src/Other.kt:2 (sample.Widget)";
const fixture = [
  "[Existing file](src/Main.kt) · [Logging off](src/DisabledMiss.kt) · [Missing file](src/MissingFile.kt)",
  "",
  "Class reference: `sample.Widget`.",
].join("\n");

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
  const analysis = messages.some((message) =>
    message.role === "user" && JSON.stringify(message.content).includes("Diagnose one failed OpenCode Web Panel navigation action"),
  );
  const evidence = messages.some((message) =>
    message.role === "tool" && /Other\.kt[\s\S]*Line 2/.test(JSON.stringify(message.content)),
  );
  const allowed = tools.includes("glob")
    && tools.includes("grep")
    && tools.every((name) => ["glob", "grep", "invalid"].includes(name));
  const repository = messages
    .filter((message) => message.role === "user")
    .map((message) => JSON.stringify(message.content).match(/https:\/\/(?:github|gitlab)\.com\/[\w./-]+/)?.[0])
    .find(Boolean);
  const search = analysis && !evidence && allowed;
  const latestUser = [...messages].reverse().find((message) => message.role === "user");
  const latestContent = JSON.stringify(latestUser?.content ?? "");
  if (latestContent.includes("Reject notification fixture")) {
    response.writeHead(400, { "content-type": "application/json" });
    response.end(JSON.stringify({
      error: { message: "private fixture response", type: "invalid_request_error", code: "invalid_argument" },
    }));
    return;
  }
  const read = latestContent.includes("Read the permission fixture") && tools.includes("read") &&
    !messages.slice(messages.lastIndexOf(latestUser)).some(message => message.role === "tool");
  if (analysis) console.log(`analysis tools=${tools.join(",")} evidence=${evidence}`);
  const call = {
    id: "call_navigation_fixture",
    type: "function",
    function: read
      ? { name: "read", arguments: JSON.stringify({ filePath: fileURLToPath(new URL("./src/Main.kt", import.meta.url)) }) }
      : { name: "grep", arguments: JSON.stringify({ pattern: "class Widget", include: "*.kt" }) },
  };
  const recovering = latestContent.includes("Continue") && messages.some((message) =>
    message.role === "user" && JSON.stringify(message.content).includes("Hold recovery fixture"),
  );
  const content = recovering
    ? "Recovered fixture reply"
    : analysis
    ? evidence ? (repository ? `${report}\n\nRepository: ${repository}` : report) : `Diagnostic search permissions wrong: ${tools.join(",")}`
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
  const message = search || read
    ? { role: "assistant", content: null, tool_calls: [call] }
    : { role: "assistant", content };
  const common = { id: "chat-navigation-fixture", created: 1700000000, model: "fixture-model" };
  const usage = { prompt_tokens: 20, completion_tokens: 10, total_tokens: 30 };
  const finish = search || read ? "tool_calls" : "stop";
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
  const delta = search || read ? { role: "assistant", tool_calls: [{ index: 0, ...call }] } : message;
  response.write(chunk([{ index: 0, delta, finish_reason: null }]));
  response.write(chunk([{ index: 0, delta: {}, finish_reason: finish }]));
  response.end(chunk([], { usage }) + "data: [DONE]\n\n");
});

server.listen(Number(process.argv[2] ?? "0"), "127.0.0.1", () => {
  console.log(`fixture port=${server.address().port}`);
});
