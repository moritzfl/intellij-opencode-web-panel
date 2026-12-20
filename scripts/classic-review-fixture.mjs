// The 1.x API has no transcript import route. Load a native export in the isolated
// test home so the browser and session.diff see the same two user summaries.
export function classicReviewFixture(directory, version) {
  const sessionID = 'ses_compact_review';
  const created = Date.now() - 10000;
  const model = { providerID: 'fixture', modelID: 'test' };
  const messages = [];
  for (const turn of [1, 2]) {
    const time = created + turn * 1000;
    const user = `msg_review_${turn}_user`, assistant = `msg_review_${turn}_reply`;
    const diff = { file: 'src/Main.kt', status: 'modified', additions: 1, deletions: 1,
      patch: `--- a/src/Main.kt\n+++ b/src/Main.kt\n@@ -1 +1 @@\n-before\n+turn ${turn}\n` };
    messages.push({
      info: { sessionID, id: user, role: 'user', agent: 'build', time: { created: time },
        model, summary: { diffs: [diff] } },
      parts: [{ sessionID, messageID: user, id: `prt_prompt_${turn}`, type: 'text', text: `Review edit ${turn}` }],
    }, {
      info: { sessionID, id: assistant, role: 'assistant', parentID: user, mode: 'build', agent: 'build',
        ...model, path: { cwd: directory, root: directory }, time: { created: time + 1, completed: time + 2 },
        cost: 0, tokens: { input: 1, output: 1, reasoning: 0, cache: { read: 0, write: 0 } }, finish: 'stop' },
      parts: [{ sessionID, messageID: assistant, id: `prt_reply_${turn}`, type: 'text',
        text: `Edit ${turn}: see \`src/Main.kt\`:L1 and [README](README.md).` }],
    });
    if (turn !== 1) continue;
    // Classic edit/write titles can show a leading slash for workspace files.
    // apply_patch exposes its relative path and a separate absolute filePath.
    const calls = ['edit', 'write', 'apply_patch'].map((tool, i) => {
      const path = ['src/Main.kt', 'README.md', 'x\u202especial.md'][i];
      const filePath = `${directory}/${path}`;
      const patch = `--- a/${path}\n+++ b/${path}\n@@ -1 +1 @@\n-old\n+new\n`;
      const metadata = tool === 'apply_patch'
        ? { files: [{ filePath, relativePath: path, type: 'update', diff: patch, additions: 1, deletions: 1 }] }
        : { diff: patch, filediff: { file: filePath, patch, before: 'old', after: 'new', additions: 1, deletions: 1 },
          filepath: filePath };
      return {
        sessionID, messageID: assistant, id: `prt_tool_${i}`, type: 'tool', callID: `call_${i}`, tool,
        state: { status: 'completed', input: { filePath, oldString: 'old', newString: 'new', content: 'new' },
          metadata, output: 'Updated.', title: path, time: { start: time, end: time + 1 } },
      };
    });
    messages.at(-1).parts.unshift(...calls);
  }
  return {
    info: { id: sessionID, slug: 'review-fixture', title: 'Review fixture', directory, version,
      time: { created, updated: created + 3000 } },
    messages,
  };
}
