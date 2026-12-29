import { onProject, open, project, run } from "./bridge.js";

const LETTERS = { spring: "S", quarkus: "Q", tomcat: "T", java: "J", junit: "U", maven: "M" };
const SVG = "http://www.w3.org/2000/svg";

const at = (id) => document.getElementById(id);
const wait = (time) => new Promise((resolve) => setTimeout(resolve, time));
/** What was found out about the project on screen, and the text that told it. */
let found = null;
let told = "";
let jdks = [];
/** Counts the projects that were on screen. An answer to an earlier one is of no use any more. */
let turn = 0;
/** What is still being saved: nothing must start before. */
let saving = Promise.resolve();
/** The configuration that the buttons are for. Null for the one that fits best. */
let chosen = null;
/** The one whose fields are shown. */
let edited = null;
/** What runs, by the id of its configuration, with its name. */
let running = new Map();
/** What was started or stopped just now, by the same id, with what is told until that is seen. */
const pending = new Map();
let watching = false;
/** Counts the downloads that were started. */
let downloads = 0;

function make(tag, properties = {}, ...children) {
  const element = Object.assign(document.createElement(tag), properties);
  // As text, never as HTML: names come from files that somebody else may have written.
  element.append(...children);
  return element;
}

function icon(name) {
  const svg = document.createElementNS(SVG, "svg");
  svg.setAttribute("class", "icon");
  svg.setAttribute("aria-hidden", "true");
  const use = document.createElementNS(SVG, "use");
  use.setAttribute("href", `#icon-${name}`);
  svg.append(use);
  return svg;
}

function iconButton(name, title, onclick) {
  const button = make("button", { type: "button", className: "small", title, onclick }, icon(name));
  button.setAttribute("aria-label", title);
  return button;
}

function say(id, message, isError = false) {
  at(id).textContent = message;
  at(id).classList.toggle("error", isError);
}

/** Runs a command in the background and gives what it printed. */
async function task(command, input) {
  const { code, output, error } = await run(command, input);
  if (code !== 0) throw new Error(error.trim() || "It was stopped.");
  return output;
}

/** For what the user started: tells when it did not work. */
const attempt = (action) => async (...values) => {
  const mine = turn;
  try {
    await action(...values);
  } catch (problem) {
    if (mine === turn) say("status", problem.message, true);
  }
};

// ---------- starting and stopping ----------

const configOf = (id) => found.configs.find((config) => config.id === id);
/** What the buttons are for. It can also be something that was started from a menu. */
const current = () => configOf(chosen) ?? (running.has(chosen) ? { id: chosen, name: running.get(chosen), title: "", module: "", own: {} } : configOf(found.smart));

const start = attempt(async (isDebug) => {
  const mine = turn;
  const { id } = current();
  pending.set(id, "Starting…");
  drawControl();
  try {
    await saving;
    // It would start in the project that is on screen now.
    if (mine !== turn) return;
    if (!isDebug) await open("run", id);
    else {
      // So that jdb waits for this one, and not for another one that is still there.
      const nonce = crypto.getRandomValues(new Uint32Array(2)).join("-");
      await open("debug", `${id}\t${nonce}`);
      await open("attach", nonce);
    }
    // It is not known at once. When it never is, the tab tells why.
    for (let time = 0; time < 15 && mine === turn && !running.has(id); time += 1) {
      await wait(1000);
      if (mine === turn) await look();
    }
  } finally {
    if (mine === turn) settle(id);
  }
});

const stop = attempt(async () => {
  const mine = turn;
  const { id } = current();
  pending.set(id, "Stopping…");
  drawControl();
  try {
    await task("stop", id);
    if (mine === turn) await look();
  } finally {
    if (mine === turn) settle(id);
  }
});

function settle(id) {
  pending.delete(id);
  drawControl();
  if (!isTyping()) drawLists();
  void watch();
}

/** Sees what runs. */
async function look() {
  const mine = turn;
  const list = (await task("running")).split("\n").filter(Boolean).map((line) => line.split("\t"));
  if (mine !== turn) return;
  const before = JSON.stringify([...running]);
  running = new Map(list.map(([id, title]) => [id, title]));
  if (!found || JSON.stringify([...running]) === before) return;
  drawControl();
  if (!isTyping()) drawLists();
}

