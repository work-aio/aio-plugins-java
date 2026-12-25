// Asks the app for things. Copy this file into a plugin of your own; it needs no change.

let last = 0;
const waiting = new Map();
const listeners = new Set();

addEventListener("message", ({ data, source }) => {
  if (source !== parent) return;
  if (data.event === "project") {
    for (const listener of listeners) listener(data.project);
    return;
  }
  const call = waiting.get(data.id);
  if (!call) return;
  waiting.delete(data.id);
  if ("error" in data) call.reject(new Error(data.error));
  else call.resolve(data.result);
});

function ask(method, params = {}) {
  return new Promise((resolve, reject) => {
    last += 1;
    waiting.set(last, { resolve, reject });
    // The page has no origin, and cannot know the one of the app.
    parent.postMessage({ id: last, method, params }, "*");
  });
}

/** `{ name }` of the project on screen, or null. */
export const project = () => ask("project");

/** Calls back with `{ name }` or null when the user goes to another project. */
export const onProject = (listener) => listeners.add(listener);

/** Runs a command of plugin.json. Resolves to `{ code, output, error }` when it has ended. */
export const run = (command, input = "") => ask("run", { command, input });

/** Runs a command of plugin.json in a tab of the project, with a text for `${input}`. Resolves when the tab is open. */
export const open = (command, input = "") => ask("open", { command, input });

/** What was saved under a key, or null. Values are texts. */
export const load = (key) => ask("get", { key });

/** Saves a text. Null removes it. */
export const save = (key, value) => ask("set", { key, value });
