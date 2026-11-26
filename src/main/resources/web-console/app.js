"use strict";

const state = { csrf: "", offset: 0, limit: 25, total: 0, search: "", player: null, importJob: "", importPreview: null };
const $ = (id) => document.getElementById(id);
let toastTimer;
let importPollTimer;

function notify(message, error = false) {
  const toast = $("toast");
  toast.textContent = message;
  toast.classList.toggle("error", error);
  toast.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { toast.hidden = true; }, 5000);
}

async function api(path, options = {}) {
  const method = options.method || "GET";
  const headers = { "Accept": "application/json" };
  if (options.body !== undefined) headers["Content-Type"] = "application/json";
  if (method !== "GET" && state.csrf) headers["X-CSRF-Token"] = state.csrf;
  let response;
  try {
    response = await fetch(path, { method, headers, credentials: "same-origin",
      body: options.body === undefined ? undefined : JSON.stringify(options.body) });
  } catch (error) {
    $("connection-status").textContent = "连接中断";
    $("connection-status").className = "status bad";
    throw new Error("无法连接本地控制台");
  }
  let payload;
  try { payload = await response.json(); }
  catch (error) { throw new Error("服务端返回了无效响应"); }
  if (!response.ok || !payload.success) {
    const detail = payload.error || {};
    if (response.status === 401 && path !== "/console/api/login") showLogin();
    const suffix = detail.requestId ? `（请求编号 ${detail.requestId}）` : "";
    throw new Error((detail.message || `请求失败：HTTP ${response.status}`) + suffix);
  }
  return payload.data;
}

function showLogin() {
  state.csrf = "";
  state.player = null;
  state.importPreview = null;
  state.importJob = "";
  clearTimeout(importPollTimer);
  $("app-view").hidden = true;
  $("login-view").hidden = false;
  if ($("player-dialog").open) $("player-dialog").close();
  $("login-password").value = "";
}

function enterConsole(session) {
  state.csrf = session.csrfToken;
  $("login-view").hidden = true;
  $("app-view").hidden = false;
  $("connection-status").textContent = "已建立安全会话";
  $("connection-status").className = "status good";
  switchPage("dashboard");
}

function switchPage(page) {
  document.querySelectorAll(".page").forEach((node) => { node.hidden = node.id !== `page-${page}`; });
  document.querySelectorAll(".nav").forEach((node) => node.classList.toggle("active", node.dataset.page === page));
  const titles = { dashboard: "运行总览", players: "玩家管理", imports: "AuthMe 导入", audit: "审计记录", security: "控制台安全" };
  $("page-title").textContent = titles[page];
  if (page === "dashboard") loadDashboard().catch((error) => notify(error.message, true));
  if (page === "players") loadPlayers().catch((error) => notify(error.message, true));
  if (page === "imports") loadImports().catch((error) => notify(error.message, true));
  if (page === "audit") loadAudit().catch((error) => notify(error.message, true));
}

async function loadDashboard() {
  const data = await api("/console/api/dashboard");
  $("metric-online").textContent = data.online;
  $("metric-max").textContent = `服务器上限 ${data.maxPlayers}`;
  $("metric-registered").textContent = data.registered;
  $("metric-sessions").textContent = `活动会话 ${data.activeSessions}`;
  $("metric-database").textContent = data.databaseType;
  $("metric-health").textContent = data.databaseHealthy ? "连接健康" : "数据库异常";
  $("metric-queue").textContent = data.queueDepth;
  $("detail-version").textContent = data.version;
  $("detail-key").textContent = data.keyId;
}

function cell(row, text) {
  const value = document.createElement("td");
  value.textContent = text === null || text === "" || text === undefined ? "-" : String(text);
  row.appendChild(value);
  return value;
}

function time(value) {
  if (!value) return "-";
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? "-" : date.toLocaleString("zh-CN", { hour12: false });
}

