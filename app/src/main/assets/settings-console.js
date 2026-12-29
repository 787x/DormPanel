"use strict";
const $ = id => document.getElementById(id);
const model = JSON.parse($("model").textContent);
const expires = Date.now() + {{REMAINING}};
const portalStorage = "dormpanel-" + (model.sessionId || "fixture") + ":";
const configDrafts = new Set();
const groups = {
  include_ha:["ha_url","ha_token","ha_mode","ha_weather"],
  include_dav:["dav_url","dav_username","dav_password"],
  include_qw:["qw_host","qw_auth","qw_kid","qw_iss","qw_sub","qw_key","qw_api"],
  include_refresh:["mode","budget"]
};
let calendarState;
let cloudAccountDraft, cloudSelectionDraft, cloudIntervalDraft, webcalLinkDraft;
const webcalDrafts = new Map();
const icsDrafts = new Map();
let icsUpload, icsExport, icsExportBaseline, icsUploadMessage = "", icsTransfer;
let calendarOperation = model.calendarOperation;
let calendarPage = "display";
let calendarTab = model.initialTab;
let weatherPage = "qw";
let calendarPoll;
let calendarReadQueued = false;
let quietCalendarRead = false;
const receiptStorageKey = portalStorage + "calendar";
let submitted;
try {
  const stored = JSON.parse(sessionStorage.getItem(receiptStorageKey));
  if (stored && /^[a-f0-9]{32}$/.test(stored.id)) submitted = stored;
} catch (_) { /* The tab can still recover during its lifetime. */ }
let receiptMessage = submitted ? "正在核对上次提交的操作状态…" : "";
function rememberSubmission(value) {
  submitted = value;
  try {
    if (value) sessionStorage.setItem(receiptStorageKey, JSON.stringify(value));
    else sessionStorage.removeItem(receiptStorageKey);
  } catch (_) { /* Storage can be disabled on the browser. */ }
}
let displayDraft;
let f1Draft;
const roundDrafts = new Map();
let birthdayDraft;
const displayKeys = ["week", "courses", "chinaHolidays", "chineseLunar", "birthdays"];
let busy = false;
let ended = false;
let disconnected = false;
let placeDirty = false;
let editingPlace = "";
let weatherState = model.qw;
let step = model.step || {revision:0,kind:"",state:"ready",message:""};
const weatherReceiptKey = portalStorage + "weather";
let weatherPending;
try {
  const stored = JSON.parse(sessionStorage.getItem(weatherReceiptKey));
  if (["generate_key","save_weather"].includes(stored?.kind) && /^[a-f0-9]{32}$/.test(stored.id)) weatherPending = stored;
} catch (_) {}
let stepPoll;
function awaitingDevice() { return Boolean(configPending || modulePending || transferPending || weatherPending || layoutId) || ["pending","testing"].includes(step.state) || calendarWaiting() || Boolean(submitted); }
{{MANAGEMENT_SCRIPT}}
const pendingPlaces = [];
const secrets = ["ha_token","dav_password","qw_api"];
const pages = {home:"工具首页", calendar:"日历", dav:"课表同步", ha:"智能家居",
  weather:"天气", layout:"桌面备份", files:"文件传输", diagnostics:"设备诊断"};
