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
  }
  return {
    info: { id: sessionID, slug: 'review-fixture', title: 'Review fixture', directory, version,
      time: { created, updated: created + 3000 } },
    messages,
  };
}