async function loadPlayers() {
  const query = new URLSearchParams({ offset: String(state.offset), limit: String(state.limit), search: state.search });
  const data = await api(`/console/api/players?${query}`);
  state.total = data.total;
  const body = $("player-rows");
  body.replaceChildren();
  if (!data.players.length) {
    const row = document.createElement("tr");
    const empty = cell(row, "没有符合条件的账号");
    empty.colSpan = 6;
    empty.className = "empty";
    body.appendChild(row);
  }
  data.players.forEach((player) => {
    const row = document.createElement("tr");
    const identity = cell(row, player.username);
    const uuid = document.createElement("small");
    uuid.textContent = player.uuid;
    uuid.style.display = "block";
    uuid.style.color = "var(--muted)";
    identity.appendChild(uuid);
    cell(row, player.email);
    cell(row, player.qq);
    cell(row, player.totpEnabled ? "已启用" : "未启用");
    cell(row, time(player.lastLogin));
    const action = cell(row, "");
    const button = document.createElement("button");
    button.className = "secondary";
    button.textContent = "详情";
    button.addEventListener("click", () => openPlayer(player.uuid).catch((error) => notify(error.message, true)));
    action.appendChild(button);
    body.appendChild(row);
  });
  const start = data.total ? data.offset + 1 : 0;
  const end = Math.min(data.offset + data.players.length, data.total);
  $("page-summary").textContent = `${start}-${end} / 共 ${data.total} 个账号`;
  $("previous-page").disabled = data.offset <= 0;
  $("next-page").disabled = end >= data.total;
}

async function openPlayer(uuid) {
  const player = await api(`/console/api/players/${uuid}`);
  state.player = player;
  $("dialog-title").textContent = player.username;
  const details = $("player-details");
  details.replaceChildren();
  const values = [
    ["UUID", player.uuid], ["数据 revision", player.revision], ["邮箱", player.email || "-"],
    ["QQ", player.qq || "-"], ["2FA", player.totpEnabled ? "已启用" : "未启用"],
    ["注册时间", time(player.registerTime)], ["最后登录", time(player.lastLogin)],
    ["凭据版本", player.credentialVersion]
  ];
  values.forEach(([name, value]) => {
    const wrapper = document.createElement("div");
    const term = document.createElement("dt");
    const detail = document.createElement("dd");
    term.textContent = name;
    detail.textContent = value;
    wrapper.append(term, detail);
    details.appendChild(wrapper);
  });
  $("action-confirmation").value = "";
  $("action-result").textContent = "";
  if (!$("player-dialog").open) $("player-dialog").showModal();
}

async function performAction(action) {
  const player = state.player;
  if (!player) return;
  const confirmation = $("action-confirmation").value;
  if (action !== "logout" && confirmation !== player.username) {
    notify("请先输入完整玩家名确认操作", true); return;
  }
  const buttons = document.querySelectorAll("[data-action]");
  buttons.forEach((button) => { button.disabled = true; });
  try {
    const body = action === "logout" ? {} : { revision: player.revision, confirmation };
    const result = await api(`/console/api/players/${player.uuid}/${action}`, { method: "POST", body });
    const temporary = result.temporaryPassword ? ` 一次性密码：${result.temporaryPassword}（仅本次显示）` : "";
    $("action-result").textContent = result.message + temporary;
    notify(result.message);
    if (action === "delete") {
      $("player-dialog").close();
      state.player = null;
    } else if (action !== "logout") {
      await openPlayer(player.uuid);
      $("action-result").textContent = result.message + temporary;
    }
    await loadPlayers();
  } finally {
    buttons.forEach((button) => { button.disabled = false; });
  }
}

async function loadAudit() {
  const entries = await api("/console/api/audit?limit=100");
  const list = $("audit-list");
  list.replaceChildren();
  if (!entries.length) {
    const item = document.createElement("li"); item.textContent = "暂无审计记录"; list.appendChild(item); return;
  }
  entries.slice().reverse().forEach((entry) => {
    const item = document.createElement("li"); item.textContent = entry; list.appendChild(item);
  });
}

function renderImport(job) {
  clearTimeout(importPollTimer);
  state.importJob = job.id;
  if (job.dryRun && job.confirmationToken) state.importPreview = job;
  if (!job.dryRun) state.importPreview = null;
  $("import-job-meta").textContent = `${job.dryRun ? "DRY-RUN" : "真实导入"} · ${job.status} · ${job.id}`;
  const report = $("import-report");
  report.replaceChildren();
  if (job.report) {
    const labels = { total: "源记录", imported: "已导入", skipped: "已跳过", conflicts: "绑定冲突", failed: "失败", requiresReset: "需重置密码" };
    Object.keys(labels).forEach((key) => {
      const card = document.createElement("div");
      const label = document.createElement("span"); label.textContent = labels[key];
      const value = document.createElement("strong"); value.textContent = job.report[key];
      card.append(label, value); report.appendChild(card);
    });
    const messages = (job.report.messages || []).join("\n");
    const algorithms = Object.entries(job.report.algorithms || {}).map(([name, count]) => `${name}=${count}`).join(", ");
    $("import-messages").textContent = [algorithms && `算法分布：${algorithms}`, messages].filter(Boolean).join("\n");
  } else $("import-messages").textContent = job.error || "任务正在异步执行，请稍候。";
  $("confirm-import").hidden = !(job.dryRun && job.status === "SUCCESS" && job.confirmationToken);
  if (job.status === "QUEUED" || job.status === "RUNNING") {
    importPollTimer = setTimeout(() => api(`/console/api/imports/${job.id}`).then(renderImport)
      .catch((error) => notify(error.message, true)), 1000);
  }
}