function openTab(id, historyMode = "push") {
  const target = id;
  if (!Object.hasOwn(pages, id) && id !== "qw" && id !== "places") id = "home";
  if (historyMode === "push" && history.state?.portalPage !== target) {
    history.pushState({portalPage:target}, "");
    window.scrollTo(0, 0);
  }
  if (id === "qw" || id === "places") { weatherPage = id; id = "weather"; }
  calendarTab = id;
  document.querySelectorAll("[data-tab]").forEach(button => {
    button.setAttribute("aria-pressed", button.dataset.tab === id);
  });
  for (const pane of ["home","ha","dav","calendar","qw","places","layout","files","diagnostics", ...extraPages()]) {
    const section = document.querySelector("section#" + pane) || $(pane);
    if (section) section.hidden = pane !== (id === "weather" ? weatherPage : id);
  }
  $("nav").hidden = id === "home";
  $("page_title").textContent = pages[id];
  openExtraPage(id);
  $("weather_nav").hidden = id !== "weather";
  document.querySelectorAll("[data-weather]").forEach(button => {
    button.setAttribute("aria-pressed", button.dataset.weather === weatherPage);
  });
  $("legacy_progress").hidden = $("submit").hidden = !["ha", "dav", "weather"].includes(id);
  if (id === "diagnostics" && !ended && !$("diagnostic_report").value) readDiagnostics();
  if (id === "calendar" && !ended) {
    requestCalendarRead();
  }
  scheduleCalendarRead();
}
document.querySelectorAll("[data-weather]").forEach(button => button.onclick = () => openTab(button.dataset.weather));
document.querySelectorAll("[data-tab]").forEach(button => button.onclick = () => openTab(button.dataset.tab));
document.querySelectorAll("[data-open-tab]").forEach(button => button.onclick = () => {
  openTab(button.dataset.openTab);
  if (button.dataset.calendarTarget) openCalendarPage(button.dataset.calendarTarget);
});
for (const [scope, ids] of Object.entries(groups)) {
  for (const id of ids) $(id).addEventListener("input", () => {
    $(scope).checked = true;
    configDrafts.add(scope);
    if (scope === "include_qw") renderWeatherStatus();
  });
}
document.querySelectorAll("[data-reveal]").forEach(button => {
  const title = button.textContent.slice(2);
  button.onclick = () => {
    const input = $(button.dataset.reveal);
    const show = input.type === "password";
    input.type = show ? "text" : "password";
    button.textContent = (show ? "隐藏" : "显示") + title;
    button.setAttribute("aria-pressed", show);
  };
});
function populate(prefix, source, fields) {
  for (const key of fields) $(prefix + key).value = source[key];
}
populate("ha_", model.ha, ["url","mode","weather"]);
if (model.ha.mode) $("ha_mode").remove(0);
populate("dav_", model.dav, ["url","username"]);
populate("qw_", model.qw, ["host","auth","kid","iss","sub"]);
$("ha_status").textContent = model.ha.configured ? "已配置" : "未配置";
$("dav_status").textContent = model.dav.configured ? "已配置" : "未配置或凭据不可用";

$("guide").href = model.qw.guide;
$("budget").value = model.qw.budget;
for (const [mode,label] of Object.entries(model.qw.modes)) $("mode").add(new Option(label,mode));
$("mode").value = model.qw.mode;
function renderKeys(preferred) {
  const selected = preferred || $("qw_key").value;
  $("qw_key").replaceChildren(new Option(weatherState.keys.length ? "请选择匹配的公钥" : "尚无可用密钥", ""));
  for (const key of weatherState.keys) $("qw_key").add(new Option(key.title, key.id));
  $("qw_key").value = weatherState.keys.some(key => key.id === selected) ? selected : "";
  renderKey();
}
function renderWeatherStatus() {
  $("qw_status").textContent = $("include_qw").checked && !awaitingDevice() ?
    weatherState.status + " · 表单已填写，等待提交" : weatherState.status;
  $("search_help").textContent = weatherState.configured ?
    "使用 X08E 已保存的和风凭据搜索。确认保存时会核对和风公开目录。" :
    "尚未保存和风凭据，城市搜索暂不可用。先保存和风凭据并在 X08E 确认，或直接填写自有坐标。";
  $("open_weather").hidden = Boolean(weatherState.configured);
  $("weather_progress").hidden = !step.message;
  $("weather_progress").textContent = step.message;
}
$("include_qw").onchange = renderWeatherStatus;
function renderAuth() {
  const jwt = $("qw_auth").value === "jwt";
  $("jwt").hidden = !jwt;
  $("api").hidden = jwt;
}
function renderKey() {
  const key = weatherState.keys.find(key => key.id === $("qw_key").value);
  $("key_help").textContent = key ? "在和风控制台上传此公钥，再填写对应的 JWT 凭据标识。" :
    "可在本页申请生成，在 X08E 上确认。旧 PKCS#8 私钥可在设备端导入。";
  $("export").hidden = !key;
  $("pem").value = key ? key.pem : "";
  $("qw_fingerprint").value = key ? key.qWeatherPemSha256 : "";
  $("spki_fingerprint").value = key ? key.spkiSha256 : "";
  $("generate_key").hidden = weatherState.keys.some(key => key.slot === "pending");
  $("download").href = key ? "data:application/octet-stream," + encodeURIComponent(key.pem) : "#";
  $("copy_status").textContent = "";
}
$("copy").onclick = async () => {
  $("pem").focus();
  $("pem").select();
  $("pem").setSelectionRange(0, $("pem").value.length);
  let copied = false;
  try { copied = document.execCommand("copy"); } catch (_) {}
  $("copy_status").textContent = copied ? "已复制完整公钥。" : "公钥已选中，请使用浏览器的复制操作。";
};
$("qw_auth").onchange = renderAuth;
function requireMatchingKid() {
  const selected = weatherState.keys.find(key => key.id === $("qw_key").value);
  if (selected?.slot === "pending" && $("qw_kid").value === weatherState.kid) $("qw_kid").value = "";
}
$("qw_key").onchange = () => { requireMatchingKid(); renderKey(); };
renderAuth();
renderKeys((weatherState.keys.find(key => key.slot === "active") || weatherState.keys[0])?.id);
renderWeatherStatus();

