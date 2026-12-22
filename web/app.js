// Plain module, no build step. The token lives in localStorage; every API call
// sends it as a Bearer header (no cookies, so no CSRF surface).
const $ = (s) => document.querySelector(s);
const KEY = "pimote-token";
const ACTIONS = { wake: "Turn on", sleep: "Sleep", poweroff: "Power off" };
const DAYS = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
const STATES = { on: "On", sleep: "Asleep", off: "Off", unknown: "Unknown" };
const ERRORS = {
  wrong_password: "Wrong password.",
  too_many_attempts: "Too many attempts. Wait and try again.",
  no_password_set: "No password yet: run `sudo pimote passwd` on the Pi.",
  no_mac: "No PC MAC address configured.",
  no_hid: "Power keys not available: USB gadget not running.",
  pc_not_listening: "The PC did not take the key (off, asleep or unplugged).",
  busy: "Another command is in progress.",
  cancelled: "cancelled",
  pc_did_not_react: "The PC did not react. Try again.",
};
const DOING = {
  wake: "Turning on… waiting for the PC to answer ping",
  sleep: "Going to sleep… waiting for the ping to stop",
  poweroff: "Shutting down… waiting for the ping to stop",
};
let schedule = [];
let job = null; // the command in progress, as the Pi reports it
let pollTimer;

async function api(method, path, body) {
  const headers = { "Content-Type": "application/json" };
  const t = localStorage.getItem(KEY);
  if (t) headers.Authorization = "Bearer " + t;
  const r = await fetch(path, { method, headers, body: body ? JSON.stringify(body) : undefined });
  const data = await r.json().catch(() => ({}));
  if (r.status === 401 && path !== "/api/login") { localStorage.removeItem(KEY); show(false); }
  if (!r.ok) {
    if (data.job) showJob(data.job);
    throw new Error(ERRORS[data.error] || data.error || r.statusText);
  }
  return data;
}

function li(text, buttonLabel, onClick) {
  const el = document.createElement("li");
  const span = document.createElement("span");
  span.textContent = text;
  el.append(span);
  if (buttonLabel) {
    const b = document.createElement("button");
    b.type = "button"; b.className = "ghost"; b.textContent = buttonLabel;
    b.addEventListener("click", onClick);
    el.append(b);
  }
  return el;
}

function show(loggedIn) {
  $("#login").hidden = loggedIn;
  $("#app").hidden = !loggedIn;
  if (loggedIn) refreshAll();
}

// The Pi runs one command at a time: until it is done, only cancelling is possible.
function showJob(j) {
  const ended = job && !j;
  job = j;
  for (const b of document.querySelectorAll("[data-action]")) b.disabled = !!j;
  $("#job").hidden = !j;
  if (j) {
    const waiting = j.phase === "waiting";
    $("#job-text").textContent = waiting ? `${ACTIONS[j.action]} in ${Math.ceil(j.left_ms / 1000)} s` : DOING[j.action];
    $("#cancel").title = waiting ? "Cancel" : "Stop waiting";
  }
  if (ended) { $("#action-msg").textContent = ""; refreshLog().catch(() => {}); }
}

function poll() {
  clearTimeout(pollTimer);
  pollTimer = setTimeout(async () => {
    if (!$("#app").hidden && !document.hidden) await refreshStatus();
    poll();
  }, job ? 1500 : 10000);
}

async function refreshStatus() {
  try {
    const s = await api("GET", "/api/status");
    $("#dot").className = "dot " + s.state;
    $("#state").textContent = STATES[s.state] || s.state;
    const bits = [];
    if (s.ping !== null) bits.push(s.ping ? "answers ping" : "no ping");
    bits.push("USB: " + (s.usb || "no gadget"));
    $("#state-detail").textContent = bits.join(" · ");
    showJob(s.job);
    if (s.failure) { $("#action-msg").textContent = `${ACTIONS[s.failure.action]}: ${ERRORS[s.failure.error] || s.failure.error}`; $("#action-msg").className = "msg err"; }
  } catch (e) { $("#state-detail").textContent = e.message; }
}