async function loadImports() {
  if (state.importJob) {
    try { renderImport(await api(`/console/api/imports/${state.importJob}`)); return; }
    catch (error) { state.importJob = ""; }
  }
  const jobs = await api("/console/api/imports");
  if (jobs.length) renderImport(jobs[0]);
}

$("import-type").addEventListener("change", () => {
  const sqlite = $("import-type").value === "sqlite";
  $("sqlite-path-field").hidden = !sqlite;
  $("mysql-fields").hidden = sqlite;
});

$("import-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const button = event.target.querySelector("button[type=submit]");
  const type = $("import-type").value;
  const source = { type, table: $("import-table").value.trim() };
  if (type === "sqlite") source.path = $("import-path").value.trim();
  else Object.assign(source, { host: $("import-host").value.trim(), port: Number($("import-port").value),
    database: $("import-database").value.trim(), username: $("import-username").value,
    password: $("import-password").value });
  $("import-password").value = "";
  button.disabled = true;
  try {
    state.importPreview = null;
    renderImport(await api("/console/api/imports/authme/dry-run", { method: "POST", body: source }));
  } catch (error) { notify(error.message, true); }
  finally { button.disabled = false; }
});

$("confirm-import").addEventListener("click", async () => {
  const preview = state.importPreview;
  if (!preview || !preview.confirmationToken) { notify("确认令牌已失效，请重新预检", true); return; }
  $("confirm-import").disabled = true;
  try {
    renderImport(await api("/console/api/imports/authme/confirm", { method: "POST", body: {
      jobId: preview.id, confirmationToken: preview.confirmationToken } }));
  } catch (error) { notify(error.message, true); }
  finally { $("confirm-import").disabled = false; }
});
$("refresh-imports").addEventListener("click", () => loadImports().catch((error) => notify(error.message, true)));

$("login-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const button = event.target.querySelector("button");
  button.disabled = true;
  try {
    const session = await api("/console/api/login", { method: "POST", body: {
      username: $("login-username").value, password: $("login-password").value } });
    enterConsole(session);
  } catch (error) { notify(error.message, true); }
  finally { button.disabled = false; }
});

document.querySelectorAll(".nav").forEach((button) => button.addEventListener("click", () => switchPage(button.dataset.page)));
$("refresh-dashboard").addEventListener("click", () => loadDashboard().then(() => notify("运行状态已刷新")).catch((error) => notify(error.message, true)));
$("refresh-audit").addEventListener("click", () => loadAudit().catch((error) => notify(error.message, true)));
$("search-form").addEventListener("submit", (event) => {
  event.preventDefault(); state.search = $("search-input").value.trim(); state.offset = 0;
  loadPlayers().catch((error) => notify(error.message, true));
});
$("clear-search").addEventListener("click", () => {
  $("search-input").value = ""; state.search = ""; state.offset = 0;
  loadPlayers().catch((error) => notify(error.message, true));
});
$("previous-page").addEventListener("click", () => {
  state.offset = Math.max(0, state.offset - state.limit); loadPlayers().catch((error) => notify(error.message, true));
});
$("next-page").addEventListener("click", () => {
  if (state.offset + state.limit < state.total) state.offset += state.limit;
  loadPlayers().catch((error) => notify(error.message, true));
});
$("close-dialog").addEventListener("click", () => $("player-dialog").close());
document.querySelectorAll("[data-action]").forEach((button) => button.addEventListener("click", () => {
  performAction(button.dataset.action).catch((error) => notify(error.message, true));
}));
$("logout-button").addEventListener("click", async () => {
  try { await api("/console/api/logout", { method: "POST", body: {} }); }
  catch (error) { notify(error.message, true); }
  finally { showLogin(); }
});
$("password-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  try {
    const result = await api("/console/api/admin-password", { method: "POST", body: {
      currentPassword: $("current-password").value, newPassword: $("new-password").value,
      confirmPassword: $("confirm-password").value } });
    event.target.reset(); showLogin(); notify(result.message);
  } catch (error) { notify(error.message, true); }
});

api("/console/api/session").then(enterConsole).catch(() => showLogin());