const placeFields = ["name","zone","lat","lon","locationId"];
for (const place of model.places) $("place_select").add(new Option(place.name + " · " + place.zone, place.id));
function loadPlace() {
  const id = $("place_select").value;
  const stored = model.places.find(place => place.id === id);
  const place = pendingPlaces.find(place => id && place.id === id) || stored;
  for (const key of placeFields) $("place_" + key).value = place ? place[key] : (key === "zone" ? "Asia/Shanghai" : "");
  $("source").textContent = stored ? "已有来源 · " + stored.sources : "新地点可用自有坐标或公开城市编号。";
  $("city_search").hidden = Boolean(stored);
  $("candidate").value = "";
  for (const key of ["lat","lon","locationId"]) $("place_" + key).disabled = false;
  $("place_error").textContent = "";
  editingPlace = id;
  setPlaceDirty(false);
}
$("place_select").onchange = () => {
  if (placeDirty && !window.confirm("放弃当前未加入列表的地点草稿并切换地点？")) {
    $("place_select").value = editingPlace;
    return;
  }
  loadPlace();
};
function setPlaceDirty(dirty) {
  placeDirty = dirty;
  $("draft_notice").hidden = !dirty;
  $("discard_place").hidden = !dirty;
  if (!dirty) $("draft_confirmation").hidden = true;
}
$("discard_place").onclick = loadPlace;
$("continue_place").onclick = () => {
  $("draft_confirmation").hidden = true;
  openTab("places");
  $("place_name").focus();
};
for (const key of placeFields) $("place_" + key).oninput = () => { setPlaceDirty(true); };
$("candidate").onchange = () => {
  const city = Boolean($("candidate").value);
  for (const key of ["lat","lon","locationId"]) $("place_" + key).disabled = city;
  setPlaceDirty(true);
};
function renderQueue() {
  $("queue_list").replaceChildren();
  pendingPlaces.forEach((place, index) => {
    const li = document.createElement("li");
    li.textContent = place.name + " · " + place.zone;
    const remove = document.createElement("button");
    remove.type = "button";
    remove.textContent = "移除";
    remove.setAttribute("aria-label", "移除待确认地点 " + place.name);
    remove.onclick = () => { pendingPlaces.splice(index,1); renderQueue(); };
    li.append(remove);
    $("queue_list").append(li);
  });
}
$("queue").onclick = () => {
  const row = {id:$("place_select").value,city:$("place_select").value ? "" : $("candidate").value};
  for (const key of placeFields) row[key] = $("place_" + key).disabled ? "" : $("place_" + key).value.trim();
  if (!row.name || !row.zone || (!row.id && !row.city && (!row.lat || !row.lon))) {
    $("place_error").textContent = "请填写名称、时区以及坐标，或先选择一个搜索结果。";
    return;
  }
  const previous = pendingPlaces.findIndex(place => row.id && place.id === row.id);
  if (previous >= 0) pendingPlaces[previous] = row;
  else if (pendingPlaces.length < 12) pendingPlaces.push(row);
  else { $("place_error").textContent = "一次可发送最多 12 个地点。"; return; }
  renderQueue();
  $("place_select").value = "";
  for (const key of ["lat","lon","locationId"]) $("place_" + key).disabled = false;
  loadPlace();
};
loadPlace();

