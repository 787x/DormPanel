const configStorage = portalStorage + "config";
const configConflicts = new Set();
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
          configDrafts.delete(scope);
          for (const id of ids) if (secrets.includes(id)) $(id).value = "";
        }
      }
      if (fields.places === JSON.stringify(pendingPlaces)) {
        pendingPlaces.length = 0;
        renderQueue();
      }

    }
    const conflicts = reconcileConfig(data.config);
    if (conflicts) $("feedback").textContent += " · 部分草稿的设备基准已变化，请重新读取后核对。";
    rememberConfig(null);
  }
  renderControls();
  scheduleConfigRead();
  return true;
}
function reconcileConfig(current, discard = false) {
  if (!current?.bases) return false;
  if (current.ha?.fleet) window.updateHaStatus?.(current.ha);
  let conflicts = false;
  const update = {
    include_ha: () => {
      if (current.ha.fleet && window.updateHaEditor) return window.updateHaEditor(current.ha);
      if (![...$("ha_mode").options].some(option => option.value === current.ha.mode)) {
        $("ha_mode").add(new Option("首次配置时启用 HA",""));
      }
      populate("ha_",current.ha,["url","mode","weather"]);
      $("ha_status").textContent = current.ha.configured ? "已配置" : "未配置";
    },
    include_dav: () => {
      populate("dav_",current.dav,["url","username"]);
      $("dav_status").textContent = current.dav.configured ? "已配置" : "未配置或凭据不可用";
    },
    include_qw: () => {
      populate("qw_",current.qw,["host","auth","kid","iss","sub"]);
      renderAuth();
      renderKeys(current.qw.keys.find(key => key.slot === "active")?.id);
    },
    include_refresh: () => {
      $("mode").value = current.qw.mode;
      $("budget").value = current.qw.budget;
    },
    places: () => {
      model.places = current.places;
      const selected = $("place_select").value;
      $("place_select").options.length = 1;
      for (const row of model.places) $("place_select").add(new Option(row.name + " · " + row.zone,row.id));
      $("place_select").value = model.places.some(row => row.id === selected) ? selected : "";
      loadPlace();
      renderQueue();
    }
  };
  for (const [scope, apply] of Object.entries(update)) {
    if (current.bases[scope] === model.bases[scope] && scope !== "include_qw") continue;
    const dirty = scope === "places" ? placeDirty || pendingPlaces.length > 0 : configDrafts.has(scope);
    if (dirty && (!discard || current.bases[scope] === model.bases[scope])) {
      if (current.bases[scope] !== model.bases[scope]) {
        conflicts = true;
        configConflicts.add(scope);
      }
      continue;
    }
    if (scope === "places") pendingPlaces.length = 0;
    else {
      $(scope).checked = false;
      configDrafts.delete(scope);
      for (const id of groups[scope]) if (secrets.includes(id)) $(id).value = "";
    }
    apply();
    model.bases[scope] = current.bases[scope];
    configConflicts.delete(scope);
  }
  return conflicts;
}
async function reloadConfig() {
  if (busy || ended || awaitingDevice()) return;
  const data = await request({_action:"config_state"});
  if (data?.config) {
    applyStatus(data);
    const conflicts = reconcileConfig(data.config);
    if (conflicts && window.confirm("部分草稿的设备设置已经变化。放弃冲突草稿并采用设备当前值？")) {
      reconcileConfig(data.config,true);
    }
    $("feedback").textContent = reconcileConfig(data.config) ?
      "已读取设备配置。冲突草稿仍保留，提交前请核对设备当前值。" : "已读取设备当前配置。";
  }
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
  agent:"AI 智能体", dashboard:"桌面管理", preferences:"非敏感配置备份", courses:"课程与同步"};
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
async function readModule(module, preserving) {
  if (module === "dashboard") return readDashboard();
  if (module === "courses") return readCourses();
  if (["todo", "memo", "academic"].includes(module)) return readProductivity(module);
  if (ended || busy || modulePending) return;
  const previous = moduleCache.get(module);
  if (!preserving && previous?.editors.some(editor => editor.read() !== editor.field.value) &&
      !window.confirm("重新读取会替换当前编辑的值。继续吗？")) return;
  if (!preserving && previous?.drafts?.size && !window.confirm("放弃尚未解决的冲突草稿？")) return;
  $(module + "_detail").textContent = "正在读取设备状态…";
  const data = await request({_action:"management_state", module});
  if (data?.fields) {
    applyCalendarOperation(data.calendarOperation);
    renderModule(module, data);
    if (preserving) restoreModuleDrafts(module, preserving);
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
    const write = value => {
      if (!field.enabled || field.type === "select" && !field.options.some(option => option.value === value)) return false;
      if (field.type === "checkbox") input.checked = value === "true";
      else input.value = value;
      input.dispatchEvent(new Event("input"));
      return read() === value;
    };
    editors.push({field, read, write});
    return article;
  }));
  moduleCache.set(module, {data, editors});
  if (module === "agent") renderAgentHosts(data);
  if (module !== "reminders") return;
  $("reminder_unread").textContent = data.unread === null ? "提醒记录暂不可读取" : "最近提醒 · " + data.unread + " 条未读";
  const recordPicks = [];
  const records = (data.records || []).map(row => {
    const article = document.createElement("article");
    article.className = "management-field";
    const title = document.createElement("strong");
    title.textContent = row.kind + " · " + row.title;
    const detail = document.createElement("p");
    detail.textContent = new Date(row.time).toLocaleString() + " · " + row.detail;
    article.append(title, detail);
    recordPicks.push([row.id,productivityField(article,"选择此条记录","checkbox",false)]);
    if (!row.read) article.append(portalButton("标记已读", () => submitModule(module, data.version, "acknowledge", row.id)));
    article.append(portalButton("清理此条", () => submitModule(module, data.version, "clearRecord", row.id)));
    return article;
  });
  const recordSelection = () => JSON.stringify(recordPicks.filter(([,box]) => box.checked).map(([id]) => id).sort());
  editors.push({field:{key:"clearSelected",label:"选中的提醒记录",value:"[]"},read:recordSelection,write:desired => {
    const ids = JSON.parse(desired);
    if (!ids.every(id => recordPicks.some(([key]) => key === id))) return false;
    recordPicks.forEach(([id,box]) => { box.checked = ids.includes(id); });
    if (ids.length) $("reminder_unread").closest("details").open = true;
    return true;
  }});
  if (recordPicks.length) records.unshift(
    portalButton("清理选中记录", () => {
      const ids = recordSelection();
      if (ids !== "[]") submitModule(module,data.version,"clearSelected",ids);
      else $("feedback").textContent = "请先选择要清理的记录。";
    }),
    portalButton("清理全部记录", () => submitModule(module,data.version,"clearAll",""))
  );
  if (data.records?.some(row => row.read)) records.unshift(portalButton("清理已读记录",
    () => submitModule(module,data.version,"clearRead","")));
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
    return [row.id,input,row.available || row.selected];
  });
  if (!selected.length) {
    const empty = document.createElement("p");
    empty.textContent = "暂无待办来源。";
    sources.append(empty);
  }
  const value = () => JSON.stringify(selected.filter(([,input]) => input.checked).map(([id]) => id).sort());
  const previous = value();
  sources.append(portalButton("保存所选来源", () => submitModule(module,data.version,"todoSources",value(),"")));
  const write = desired => {
    const ids = JSON.parse(desired);
    if (!ids.every(id => selected.some(([key,,available]) => key === id && available))) return false;
    selected.forEach(([id,input]) => { input.checked = ids.includes(id); });
    sources.open = true;
    return true;
  };
  editors.push({field:{key:"todoSources",label:"待办提醒来源",value:previous},read:value,write});
  const previews = document.createElement("div");
  previews.className = "actions";
  const tone = editors.find(editor => editor.field.key === "tone");
  const volume = editors.find(editor => editor.field.key === "volume");
  if (tone && volume) previews.append(portalButton("在 X08E 试听当前音效", () =>
    submitModule(module,data.version,"previewSound",JSON.stringify({tone:tone.read(),volume:volume.read()}))));
  previews.append(portalButton("在 X08E 预览提醒卡片", () => submitModule(module,data.version,"previewCard","")));
  $("reminders_fields").append(previews);
  $("reminders_fields").append(sources);
}
function restoreModuleDrafts(module, drafts) {
  const latest = moduleCache.get(module);
  latest.drafts = new Map();
  const conflicts = [];
  for (const draft of drafts) {
    const editor = latest.editors.find(item => item.field.key === draft.key);
    if (editor?.field.value === draft.base && editor.write(draft.value)) continue;
    latest.drafts.set(draft.key,draft);
    conflicts.push(draft.label);
  }
  if (conflicts.length) {
    $(module + "_detail").textContent += "\n以下草稿与设备当前值或可用选项有冲突，请重新核对： " + conflicts.join("、");
    for (const draft of latest.drafts.values()) {
      const row = document.createElement("p");
      const editor = latest.editors.find(item => item.field.key === draft.key);
      row.textContent = draft.label + " · 草稿已保留。";
      if (editor) row.append(portalButton("核对后恢复草稿", () => {
        if (!window.confirm("设备基准已变化。确认将草稿作为新编辑继续核对？")) return;
        if (editor.write(draft.value)) { latest.drafts.delete(draft.key); row.remove(); }
        else row.textContent = draft.label + " · 草稿包含不可用选项，请重新选择。";
      }));
      $(module + "_fields").append(row);
    }
  }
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
      const drafts = new Map(old?.drafts);
      for (const editor of old?.editors || []) {
        const value = editor.read();
        if (value !== editor.field.value && (editor.field.key !== pending.key || value !== pending.value)) {
          drafts.set(editor.field.key,{key:editor.field.key,label:editor.field.label,base:editor.field.value,value});
        }
      }
      if (calendarTab === pending.module || old) await readModule(pending.module,[...drafts.values()]);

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
    LAYOUT:"layout", DEVICE:"device", AIRPLAY:"device", REMINDERS:"reminders", AGENT:"agent"};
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