/** Keeps seeing it while something runs, as nobody tells when it has ended. */
async function watch() {
  if (watching) return;
  watching = true;
  try {
    while (running.size) {
      await wait(2500);
      // Nobody sees it when another panel is shown.
      if (document.documentElement.clientWidth) await look();
    }
  } catch {
    // It is looked at again when the mouse is back.
  } finally {
    watching = false;
  }
}

function choose(change) {
  const mine = turn;
  told = "";
  const saved = saving.catch(() => {}).then(() => {
    // The app would save it for the project that is on screen now.
    if (mine !== turn) throw new Error("The project was changed meanwhile.");
    return task("choose", JSON.stringify(change));
  });
  saving = saved;
  void saved.then(refresh).catch(async (problem) => {
    // What waits for it does not start. After that the buttons are of use again, with what is really saved.
    if (saving === saved) saving = Promise.resolve();
    if (mine !== turn) return;
    told = "";
    await refresh().catch(() => {});
    if (mine === turn) say("status", problem.message, true);
  });
}

// ---------- drawing ----------

function field(config, name, label, { placeholder = "", choices = [] } = {}) {
  const id = `field-${name}`;
  const input = make("input", { id, type: "text", value: config.own[name] ?? "", placeholder, spellcheck: false, autocomplete: "off" });
  // An empty field means what was there before, as its hint says.
  input.onchange = () => choose({ config: config.id, [name]: input.value.trim() || null });
  const parts = [make("label", { htmlFor: id }, label), input];
  if (choices.length) {
    input.setAttribute("list", `${id}-choices`);
    parts.push(make("datalist", { id: `${id}-choices` }, ...choices.map((value) => make("option", { value }))));
  }
  return parts;
}

function fields(config) {
  const { type, hidden, own } = config;
  const kept = (what) => (hidden.includes(what) ? "Set in IntelliJ IDEA" : "");
  const parts = [];
  if (["spring", "quarkus", "tomcat"].includes(type)) {
    parts.push(...field(config, "profiles", type === "quarkus" ? "Profile of Quarkus" : "Spring profiles", { placeholder: config.profile, choices: config.choices }));
  }
  if (type !== "maven") parts.push(...field(config, "vm", "VM options", { placeholder: kept("VM options") }));
  if (["spring", "quarkus", "java"].includes(type)) parts.push(...field(config, "arguments", "Arguments", { placeholder: kept("arguments") }));
  if (type !== "maven" && config.module) parts.push(...field(config, "maven", "Maven profiles"));
  const variables = hidden.find((what) => what.includes("variable"));
  if (variables) parts.push(make("p", { className: "hint" }, `${variables} from IntelliJ IDEA`));
  if (Object.values(own).some((value) => value !== null)) {
    parts.push(
      make("button", { type: "button", onclick: () => choose({ config: config.id, profiles: null, vm: null, arguments: null, maven: null }) }, "Use what was there before"),
    );
  }
  return make("div", { className: "edit" }, ...(parts.length ? parts : [make("p", { className: "hint" }, "There is nothing to change here.")]));
}

/** What is told behind the name. */
function detailOf(config) {
  const profile = config.own.profiles ?? config.profile;
  return [config.module, profile].filter((text) => text && text !== config.name).join(" · ");
}

/** Choosing is all that a row does: what starts and stops is above, once for all. */
function configItem(config) {
  const isChosen = current()?.id === config.id;
  const isOpen = edited === config.id;
  const text = make(
    "button",
    { type: "button", className: "text", title: `${config.title}${config.intellij ? ", from IntelliJ IDEA" : ""}` },
    make("span", { className: "name" }, config.name),
    make("span", { className: "detail" }, ` ${detailOf(config)}`),
  );
  text.setAttribute("aria-pressed", String(isChosen));
  text.onclick = () => {
    chosen = config.id;
    drawControl();
    drawLists();
  };
  const parts = [make("span", { className: `kind ${config.type}`, title: config.title }, LETTERS[config.type]), text];
  if (running.has(config.id)) parts.push(make("span", { className: "dot", title: "Runs" }), make("span", { className: "detail" }, "Running"));
  const options = iconButton("options", `Change how ${config.name} is started`, () => {
    edited = isOpen ? null : config.id;
    chosen = config.id;
    drawControl();
    drawLists();
  });
  options.setAttribute("aria-expanded", String(isOpen));
  parts.push(options);
  return make("li", { className: isChosen ? "chosen-row" : "" }, make("div", { className: "row" }, ...parts), ...(isOpen ? [fields(config)] : []));
}