function renderState() {
  if (ended) return;
  const seconds = Math.ceil((expires - Date.now()) / 1000);
  if (seconds <= 0) {
    clearWebcalLink();
    if (!busy) {
      end("会话已过期","请在 X08E 重新打开扫码配置。");
      return;
    }
  }
  $("state").textContent = !navigator.onLine ? "手机网络已断开" : disconnected ?
    "与 X08E 的连接中断" : "已连接 X08E · " + Math.max(0, seconds) + " 秒内有效";
}
function end(title,message) {
  window.clearHaEditor?.();
  if (transferPending?.kind === "apk") message = "扫码会话已结束，APK 最终结果尚未核对。请在 X08E 查看安装结果。";
  clearTimeout(configPoll);
  clearTimeout(modulePoll);
  clearTimeout(transferPoll);
  activeUpload?.abort();
  clearTimeout(layoutPoll);
  rememberLayout(null);
  $("layout_download").hidden = true;
  $("layout_result").textContent = message;
  ended = true;
  clearWebcalLink();
  icsTransfer?.abort();
  clearIcsUpload();
  $("ics_download").hidden = true;
  rememberSubmission(null);
  rememberConfig(null);
  rememberModule(null);
  rememberTransfer(null);
  rememberWeather(null);
  clearTimeout(stepPoll);
  clearTimeout(calendarPoll);
  $("calendar_progress").textContent = message;
  $("draft_notice").hidden = true;
  $("draft_confirmation").hidden = true;
  $("state").textContent = title;
  $("feedback").textContent = message;
  for (const id of [...secrets, "icloud_password"]) $(id).value = "";
  document.querySelectorAll("input, select, button, textarea").forEach(element => {
    if (element.matches("[data-tab], [data-open-tab]")) return;
    if (element.matches("input:not([type=checkbox]), textarea")) element.readOnly = true;
    else element.disabled = true;
  });
}
window.addEventListener("online",renderState);
window.addEventListener("offline",renderState);
function showError(data) {
  const field = $(data.field || "");
  const section = field && field.closest("section");
  if (section) {
    if (section.id === "calendar") {
      openCalendarPage(field.closest("#calendar_content > div")?.id.slice("calendar_".length) ?? "display");
    } else openTab(section.id);
    const details = field.closest("details");
    if (details) details.open = true;
    if (field.tagName !== "SECTION") {
      const hint = document.createElement("span");
      hint.className = "field-error server-error";
      hint.id = field.id + "_error";
      hint.textContent = data.message;
      field.setAttribute("aria-invalid","true");
      field.setAttribute("aria-describedby",hint.id);
      field.after(hint);
      field.focus();
    } else $("place_error").textContent = data.message;
  }
  $("feedback").textContent = data.message;
}
async function request(fields, rejected = () => {}, quiet = false) {
  if (busy || ended) return;
  if (!["status", "calendar_state", "calendar_status"].includes(fields._action)) {
    document.querySelectorAll(".server-error").forEach(el => el.remove());
    document.querySelectorAll("[aria-invalid]").forEach(field => { field.removeAttribute("aria-invalid"); field.removeAttribute("aria-describedby"); });
  }
  busy = true;
  quietCalendarRead = quiet;
  renderControls();
  const timeout = new AbortController();
  const deadline = setTimeout(() => timeout.abort(), 15000);
  try {
    const response = await fetch(location.pathname,{
      method:"POST", body:new URLSearchParams(fields), cache:"no-store", signal:timeout.signal,
      headers:fields.ha_fleet ? {"X-DormPanel-Form":"ha"} : fields._action === "management_submit" && fields.module === "memo"
        ? {"Content-Type":"application/vnd.dormpanel.memo+form"} : undefined
    });
    disconnected = false;
    renderState();
    let data;
    try { data = await response.json(); } catch (_) { data = {}; }
    if (response.status === 404) { end("会话已结束","请在 X08E 检查状态，或重新打开扫码配置。"); return; }
    if (!response.ok) {
      if (fields._action === "search") applyStatus(data);
      rejected(response.status, data);
      showError({message:data.message || (response.status === 413 ? "提交内容过长。" : "请求无法处理，请检查输入后重试。"), field:data.field});
      return;
    }
    return data;
  } catch (_) {
    disconnected = true;
    renderState();
    $("feedback").textContent = "请检查 X08E 是否收到配置，以及扫码会话和局域网是否可用。";
  } finally {
    clearTimeout(deadline);
    busy = false;
    quietCalendarRead = false;
    if (!ended) {
      renderControls();
      if (calendarReadQueued) {
        calendarReadQueued = false;
        setTimeout(() => {
          if (calendarTab === "calendar" || submitted || calendarWaiting()) requestCalendarRead();
        }, 0);
      }
    }
  }
}
function renderControls() {
  const waiting = awaitingDevice();
  renderCalendarControls();
  $("submit").disabled = busy || waiting;
  $("submit_without_draft").disabled = busy || waiting;
  $("search").disabled = busy || waiting || !weatherState.configured;
  $("generate_key").disabled = busy || waiting;
  $("save_weather").disabled = busy || waiting;
  $("refresh_status").disabled = busy;
  $("cancel").disabled = busy;
  for (const id of [...groups.include_qw, "include_qw"]) $(id).disabled = busy || waiting;
}
function applyStatus(data) {
  if (!data?.step || !data?.qw) return;
  applyCalendarOperation(data.calendarOperation);
  scheduleCalendarRead();
  const changed = data.step.revision !== step.revision;
  step = data.step;
  weatherState = data.qw;
  let selected;
  if (changed && step.kind === "generate_key" && step.state === "success") {
    selected = weatherState.keys.find(key => key.slot === "pending")?.id;
    $("export").open = true;
  }
  renderKeys(selected);
  if (changed && step.kind === "generate_key" && step.state === "success") requireMatchingKid();
  renderWeatherStatus();
  renderControls();
  clearTimeout(stepPoll);
  scheduleWeatherRead();
}
function rememberWeather(value) {
  weatherPending = value;
  try {
    if (value) sessionStorage.setItem(weatherReceiptKey, JSON.stringify({id:value.id, kind:value.kind}));
    else sessionStorage.removeItem(weatherReceiptKey);
  } catch (_) {}
}
function scheduleWeatherRead(delay = 2500) {
  clearTimeout(stepPoll);
  if (canReadCalendar() && (weatherPending || ["pending","testing"].includes(step.state))) {
    stepPoll = setTimeout(refreshStatus, delay);
  }
}
function acceptWeather(data) {
  if (!data?.weatherReceipt || data.weatherReceipt.id !== weatherPending?.id) return false;
  applyStatus(data);
  if (!operationBusy(data.weatherReceipt)) {
    $("feedback").textContent = data.weatherReceipt.message || "设备未接受这次天气请求。";
    if (data.weatherReceipt.state === "success" && weatherPending.kind === "save_weather" &&
      weatherPending.fields && Object.entries(weatherPending.fields).every(([id,value]) => $(id).value === value)) {
      configDrafts.delete("include_qw");
      $("include_qw").checked = false;
    }
    if (reconcileConfig(data.config)) $("feedback").textContent += " · 当前凭据草稿需重新核对设备基准。";
    rememberWeather(null);
    renderControls();
  }
  scheduleWeatherRead();
  return true;
}
async function refreshStatus() {
  if (ended) return;
  if (busy) { scheduleWeatherRead(); return; }
  if (weatherPending) {
    const data = await request({_action:"weather_status", _operation:weatherPending.id});
    if (!acceptWeather(data) && !ended) scheduleWeatherRead(6000);
  } else applyStatus(await request({_action:"status"}));
}
async function submitWeather(kind, fields = {}) {
  if (awaitingDevice() || busy || ended) return;
  if (configConflicts.has("include_qw")) {
    $("feedback").textContent = "和风凭据草稿与设备配置有冲突，请重新读取设备配置。";
    return;
  }
  const id = portalId();
  rememberWeather({id,kind,fields});
  let rejected = false;
  const data = await request({_action:kind,_operation:id,_revision:calendarOperation.revision,
    weatherVersion:step.revision,...(model.bases ? {weatherBase:model.bases.include_qw} : {}),...fields}, code => { rejected = [400,413,422].includes(code); });
  if (acceptWeather(data) || ended) return;
  if (rejected) {
    rememberWeather(null);
    renderControls();
    applyStatus(await request({_action:"status"},undefined,true));
  } else scheduleWeatherRead(500);
}
$("refresh_status").onclick = refreshStatus;
$("reload_config").onclick = reloadConfig;
$("generate_key").onclick = () => submitWeather("generate_key");
$("save_weather").onclick = () => {
  const fields = {};
  for (const id of groups.include_qw) fields[id] = $(id).value;
  if (fields.qw_auth === "jwt") fields.qw_api = "";
  submitWeather("save_weather", fields);
};
document.addEventListener("visibilitychange", () => scheduleWeatherRead(500));
window.addEventListener("online", () => scheduleWeatherRead(500));


