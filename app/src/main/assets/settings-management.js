const configStorage = portalStorage + "config";
let configPending;
try {
  const id = sessionStorage.getItem(configStorage);
  if (/^[a-f0-9]{32}$/.test(id || "")) configPending = {id};
} catch (_) {}
let configPoll;
const operationBusy = receipt => ["checking", "pending", "running"].includes(receipt?.state);
function scheduleConfigRead(delay = 3000) {
  clearTimeout(configPoll);
  if (configPending && !ended && !document.hidden && navigator.onLine) {
    configPoll = setTimeout(checkConfig, delay);
  }
}
function rememberConfig(value) {
  configPending = value;
  try {
    if (value) sessionStorage.setItem(configStorage, value.id);
    else sessionStorage.removeItem(configStorage);
  } catch (_) {}
}
function acceptConfig(data) {
  if (!data?.configReceipt || data.configReceipt.id !== configPending?.id) return false;
  applyStatus(data);
  const receipt = data.configReceipt;
  $("feedback").textContent = receipt.message || "设备未接受此次提交，可以重新发送。";
  if (!operationBusy(receipt)) {
    if (receipt.state === "success" && configPending.fields) {
      const fields = configPending.fields;
      for (const [scope, ids] of Object.entries(groups)) {
        if (ids.every(id => Object.hasOwn(fields, id) && $(id).value === fields[id])) {
          $(scope).checked = false;
          for (const id of ids) if (secrets.includes(id)) $(id).value = "";
        }
      }
      if (fields.places === JSON.stringify(pendingPlaces)) {
        pendingPlaces.length = 0;
        renderQueue();
      }
      $("ha_status").textContent = data.config.ha.configured ? "已配置" : "未配置";
      $("dav_status").textContent = data.config.dav.configured ? "已配置" : "未配置或凭据不可用";
      model.configVersion = data.config.configVersion;
      model.places = data.config.places;
      const selected = $("place_select").value;
      $("place_select").options.length = 1;
      for (const row of model.places) $("place_select").add(new Option(row.name + " · " + row.zone, row.id));
      $("place_select").value = model.places.some(row => row.id === selected) ? selected : "";
    }
    rememberConfig(null);
  }
  renderControls();
  scheduleConfigRead();
  return true;
}
async function checkConfig() {
  if (!configPending || ended) return;
  if (busy) { scheduleConfigRead(); return; }
  if (!acceptConfig(await request({_action:"config_status", _operation:configPending.id}, undefined, true)) && !ended) {
    $("feedback").textContent = "保存结果暂不确定，正在核对设备回执。";
    scheduleConfigRead(6000);
  }
}
async function sendConfig(fields) {
  const id = portalId();
  rememberConfig({id, fields});
  $("feedback").textContent = "正在发送配置…";
  let rejected = false;
  const data = await request({...fields, _operation:id}, (code) => { rejected = [400, 413, 422].includes(code); });
  if (acceptConfig(data) || ended) return;
  if (rejected) {
    rememberConfig(null);
    renderControls();
    applyStatus(await request({_action:"status"}, undefined, true));
  } else {
    $("feedback").textContent = "保存结果暂不确定，正在核对设备回执。";
    scheduleConfigRead(500);
  }
}
document.addEventListener("visibilitychange", () => scheduleConfigRead(300));
window.addEventListener("online", () => scheduleConfigRead(300));

const managementPages = {device:"设备设置", reminders:"提醒", todo:"待办", memo:"备忘", academic:"作业与考试",
  dashboard:"桌面管理", preferences:"非敏感配置备份", courses:"课程与同步"};
const moduleCache = new Map();
let modulePending;
let modulePoll;
try {
  const stored = JSON.parse(sessionStorage.getItem(portalStorage + "management"));
  if (Object.hasOwn(managementPages, stored?.module) && /^[a-f0-9]{32}$/.test(stored.id)) modulePending = stored;
} catch (_) {}