/** Something that was started from the menu of a file, and is in no list. */
function otherItem([id, title]) {
  const text = make("button", { type: "button", className: "text" }, make("span", { className: "name" }, title));
  text.setAttribute("aria-pressed", String(chosen === id));
  text.onclick = () => {
    chosen = id;
    drawControl();
    drawLists();
  };
  return make("li", { className: chosen === id ? "chosen-row" : "" }, make("div", { className: "row" }, text, make("span", { className: "dot" }), make("span", { className: "detail" }, "Running")));
}

function drawControl() {
  const config = current();
  at("control").hidden = !config;
  if (!config) return;
  const { id, title, type } = config;
  const isRunning = running.has(id);
  const isKnown = Boolean(configOf(id));
  const doing = pending.get(id);
  at("chosen-name").textContent = config.name;
  at("chosen-detail").textContent = detailOf(config);
  at("run").disabled = isRunning || Boolean(doing) || !isKnown;
  at("debug").disabled = isRunning || Boolean(doing) || !isKnown || type === "maven";
  // Also while it is starting: that can take long, and be a mistake.
  at("stop").disabled = !isRunning || doing === "Stopping…";
  const why = id === found.smart ? `${title}, ${found.reason}` : title;
  say("state", doing && !(isRunning && doing === "Starting…") ? doing : isRunning ? "Running" : why);
}

function drawLists() {
  const applications = found.configs.filter(({ application }) => application);
  const others = found.configs.filter(({ application }) => !application);
  const parts = [];
  if (applications.length) parts.push(make("h2", {}, "Applications: choose one"), make("ul", {}, ...applications.map(configItem)));
  if (others.length) {
    const isOpen = at("lists").querySelector("details")?.open || others.some(({ id }) => id === edited);
    parts.push(make("details", { open: isOpen }, make("summary", {}, `Tests and Maven from IntelliJ IDEA (${others.length})`), make("ul", {}, ...others.map(configItem))));
  }
  const unknown = [...running].filter(([id]) => !configOf(id));
  if (unknown.length) parts.unshift(make("h2", {}, "Started from a menu"), make("ul", {}, ...unknown.map(otherItem)));
  at("lists").replaceChildren(...parts);
}

function drawJava() {
  at("java").hidden = false;
  const chosen = found?.chosen ?? "";
  const options = [make("option", { value: "" }, found?.jdk && !chosen ? `Auto (${found.jdk.version})` : "Auto")];
  const byVersion = [...jdks].sort((a, b) => b.version.localeCompare(a.version, "en", { numeric: true }));
  for (const { version, vendor, source, home } of byVersion) {
    options.push(make("option", { value: home }, `${version} · ${vendor === "-" || source !== "Installed" ? source : vendor}`));
  }
  if (chosen && !jdks.some(({ home }) => home === chosen)) options.push(make("option", { value: chosen }, "Not there any more"));
  at("jdk").replaceChildren(...options);
  at("jdk").value = chosen;
  at("jdk").disabled = !found;
  const wants = found?.wanted ? `This project is written for Java ${found.wanted}.` : "";
  if (found && !found.jdk) say("jdk-hint", `${wants} There is none that can be used. Download one below.`, true);
  else say("jdk-hint", [wants, found?.jdk?.home].filter(Boolean).join(" "));

  at("downloaded").replaceChildren(
    ...jdks.filter(({ source }) => source === "Downloaded").map(({ version, home }) => {
      const button = make("button", { type: "button" }, "Remove");
      button.onclick = () => {
        // There are no dialogs here, so the button asks itself.
        if (button.textContent === "Remove") {
          button.textContent = "Really remove?";
          button.className = "danger";
          // WebKit does not give a button the focus when it is clicked.
          button.focus();
          button.onblur = () => Object.assign(button, { textContent: "Remove", className: "" });
        } else void remove(version, home);
      };
      return make("li", {}, make("div", { className: "row" }, make("span", { className: "text" }, `Java ${version}`), button));
    }),
  );
}

