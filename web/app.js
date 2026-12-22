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
};
let schedule = [];

async function api(method, path, body) {
  const headers = { "Content-Type": "application/json" };
  const t = localStorage.getItem(KEY);
  if (t) headers.Authorization = "Bearer " + t;
  const r = await fetch(path, { method, headers, body: body ? JSON.stringify(body) : undefined });
  const data = await r.json().catch(() => ({}));
  if (r.status === 401 && path !== "/api/login") { localStorage.removeItem(KEY); show(false); }
  if (!r.ok) throw new Error(ERRORS[data.error] || data.error || r.statusText);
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

async function refreshStatus() {
  try {
    const s = await api("GET", "/api/status");
    $("#dot").className = "dot " + s.state;
    $("#state").textContent = STATES[s.state] || s.state;
    const bits = [];
    if (s.ping !== null) bits.push(s.ping ? "answers ping" : "no ping");
    bits.push("USB: " + (s.usb || "no gadget"));
    $("#state-detail").textContent = bits.join(" · ");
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
    `${new Date(e.time).toLocaleString()}  ${ACTIONS[e.action]} by ${e.origin}: ${e.ok ? "ok" : (ERRORS[e.detail] || e.detail)}`)));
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
    b.disabled = true; msg.className = "msg"; msg.textContent = "…";
    try { await api("POST", "/api/action/" + a); msg.textContent = ACTIONS[a] + ": sent."; }
    catch (e) { msg.textContent = e.message; msg.className = "msg err"; }
    b.disabled = false;
    refreshLog().catch(() => {});
    setTimeout(refreshStatus, a === "wake" ? 15000 : 5000);
  });
}

$("#add-entry").addEventListener("submit", (ev) => {
  ev.preventDefault();
  const days = $("#e-days").value ? $("#e-days").value.split(",").map(Number) : [];
  saveSchedule([...schedule, { id: "", action: $("#e-action").value, time: $("#e-time").value, days, enabled: true, label: "" }]);
});

setInterval(() => { if (!$("#app").hidden && !document.hidden) refreshStatus(); }, 10000);
show(!!localStorage.getItem(KEY));