$("search").onclick = async () => {
  $("search_status").textContent = "正在搜索…";
  const data = await request({_action:"search",query:$("query").value});
  if (!data) { $("search_status").textContent = "搜索未完成，请查看页面提示。"; return; }
  applyStatus(data);
  $("candidate").replaceChildren(new Option("请选择候选",""));
  for (const city of data.cities) $("candidate").add(new Option(city.title,city.id));
  $("candidate_label").hidden = !data.cities.length;
  for (const key of ["lat","lon","locationId"]) $("place_" + key).disabled = false;
  $("search_status").textContent = (data.cities.length ? "选择城市后，自行填写收藏名称和时区。" :
    "未找到可收藏候选，可用自行获得的坐标添加。") + " " + data.credit;
};
async function submitFinal(discardDraft = false) {
  if (busy || ended || awaitingDevice()) return;
  const fields = {_action:"submit",_revision:calendarOperation.revision,configVersion:model.configVersion ?? 0};
  for (const [scope, ids] of Object.entries(groups)) if ($(scope).checked) {
    for (const id of ids) fields[id] = $(id).value;
  }
  if (fields.qw_auth === "jwt") fields.qw_api = "";
  if (fields.ha_fleet !== undefined && !window.validateHaEditor()) return;
  if (pendingPlaces.length) fields.places = JSON.stringify(pendingPlaces);
  if (Object.keys(fields).length === 3) { $("feedback").textContent = "请选择要发送的分区或加入待确认地点。"; return; }
  if (placeDirty && !discardDraft) {
    $("draft_confirmation").hidden = false;
    $("continue_place").focus();
    return;
  }
  if (placeDirty) loadPlace();
  if (model.bases) {
    const keys = Object.entries(groups).filter(([,ids]) => ids.some(id => Object.hasOwn(fields,id))).map(([scope]) => scope);
    if (fields.places) keys.push("places");
    if (keys.some(scope => configConflicts.has(scope))) {
      $("feedback").textContent = "所选配置有冲突，请先重新读取设备当前值。";
      return;
    }
    fields.bases = JSON.stringify(Object.fromEntries(keys.map(scope => [scope,model.bases[scope]])));
    delete fields.configVersion;
  }
  await sendConfig(fields);

}
$("submit").onclick = () => submitFinal();
$("submit_without_draft").onclick = () => submitFinal(true);
$("cancel").onclick = async () => {
  const data = await request({_action:"cancel"});
  if (data) end("已取消",data.message);
};

{{CALENDAR_SCRIPT}}
{{LAYOUT_SCRIPT}}
layoutControls();
initializeExtraPages();
const initialPage = history.state?.portalPage || model.initialTab || "home";
history.replaceState({portalPage:initialPage}, "");
window.addEventListener("popstate", event => openTab(event.state?.portalPage || "home", "none"));
openTab(initialPage, "none");
scheduleConfigRead(300);
scheduleLayoutRead(400);
document.addEventListener("visibilitychange", () => scheduleLayoutRead(500));
window.addEventListener("online", () => scheduleLayoutRead(500));
renderControls();
const timer = setInterval(() => { renderState(); if (ended) clearInterval(timer); },1000);
renderState();
scheduleWeatherRead(500);