function draw() {
  const { configs, breakpoints, tomcats, trusted } = found;
  at("allow").hidden = trusted;
  say("status", configs.length ? "" : "Nothing was found that can be started: no main, no Quarkus and no .war.");
  drawControl();
  drawLists();
  at("breakpoints-box").hidden = !breakpoints.length;
  at("breakpoints").replaceChildren(
    ...breakpoints.map((place) => make("li", {}, make("div", { className: "row" }, make("span", { className: "text name", title: place }, place)))),
  );
  const needsTomcat = configs.some(({ type }) => type === "tomcat");
  if (needsTomcat && !tomcats.length) say("tomcat", "No Tomcat was found. Unpack one from https://tomcat.apache.org into your home folder, or add it to IntelliJ IDEA.", true);
  else say("tomcat", tomcats.map(({ version, home }) => `Tomcat ${version}: ${home}`).join("\n"));
  drawJava();
}

// ---------- reading ----------

/** Then nothing is drawn anew, which would take away what is being typed. */
const isTyping = () => at("lists").contains(document.activeElement) && document.activeElement.tagName === "INPUT";

/** Reads the project again. Nothing is drawn when nothing is different. */
async function refresh() {
  const mine = turn;
  await saving.catch(() => {});
  const list = await task("jdks");
  if (mine !== turn) return;
  jdks = list
    .split("\n")
    .filter(Boolean)
    .map((line) => line.split("\t"))
    .map(([source, version, vendor, home]) => ({ source, version, vendor, home }));
  let text;
  try {
    text = await task("find");
  } catch (problem) {
    // Without a JDK the rest cannot be known, but one can be downloaded.
    if (mine === turn) drawJava();
    throw problem;
  }
  if (mine !== turn || text + list === told) return;
  if (isTyping()) return;
  told = text + list;
  found = JSON.parse(text);
  draw();
}

const showProject = attempt(async () => {
  turn += 1;
  const mine = turn;
  found = null;
  told = "";
  edited = null;
  chosen = null;
  running = new Map();
  pending.clear();
  for (const id of ["control", "allow", "breakpoints-box", "java"]) at(id).hidden = true;
  at("lists").replaceChildren();
  say("tomcat", "");
  say("status", "");
  const now = await project();
  if (mine !== turn) return;
  if (!now) return say("status", "Choose a project first.");
  say("status", "Looking at the project…");
  try {
    await refresh();
    await look();
    void watch();
  } finally {
    if (mine === turn) void listReleases();
  }
});

async function listReleases() {
  if (at("release").options.length) return;
  at("download").disabled = true;
  try {
    const releases = (await task("releases")).split("\n").filter(Boolean).map((line) => line.split("\t"));
    at("release").replaceChildren(...releases.map(([number, version]) => make("option", { value: number }, `${number} (${version})`)));
    if (found?.wanted) at("release").value = String(found.wanted);
    at("download").disabled = false;
    say("download-status", "");
  } catch (problem) {
    say("download-status", `The versions could not be listed. ${problem.message}`, true);
  }
}

/** It is large, so it is downloaded in a tab, where the user sees how far it is. */
const download = attempt(async () => {
  const mine = turn;
  const before = jdks.length;
  downloads += 1;
  const own = downloads;
  await open("download", at("release").value);
  // Nobody tells when it has ended or failed, so the button stays of use, and the list is looked at for a while.
  say("download-status", "The tab shows how far it is.");
  for (let time = 0; time < 200 && mine === turn && own === downloads && jdks.length === before; time += 1) {
    await wait(3000);
    if (mine !== turn || own !== downloads) break;
    // To look at the whole project takes much longer, and is only of use once there is another one.
    const list = await task("jdks").catch(() => null);
    if (list !== null && list.split("\n").filter(Boolean).length !== before) await refresh().catch(() => {});
  }
  if (mine === turn && own === downloads) say("download-status", "");
});

const remove = attempt(async (version, home) => {
  await task("remove", `${home}\n`);
  await refresh();
  say("download-status", `Java ${version} is removed.`);
});

at("run").onclick = () => void start(false);
at("debug").onclick = () => void start(true);
at("stop").onclick = () => void stop();
at("allow-yes").onclick = () => choose({ trusted: true });
at("jdk").onchange = () => choose({ jdk: at("jdk").value || null });
at("download").onclick = () => void download();
// The page is not told when it is shown again, or when a file was changed.
let last = 0;
document.documentElement.addEventListener("mouseenter", () => {
  if (!found || Date.now() - last < 3000) return;
  last = Date.now();
  void attempt(async () => {
    await refresh();
    await look();
    void watch();
  })();
});
onProject(() => void showProject());
await showProject();