async function refreshSchedule() {
  const d = await api("GET", "/api/schedule");
  schedule = d.entries;
  $("#tz").textContent = d.tz;
  const ul = $("#schedule");
  ul.replaceChildren(...schedule.map((e) => li(
    `${e.time}  ${ACTIONS[e.action]}  ${e.days.length ? e.days.map((n) => DAYS[n]).join(" ") : "every day"}`,
    "Remove", () => saveSchedule(schedule.filter((x) => x.id !== e.id)))));
}

async function saveSchedule(entries) {
  try { await api("PUT", "/api/schedule", { entries }); } catch (e) { alert(e.message); }
  refreshSchedule();
}

async function refreshDevices() {
  const d = await api("GET", "/api/devices");
  $("#devices").replaceChildren(...d.devices.map((t) => li(
    `${t.name}${t.id === d.current ? " (this one)" : ""}, since ${t.created.slice(0, 10)}`,
    "Log out", async () => { await api("DELETE", "/api/devices/" + t.id); refreshDevices(); })));
}

async function refreshLog() {
  const d = await api("GET", "/api/log");
  $("#log").replaceChildren(...d.log.slice(-10).reverse().map((e) => li(
    `${new Date(e.time).toLocaleString()}  ${ACTIONS[e.action] || e.action} by ${e.origin}: ${e.ok ? "ok" : (ERRORS[e.detail] || e.detail)}`)));
}

function refreshAll() {
  refreshStatus(); refreshSchedule().catch(() => {}); refreshDevices().catch(() => {}); refreshLog().catch(() => {});
}

$("#login-form").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  const msg = $("#login-msg");
  msg.textContent = "Checking…"; msg.className = "msg";
  try {
    const d = await api("POST", "/api/login", { password: $("#pw").value, device: "browser " + navigator.platform });
    localStorage.setItem(KEY, d.token);
    $("#pw").value = ""; msg.textContent = "";
    show(true);
  } catch (e) { msg.textContent = e.message; msg.className = "msg err"; }
});

$("#logout").addEventListener("click", async () => {
  try { await api("POST", "/api/logout"); } catch {}
  localStorage.removeItem(KEY); show(false);
});

for (const b of document.querySelectorAll("[data-action]")) {
  b.addEventListener("click", async () => {
    const a = b.dataset.action;
    if (a !== "wake" && !confirm(`${ACTIONS[a]} the PC?`)) return;
    const msg = $("#action-msg");
    // Disabled at once: the answer may take a second.
    for (const x of document.querySelectorAll("[data-action]")) x.disabled = true;
    msg.className = "msg"; msg.textContent = "Sending…";
    try { const d = await api("POST", "/api/action/" + a); msg.textContent = ""; showJob(d.job); }
    catch (e) { showJob(job); msg.textContent = e.message; msg.className = "msg err"; }
    refreshLog().catch(() => {});
    poll();
  });
}

$("#cancel").addEventListener("click", async () => {
  const msg = $("#action-msg");
  const waiting = job?.phase === "waiting";
  try {
    const d = await api("POST", "/api/cancel");
    showJob(null);
    msg.className = "msg";
    msg.textContent = d.job && !d.sent ? "Cancelled, nothing was sent." : waiting && d.sent ? "Too late: it was already sent." : "";
  } catch (e) { msg.textContent = e.message; msg.className = "msg err"; }
  refreshStatus();
});

$("#add-entry").addEventListener("submit", (ev) => {
  ev.preventDefault();
  const days = $("#e-days").value ? $("#e-days").value.split(",").map(Number) : [];
  saveSchedule([...schedule, { id: "", action: $("#e-action").value, time: $("#e-time").value, days, enabled: true, label: "" }]);
});

poll();
show(!!localStorage.getItem(KEY));