function extraPages() { return Object.keys(managementPages); }
function openExtraPage(id) {
  if (Object.hasOwn(managementPages, id) && id !== "preferences" && !moduleCache.has(id) && !ended) readModule(id);
}
function initializeExtraPages() {
  Object.assign(pages, managementPages);
  document.querySelectorAll("[data-module-read]").forEach(button => {
    button.onclick = () => readModule(button.dataset.moduleRead);
  });
  for (const module of ["todo", "memo"]) {
    $(module + "_source").onchange = event => readProductivity(module, event.target.value);
  }
  scheduleModuleRead(300);
  initializeTransfers();
}
function portalButton(label, click) {
  const button = document.createElement("button");
  button.type = "button";
  button.textContent = label;
  button.onclick = click;
  return button;
}
async function readModule(module) {
  if (module === "dashboard") return readDashboard();
  if (module === "courses") return readCourses();
  if (["todo", "memo", "academic"].includes(module)) return readProductivity(module);
  if (ended || busy || modulePending) return;
  const previous = moduleCache.get(module);
  if (previous?.editors.some(editor => editor.read() !== editor.field.value) &&
      !window.confirm("重新读取会替换当前编辑的值。继续吗？")) return;
  $(module + "_detail").textContent = "正在读取设备状态…";
  const data = await request({_action:"management_state", module});
  if (data?.fields) {
    applyCalendarOperation(data.calendarOperation);
    renderModule(module, data);
  } else if (!ended) $(module + "_detail").textContent = "读取失败，请检查连接后重试。";
}
function renderModule(module, data) {
  const editors = [];
  $(module + "_detail").textContent = data.detail || "";
  $(module + "_fields").replaceChildren(...data.fields.map(field => {
    const article = document.createElement("article");
    article.className = "management-field";
    const label = document.createElement("label");
    label.textContent = field.label;
    const input = document.createElement(field.type === "select" ? "select" : "input");
    if (field.type === "select") {
      for (const option of field.options) input.add(new Option(option.label, option.value));
    } else input.type = field.type;
    if (field.type === "number") { input.min = field.min; input.max = field.max; }
    if (field.type === "text") input.maxLength = field.max;
    if (field.type === "checkbox") input.checked = field.value === "true";
    else input.value = field.value;
    input.disabled = !field.enabled;
    const read = () => field.type === "checkbox" ? String(input.checked) : input.value;
    const button = portalButton("申请保存", () => submitModule(module, data.version, field.key, read()));
    button.disabled = !field.enabled || read() === field.value;
    input.oninput = () => { button.disabled = read() === field.value; };
    label.append(input);
    article.append(label, button);
    editors.push({field, input, read});
    return article;
  }));
  moduleCache.set(module, {data, editors});
  if (module !== "reminders") return;
  $("reminder_unread").textContent = data.unread === null ? "提醒记录暂不可读取" : "最近提醒 · " + data.unread + " 条未读";
  const records = (data.records || []).map(row => {
    const article = document.createElement("article");
    article.className = "management-field";
    const title = document.createElement("strong");
    title.textContent = row.kind + " · " + row.title;
    const detail = document.createElement("p");
    detail.textContent = new Date(row.time).toLocaleString() + " · " + row.detail;
    article.append(title, detail);
    if (!row.read) article.append(portalButton("标记已读", () => submitModule(module, data.version, "acknowledge", row.id)));
    article.append(portalButton("清理此条", () => submitModule(module, data.version, "clearRecord", row.id)));
    return article;
  });
  if (data.unread) records.unshift(portalButton("全部标记已读", () => submitModule(module, data.version, "acknowledgeAll", "")));
  if (data.detail && data.journalWarning) records.unshift(portalButton("重试记录存储", () => submitModule(module, data.version, "retryRecords", "")));
  $("reminder_records").replaceChildren(...records);
  const sources = document.createElement("details");
  const title = document.createElement("summary");
  title.textContent = "待办提醒来源";
  sources.append(title);
  const selected = (data.todoSources || []).map(row => {
    const input = productivityField(sources, row.label + " · " + row.status, "checkbox", row.selected);
    input.disabled = !row.selected && !row.available;
    return [row.id,input];
  });
  if (!selected.length) {
    const empty = document.createElement("p");
    empty.textContent = "暂无待办来源。";
    sources.append(empty);
  }
  const value = () => JSON.stringify(selected.filter(([,input]) => input.checked).map(([id]) => id));
  const previous = value();
  sources.append(portalButton("保存所选来源", () => submitModule(module,data.version,"todoSources",value(),"")));
  editors.push({field:{key:"todoSources",value:previous},read:value});
  $("reminders_fields").append(sources);
}
function rememberModule(value) {
  modulePending = value;
  try {
    if (value) sessionStorage.setItem(portalStorage + "management", JSON.stringify({id:value.id, module:value.module}));
    else sessionStorage.removeItem(portalStorage + "management");
  } catch (_) {}
}
function scheduleModuleRead(delay = 3000) {
  clearTimeout(modulePoll);
  if (modulePending && !ended && !document.hidden && navigator.onLine) modulePoll = setTimeout(checkModule, delay);
}
async function checkModule() {
  if (!modulePending || ended) return;
  if (busy) { scheduleModuleRead(); return; }
  const response = await request({_action:"management_status", _operation:modulePending.id}, undefined, true);
  if (!await acceptModule(response) && !ended) {
    $("feedback").textContent = "操作结果暂不确定，正在核对设备回执。";
    scheduleModuleRead(6000);
  }
}
async function acceptModule(data) {
  if (!data?.receipt || data.receipt.id !== modulePending?.id) return false;
  applyCalendarOperation(data.calendarOperation);
  const receipt = data.receipt;
  $("feedback").textContent = receipt.message || "设备未接受此次提交，可以重新发送。";
  if (!operationBusy(receipt)) {
    const pending = modulePending;
    rememberModule(null);
    if (["success", "saved_pending"].includes(receipt.state)) {
      if (pending.module === "courses") {
        if (courseDraft?.() === pending.value) courseDraft = null;
        await readCourses(true);
        renderControls();
        return true;
      }
      if (pending.module === "dashboard") {
        if (dashboardDraft?.() === pending.value) dashboardDraft = null;
        await readDashboard(true);
        renderControls();
        return true;
      }
      if (["memo","todo","academic"].includes(pending.module) && pending.target !== undefined) {
        await refreshProductivityAfterSave(pending);
        renderControls();
        return true;
      }
      const old = moduleCache.get(pending.module);
      const drafts = old?.editors.filter(editor => editor.read() !== editor.field.value &&
        (editor.field.key !== pending.key || editor.read() !== pending.value)) || [];
      if (old) moduleCache.delete(pending.module);
      if (calendarTab === pending.module || drafts.length) {
        await readModule(pending.module);
        const latest = moduleCache.get(pending.module);
        for (const draft of drafts) {
          const editor = latest?.editors.find(item => item.field.key === draft.field.key);
          if (!editor?.input || !draft.input || editor.field.value !== draft.field.value) continue;
          if (editor.field.type === "checkbox") editor.input.checked = draft.input.checked;
          else editor.input.value = draft.input.value;
          editor.input.dispatchEvent(new Event("input"));
        }
      }
    }
  }
  renderControls();
  scheduleModuleRead();
  return true;
}
async function submitModule(module, version, key, value, target) {
  if (busy || ended || awaitingDevice() || modulePending) return;
  const id = portalId();
  if (module === "reminders") target = "";
  rememberModule({id, module, key, value, target});
  $("feedback").textContent = "正在发送操作…";
  let rejected = false;
  const data = await request({_action:"management_submit", module, version, key, value,
    ...(target !== undefined ? {target} : {}),
    _operation:id, _revision:calendarOperation.revision}, code => { rejected = [400,413,422].includes(code); });
  if (await acceptModule(data) || ended) return;
  if (rejected) {
    rememberModule(null);
    renderControls();
    applyStatus(await request({_action:"status"}, undefined, true));
  } else scheduleModuleRead(500);
}
document.addEventListener("visibilitychange", () => scheduleModuleRead(300));
window.addEventListener("online", () => scheduleModuleRead(300));

function renderDiagnosticSnapshot(snapshot) {
  if (!snapshot) return;
  $("diagnostic_summary").textContent = new Date(snapshot.capturedAt).toLocaleString() + " · " +
    snapshot.counts.map(row => row.label + " " + row.count).join(" · ");
  const destinations = {HA:"ha", WEATHER:"weather", SYNC:"courses", CALENDAR:"calendar",
    LAYOUT:"layout", DEVICE:"device", AIRPLAY:"device", REMINDERS:"reminders"};
  $("diagnostic_modules").replaceChildren(...snapshot.modules.map(module => {
    const details = document.createElement("details");
    const title = document.createElement("summary");
    title.textContent = module.label + " · " + module.health;
    details.append(title);
    for (const row of module.rows) {
      const detail = document.createElement("p");
      detail.textContent = row.title + " · " + row.health + "\n" + row.detail +
        (row.updated ? "\n最近记录 " + new Date(row.updated).toLocaleString() : "");
      details.append(detail);
    }
    if (destinations[module.id]) details.append(portalButton("打开相关设置", () => openTab(destinations[module.id])));
    return details;
  }));
}
