function calendarWaiting() { return ["checking", "pending", "running"].includes(calendarOperation.state); }
function openCalendarPage(page) {
  const enteringSource = calendarPage !== page && ["f1", "icloud", "webcal", "ics"].includes(page);
  calendarPage = page;
  if (calendarTab === "calendar" && enteringSource) requestCalendarRead();
  scheduleCalendarRead();
  document.querySelectorAll("[data-calendar]").forEach(button => {
    const selected = button.dataset.calendar === page;
    button.setAttribute("aria-pressed", selected);
    $("calendar_" + button.dataset.calendar).hidden = !selected;
  });
}
document.querySelectorAll("[data-calendar]").forEach(button => {
  button.onclick = () => openCalendarPage(button.dataset.calendar);
});
function readDisplay() {
  return Object.fromEntries(displayKeys.map(key => [key, key === "week" ? $(key).value === "true" : $(key).checked]));
}
function showDisplay() {
  const saved = calendarState.display;
  if (!displayDraft) displayDraft = {saved, values: saved};
  for (const key of displayKeys) {
    if (key === "week") $(key).value = String(displayDraft.values[key]);
    else $(key).checked = displayDraft.values[key];
  }
}
for (const key of displayKeys) $(key).onchange = () => {
  displayDraft.values = readDisplay();
  reconcileDisplayDraft();
  if (!displayDraft) showDisplay();
  renderCalendarControls();
};
function displayDirty() {
  return displayDraft && displayKeys.some(key => displayDraft.values[key] !== displayDraft.saved[key]);
}
function displayStale() {
  return displayDirty() && displayDraft.saved.version !== calendarState.display.version;
}
function reconcileDisplayDraft() {
  if (!displayDirty() || displayKeys.every(key => displayDraft.values[key] === calendarState.display[key])) {
    displayDraft = null;
  }
}
function choice(parent, text, value, checked, change) {
  const label = document.createElement("label");
  label.className = "choice";
  const input = document.createElement("input");
  input.type = "checkbox";
  input.value = value;
  input.checked = checked;
  input.onchange = () => change(input.checked);
  label.append(input, document.createTextNode(text));
  parent.append(label);
}
function showF1() {
  const saved = calendarState.f1;
  $("f1_missing").hidden = Boolean(saved);
  $("f1_content").hidden = !saved;
  if (!saved) return;
  if (!f1Draft) f1Draft = {saved, enabled:saved.enabled, types:new Set(saved.types)};
  $("f1_enabled").checked = f1Draft.enabled;
  $("f1_types").replaceChildren();
  for (const [type, label] of Object.entries(saved.labels)) {
    choice($("f1_types"), label, type, f1Draft.types.has(type), checked => {
      if (checked) f1Draft.types.add(type); else f1Draft.types.delete(type);
      renderCalendarControls();
    });
  }
  const year = Number($("f1_year").value);
  $("f1_year").replaceChildren(...saved.seasons.map(season => new Option(season.year + " 赛季", season.year)));
  $("f1_year").value = saved.seasons.some(season => season.year === year) ? year : saved.currentYear;
  showRounds();
  showF1Center();
}
let f1CenterDraft = null;
const f1CenterFields = ["f1_drivers", "f1_teams", "f1_favorites", "f1_time", "f1_policy", "f1_target",
  "f1_spoilers", "f1_remind_mode", "f1_remind_lead"];
function f1CenterValues(saved) {
  return {f1_drivers:saved.drivers.join(","), f1_teams:saved.teams.join(","), f1_favorites:saved.grandsPrix.join(","),
    f1_time:saved.time, f1_policy:saved.refresh, f1_target:saved.target, f1_spoilers:saved.spoilers,
    f1_remind_mode:saved.reminders.mode, f1_remind_lead:String(saved.reminders.lead),
    f1_remind_types:saved.reminders.types.join(",")};
}
function f1CenterDirty() {
  if (!f1CenterDraft) return false;
  const original = f1CenterValues(f1CenterDraft.saved);
  return Object.keys(original).some(key => original[key] !== f1CenterDraft.values[key]);
}
function showF1Center() {
  const saved = calendarState?.f1?.center;
  if (!saved) return;
  if (!f1CenterDraft || !f1CenterDirty()) f1CenterDraft = {saved, values:f1CenterValues(saved)};
  const values = f1CenterDraft.values;
  for (const key of f1CenterFields) {
    const field = $(key);
    if (key === "f1_spoilers") field.checked = values[key];
    else if (field !== document.activeElement && field.value !== values[key]) field.value = values[key];
  }
  const types = new Set(values.f1_remind_types.split(",").filter(Boolean));
  $("f1_remind_types").replaceChildren();
  for (const [id, label] of Object.entries(calendarState.f1.labels)) {
    choice($("f1_remind_types"), label, id, types.has(id), checked => {
      if (checked) types.add(id); else types.delete(id);
      values.f1_remind_types = Object.keys(calendarState.f1.labels).filter(type => types.has(type)).join(",");
      renderCalendarControls();
    });
  }
  const people = calendarState.f1.people;
  for (const [id, items] of [["f1_driver_choice", people.drivers], ["f1_team_choice", people.constructors],
    ["f1_race_choice", season()?.rounds?.map(item => ({id:item.id, label:item.name}))]]) {
    const selected = $(id).value;
    sourceOptions(id, (items ?? []).map(item => [item.id, item.label]), selected);
  }
  const api = calendarState.f1.api;
  $("f1_api").textContent = ["Jolpica F1 · CC BY-NC-SA 4.0", api.online ? "" : "离线",
    api.success ? "最近成功 " + api.success : "暂无赛事数据更新时间",
    api.cacheBytes == null ? "" : "缓存 " + Math.round(api.cacheBytes / 1024) + " KiB",
    api.error ?? "", api.retry ? "退避至 " + api.retry : ""].filter(Boolean).join(" · ");
}
for (const key of f1CenterFields) $(key).oninput = () => {
  if (!f1CenterDraft) return;
  f1CenterDraft.values[key] = key === "f1_spoilers" ? $(key).checked : $(key).value;
  renderCalendarControls();
};
for (const [button, select, field] of [["f1_add_driver", "f1_driver_choice", "f1_drivers"],
  ["f1_add_team", "f1_team_choice", "f1_teams"], ["f1_add_race", "f1_race_choice", "f1_favorites"]]) {
  $(button).onclick = () => {
    const item = $(select).value;
    if (!item || !f1CenterDraft) return;
    const picked = new Set(f1CenterDraft.values[field].split(",").map(value => value.trim()).filter(Boolean));
    picked.add(item);
    $(field).value = f1CenterDraft.values[field] = [...picked].join(",");
    renderCalendarControls();
  };
}
$("f1_center_save").onclick = () => submitCalendar("f1_center", f1CenterDraft.saved.version, f1CenterDraft.values);
$("f1_center_reset").onclick = () => { f1CenterDraft = null; showF1Center(); renderCalendarControls(); };
function f1Dirty() {
  return f1Draft && (f1Draft.enabled !== f1Draft.saved.enabled ||
    f1Draft.types.size !== f1Draft.saved.types.length || f1Draft.saved.types.some(type => !f1Draft.types.has(type)));
}
$("f1_enabled").onchange = () => { f1Draft.enabled = $("f1_enabled").checked; renderCalendarControls(); };
function season() { return calendarState?.f1?.seasons.find(row => row.year === Number($("f1_year").value)); }
function roundDraft() { return roundDrafts.get(season()?.year); }
function roundsDirty(draft) {
  return draft && (draft.mode !== (draft.saved.selected === null ? "all" : "custom") ||
    draft.mode === "custom" && (draft.picked.size !== draft.saved.selected?.length ||
      draft.saved.selected.some(id => !draft.picked.has(id))));
}
function showRounds() {
  const saved = season();
  if (!saved) return;
  if (!roundDrafts.has(saved.year)) roundDrafts.set(saved.year, {
    saved, mode:saved.selected === null ? "all" : "custom", picked:new Set(saved.selected ?? saved.available)
  });
  const draft = roundDraft();
  $("f1_status").textContent = [
    saved.refreshStatus ?? "",
    saved.loading ? "正在加载或刷新" : "",
    saved.unavailable ? "数据源暂未发布赛程" : saved.failed ? "刷新失败" : "",
    saved.updated ? (saved.stale ? "正在使用可能过期的缓存" : "已有赛程缓存") + " · " + saved.updated : "暂无可用缓存",
    saved.feed,
    !saved.refresh && !saved.loading && calendarState.f1.enabled ? "暂不能手动刷新" : ""
  ].filter(Boolean).join(" · ");
  $("f1_mode").value = draft.mode;
  $("round_choices").hidden = draft.mode !== "custom" || !saved.rounds.length;
  $("f1_rounds").replaceChildren();
  for (const row of saved.rounds) {
    choice($("f1_rounds"), row.date + " · " + row.name + (row.provisional ? "（日期暂定）" : ""),
      row.id, draft.picked.has(row.id), checked => {
        if (checked) draft.picked.add(row.id); else draft.picked.delete(row.id);
        renderCalendarControls();
      });
  }
}
$("f1_year").onchange = () => { showRounds(); showF1Center(); renderCalendarControls(); requestCalendarRead(); };
$("f1_mode").onchange = () => { roundDraft().mode = $("f1_mode").value; showRounds(); renderCalendarControls(); };
$("round_all").onclick = () => {
  roundDraft().picked = new Set([...roundDraft().picked, ...season().available]);
  showRounds(); renderCalendarControls();
};
$("round_none").onclick = () => { roundDraft().picked.clear(); showRounds(); renderCalendarControls(); };
function showBirthdays() {
  const warning = $("birthday_warning");
  warning.textContent = calendarState.warning;
  warning.hidden = !calendarState.warning;
  const list = $("birthday_list");
  list.replaceChildren();
  if (!calendarState.birthdays.length) list.textContent = "暂无可管理的生日。";
  for (const record of calendarState.birthdays) {
    const article = document.createElement("article");
    const heading = document.createElement("strong");
    heading.textContent = record.name;
    const date = document.createElement("p");
    date.textContent = record.label + (record.year ? " · 出生年 " + record.year : "") +
      (record.next ? " · 下次 " + record.next : " · 暂无可计算的下次日期");
    const actions = document.createElement("div");
    actions.className = "actions";
    for (const action of ["编辑", "删除"]) {
      const button = document.createElement("button");
      button.type = "button";
      button.dataset.birthdayAction = "";
      button.textContent = action;
      button.setAttribute("aria-label", action + record.name + "的生日");
      button.onclick = () => {
        if (action === "编辑") editBirthday(record);
        else if (window.confirm("删除「" + record.name + "」在本机的生日和日历提醒？还需要在 X08E 确认。")) {
          submitCalendar("birthday_delete", record.version, {birthday_id:record.id});
        }
      };
      actions.append(button);
    }
    article.append(heading, date);
    if (record.notes) {
      const notes = document.createElement("p");
      notes.className = "birthday-note";
      notes.textContent = record.notes;
      article.append(notes);
    }
    article.append(actions);
    list.append(article);
  }
}
function calendarModeLabel() {
  const lunar = $("birthday_calendar").value === "LUNAR";
  $("leap_label").hidden = !lunar;
  $("birthday_year_label").textContent = (lunar ? "农历" : "公历") + "出生年（可选）";
  $("birthday_day").max = lunar ? 30 : 31;
}
function editBirthday(record) {
  if (birthdayDraft?.dirty && !window.confirm("放弃当前生日草稿？")) return;
  birthdayDraft = {record, dirty:false, initialDate:!record, calendar:record?.calendar ?? "GREGORIAN"};
  $("birthday_title").textContent = record ? "编辑生日" : "添加生日";
  $("birthday_name").value = record?.name ?? "";
  $("birthday_calendar").value = birthdayDraft.calendar;
  $("birthday_month").value = record?.month ?? calendarState.date.month;
  $("birthday_day").value = record?.day ?? calendarState.date.day;
  $("birthday_leap").checked = record?.leap ?? false;
  $("birthday_year").value = record?.year ?? "";
  $("birthday_notes").value = record?.notes ?? "";
  calendarModeLabel();
  $("birthday_form").hidden = false;
  $("birthday_name").focus();
  renderCalendarControls();
}
$("birthday_add").onclick = () => editBirthday(null);
$("birthday_reset").onclick = () => {
  birthdayDraft = null; $("birthday_form").hidden = true; $("birthday_add").focus();
};
for (const key of ["name", "month", "day", "leap", "year", "notes"]) $("birthday_" + key).oninput = () => {
  birthdayDraft.dirty = true;
  if (["month", "day", "leap", "year"].includes(key)) birthdayDraft.initialDate = false;
  renderCalendarControls();
};
$("birthday_calendar").onchange = () => {
  const next = $("birthday_calendar").value;
  const converted = next === "LUNAR" ? calendarState.lunar : calendarState.date;
  const inherited = birthdayDraft.initialDate && converted;
  if (!inherited && !window.confirm("切换历法后，请重新填写月日、闰月和可选出生年份。继续切换？")) {
    $("birthday_calendar").value = birthdayDraft.calendar;
    return;
  }
  birthdayDraft.initialDate = Boolean(inherited);
  birthdayDraft.calendar = next;
  birthdayDraft.dirty = true;
  $("birthday_month").value = inherited ? converted.month : "";
  $("birthday_day").value = inherited ? converted.day : "";
  $("birthday_leap").checked = Boolean(inherited && converted.leap);
  $("birthday_year").value = "";
  calendarModeLabel();
  renderCalendarControls();
  if (!inherited) $("birthday_month").focus();
};
function calendarDrafts() {
  return {
    display:displayDirty(),
    f1:f1Dirty() || f1CenterDirty() || [...roundDrafts.values()].some(roundsDirty),
    birthdays:birthdayDraft?.dirty,
    icloud:cloudAccountDraft || cloudSelectionDraft || cloudIntervalDraft,
    webcal:webcalDrafts.size || webcalLinkDraft,
    ics:icsDrafts.size || icsUpload || icsExportDirty()
  };
}
function renderCalendarControls() {
  const locked = ended || busy || awaitingDevice();
  $("calendar_read").disabled = ended || busy;
  if (!calendarState) return;
  for (const id of ["display_fields","f1_fields","birthday_fields","birthday_add","birthday_save","birthday_reset"]) $(id).disabled = locked;
  for (const button of document.querySelectorAll("[data-birthday-action]")) button.disabled = locked;
  const displayChanged = displayDirty(), f1Changed = f1Dirty(), roundChanged = roundsDirty(roundDraft());
  const staleDisplay = displayStale();
  $("display_save").disabled = locked || !displayChanged || staleDisplay;
  $("display_reset").disabled = locked || !displayChanged;
  const staleF1 = f1Changed && f1Draft.saved.version !== calendarState.f1.version;
  const staleRounds = roundChanged && roundDraft().saved.version !== season()?.version;
  $("f1_save").disabled = locked || !f1Changed || staleF1;
  $("f1_reset").disabled = locked || !f1Changed;
  const centerChanged = f1CenterDirty();
  const centerStale = centerChanged && f1CenterDraft.saved.version !== calendarState.f1?.center?.version;
  $("f1_center_fields").disabled = locked || !calendarState.f1?.center;
  $("f1_center_save").disabled = locked || !centerChanged || centerStale;
  $("f1_center_reset").disabled = locked || !centerChanged;
  $("f1_center_dirty").textContent = centerStale ? "设备上的 F1 中心偏好已变化，请取消草稿后重新核对。" :
    centerChanged ? "有未保存的 F1 中心偏好" : "F1 中心偏好已保存";
  $("display_dirty").textContent = staleDisplay ? "设备上的日历显示设置已变化，草稿已保留。请取消更改后重新核对。" :
    displayChanged ? "有未保存的显示设置" : "显示设置已保存";
  $("f1_dirty").textContent = staleF1 ? "设备上的 F1 设置已变化，草稿已保留。请取消更改后重新核对。" :
    f1Changed ? "有未保存的 F1 显示设置" : "F1 显示设置已保存";
  $("birthday_dirty").textContent = birthdayDraft?.dirty ? "有未保存的生日更改" : "";
  $("round_fields").disabled = locked || !season()?.rounds.length;
  $("round_save").disabled = $("round_fields").disabled || !roundChanged || staleRounds;
  $("round_reset").disabled = locked || !roundChanged;
  $("f1_refresh").disabled = locked || !season()?.refresh;
  const noRounds = roundDraft()?.mode === "custom" && !roundDraft().picked.size;
  $("round_dirty").textContent = staleRounds ? "设备上的分站或筛选已变化，草稿已保留。请取消更改后重新核对。" :
    (roundChanged ? "有未保存的分站筛选" : "分站筛选已保存") +
    (noRounds ? " · 不显示任何分站" : "");
  const sourceLocked = ended || awaitingDevice() || busy && !quietCalendarRead;
  renderSourceControls(sourceLocked);
  renderIcsControls(sourceLocked);
  const marked = calendarDrafts();
  for (const button of document.querySelectorAll("[data-calendar]")) {
    button.textContent = button.dataset.label + (marked[button.dataset.calendar] ? " · 草稿" : "");
  }
}
for (const button of document.querySelectorAll("[data-calendar]")) button.dataset.label = button.textContent;
function applyCalendarOperation(operation) {
  if (!operation) return;
  calendarOperation = operation;
  renderCalendarProgress();
}
function renderCalendarProgress() {
  $("calendar_progress").textContent = receiptMessage || calendarOperation?.message || "已连接 X08E，可查看和修改日历设置";
}
function acceptCalendar(data) {
  if (!data?.calendar) return;
  calendarState = data.calendar;
  showWebcalPreview(data.webcalPreview);
  applyStatus(data);
  if (submitted?.receipt) {
    if (submitted.receipt.state === "success") {
      if (submitted.kind === "icloud_connect") { cloudAccountDraft = null; $("icloud_account").reset(); }
      if (submitted.kind === "icloud_selection") cloudSelectionDraft = null;
      if (submitted.kind === "icloud_interval") cloudIntervalDraft = null;
      if (["webcal_configure", "webcal_delete"].includes(submitted.kind)) webcalDrafts.delete(submitted.source);
      if (["ics_configure", "ics_delete"].includes(submitted.kind)) icsDrafts.delete(submitted.source);
      if (submitted.kind === "ics_import") clearIcsUpload();
      if (submitted.kind === "ics_export" && calendarState.ics?.download?.id === submitted.id && icsExport) {
        icsExportBaseline = icsExport;
      }
      if (submitted.kind === "display") displayDraft = null;
      if (submitted.kind === "f1_settings") f1Draft = null;
      if (submitted.kind === "f1_center") f1CenterDraft = null;
      if (submitted.kind === "f1_rounds") roundDrafts.delete(submitted.year);
      if (submitted.kind === "birthday_save") {
        birthdayDraft = null;
        $("birthday_form").hidden = true;
      }
    }
    rememberSubmission(null);
  }
  reconcileDisplayDraft();
  if (!f1Dirty()) f1Draft = null;
  for (const [year, draft] of roundDrafts) if (!roundsDirty(draft)) roundDrafts.delete(year);
  showDisplay();
  showF1();
  showBirthdays();
  showCloudSources();
  showWebcalSources();
  showIcsSources();
  $("calendar_content").hidden = false;
  renderControls();
  scheduleCalendarRead();
}
async function acceptReceipt(data) {
  if (!submitted || data?.calendarReceipt?.id !== submitted.id) return false;
  applyStatus(data);
  showWebcalPreview(data.webcalPreview);
  const receipt = data.calendarReceipt;
  receiptMessage = data.webcalPreview ? "订阅检查完成，请在 X08E 核对预览并确认保存。" : receipt.message || "设备未接受上次提交，可以重新发送。";
  if (submitted.kind === "ics_import" && icsUpload) {
    icsUploadMessage = receiptMessage;
    renderCalendarControls();
  }
  if (!["checking", "pending", "running"].includes(receipt.state)) {
    submitted.receipt = receipt;
    if (receipt.state === "success" && submitted.kind === "webcal_link") clearWebcalLink();
    await readCalendar();
  }
  renderCalendarProgress();
  scheduleCalendarRead();
  return true;
}
function viewingF1() {
  return calendarTab === "calendar" && calendarPage === "f1";
}
function viewingSources() {
  return calendarTab === "calendar" && ["icloud", "webcal", "ics"].includes(calendarPage);
}
function canReadCalendar() { return !ended && !document.hidden && navigator.onLine; }
function scheduleCalendarRead() {
  clearTimeout(calendarPoll);
  if (!canReadCalendar()) return;
  if (submitted || calendarTab === "calendar" && calendarWaiting()) {
    calendarPoll = setTimeout(pollCalendarOperation, disconnected || !calendarWaiting() ? 8000 : 4000);
  } else if (viewingF1()) {
    const delay = disconnected ? 30000 : season()?.loading ? 4000 : 25000;
    calendarPoll = setTimeout(readCalendar, delay);
  } else if (viewingSources()) {
    const cloud = calendarState?.icloud, webcal = calendarState?.webcal, ics = calendarState?.ics;
    const updating = calendarPage === "icloud" ? cloud?.busy || cloud?.syncing :
      calendarPage === "webcal" ? webcal?.busy || webcal?.sources.some(source => source.refreshing) : ics?.loading;
    const delay = disconnected ? 30000 : updating ? 3000 : 15000;
    calendarPoll = setTimeout(() => {
      if (viewingSources() && canReadCalendar()) readCalendar(true);
    }, delay);
  }
}
async function pollCalendarOperation(readSnapshot = false) {
  if (!canReadCalendar()) return;
  if (busy) { scheduleCalendarRead(); return; }
  if (submitted?.receipt) { await readCalendar(); return; }
  const data = await request(submitted ? {_action:"calendar_status", _operation:submitted.id} : {_action:"status"});
  if (ended) return;
  if (submitted) {
    if (await acceptReceipt(data)) {
      if (readSnapshot && submitted && !submitted.receipt) await readCalendar();
      return;
    }
    receiptMessage = "提交结果暂不确定，正在核对设备状态。请保留当前页面。";
    renderCalendarProgress();
  } else if (data) {
    applyStatus(data);
    if (calendarTab === "calendar" && !calendarWaiting()) await readCalendar();
  }
  scheduleCalendarRead();
}
function requestCalendarRead() {
  if (!canReadCalendar()) return;
  if (busy) calendarReadQueued = true;
  else if (submitted) pollCalendarOperation(true);
  else readCalendar();
}
async function readCalendar(quiet = false) {
  if (!canReadCalendar()) return;
  if (busy) { scheduleCalendarRead(); return; }
  clearTimeout(calendarPoll);
  const data = await request({_action:"calendar_state"}, undefined, quiet);
  if (data?.calendar) acceptCalendar(data);
  else if (!ended) {
    if (data) {
      disconnected = true;
      renderState();
      $("feedback").textContent = "未能读取完整的日历状态，请稍后重试。";
    }
    if (!receiptMessage) $("calendar_progress").textContent = $("feedback").textContent;
    scheduleCalendarRead();
  }
}
function portalId() {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, "0")).join("");
}
async function submitCalendar(kind, version, values) {
  if (ended || busy || awaitingDevice()) return;
  clearTimeout(calendarPoll);
  const id = portalId();
  rememberSubmission({id, kind, year:Number(values.f1_year), source:values.webcal_id ?? values.ics_id});
  receiptMessage = "正在发送操作…";
  renderCalendarProgress();
  let rejection;
  const data = await request({_action:"calendar_submit", _operation:id, _revision:calendarOperation.revision, kind, version, ...values},
    (code, detail) => { if ([400, 413, 422].includes(code)) rejection = detail.message || "提交内容过长。"; });
  if (ended || await acceptReceipt(data)) return;
  if (rejection) {
    rememberSubmission(null);
    receiptMessage = rejection;
    renderControls();
    const field = document.querySelector("[aria-invalid=true]");
    if (field) field.focus();
    renderCalendarProgress();
    if (kind === "webcal_link" || kind.startsWith("ics_")) await readCalendar(true); else scheduleCalendarRead();
  } else {
    receiptMessage = "提交结果暂不确定，正在核对设备状态。请保留当前页面。";
    renderCalendarProgress();
    await pollCalendarOperation();
  }
}
document.addEventListener("visibilitychange", () => {
  scheduleCalendarRead();
  if (!document.hidden && !ended && navigator.onLine && (submitted || calendarTab === "calendar")) {
    requestCalendarRead();
  }
});
window.addEventListener("offline", scheduleCalendarRead);
window.addEventListener("online", () => {
  if (!document.hidden && !ended && (submitted || calendarTab === "calendar")) requestCalendarRead();
});
$("calendar_read").onclick = requestCalendarRead;
$("display_save").onclick = () => {
  if (displayDirty() && !displayStale()) submitCalendar("display", displayDraft.saved.version, readDisplay());
};
$("display_reset").onclick = () => { displayDraft = null; showDisplay(); renderCalendarControls(); };
$("f1_save").onclick = () => submitCalendar("f1_settings", f1Draft.saved.version,
  {f1_enabled:f1Draft.enabled, f1_types:[...f1Draft.types].join(",")});
$("f1_reset").onclick = () => { f1Draft = null; showF1(); renderCalendarControls(); };
$("round_save").onclick = () => submitCalendar("f1_rounds", roundDraft().saved.version, {
  f1_year:season().year, f1_mode:roundDraft().mode,
  f1_rounds:roundDraft().mode === "custom" ? [...roundDraft().picked].join(",") : ""
});
$("round_reset").onclick = () => { roundDrafts.delete(season().year); showRounds(); renderCalendarControls(); };
$("f1_refresh").onclick = () => submitCalendar("f1_refresh", calendarState.f1.version, {f1_year:season().year});
$("birthday_form").onsubmit = event => {
  event.preventDefault();
  if (!birthdayDraft) return;
  const record = birthdayDraft.record;
  const fields = {birthday_id:record?.id ?? "", birthday_leap:$("birthday_leap").checked};
  for (const key of ["name","calendar","month","day","year","notes"]) fields["birthday_" + key] = $("birthday_" + key).value;
  if (record && fields.birthday_notes === record.notes.replace(/\r\n?/g, "\n")) fields.birthday_notes = record.notes;
  submitCalendar("birthday_save", record?.version ?? "", fields);
};
function sourceOptions(id, items, selected) {
  const select = $(id);
  if (items.length !== select.options.length || items.some(([value, label], i) =>
    String(value) !== select.options[i].value || label !== select.options[i].text)) {
    select.replaceChildren(...items.map(([value, label]) => new Option(label, value)));
  }
  if (select.value !== String(selected) && items.some(([value]) => String(value) === String(selected))) select.value = selected;
}
function intervals(id, choices, selected) {
  sourceOptions(id, choices.map(minutes => [minutes, minutes < 60 ? minutes + " 分钟" : minutes / 60 + " 小时"]), selected);
}
function sourceTime(value) { return value ? new Date(value).toLocaleString() : "无"; }
function sourceStale(draft, current) { return Boolean(draft && draft.version !== current?.version); }
const staleSourceText = "设备设置已变化。草稿已保留，请取消更改或清空输入后重新核对。";
function showCloudSources() {
  const saved = calendarState.icloud;
  $("icloud_status").textContent = saved ? [
    saved.status, saved.account, "当前范围已检查 " + saved.cachedWindows + " 个缓存窗口", "最近检查 " + sourceTime(saved.lastCheck)
  ].filter(Boolean).join(" · ") : "此设备暂未启用 iCloud 服务。";
  $("icloud_account_fields").hidden = !saved;
  $("icloud_connected").hidden = !saved?.connected && !cloudSelectionDraft && !cloudIntervalDraft;
  if (!saved) return;
  $("icloud_writes").hidden = !saved.pending && !saved.retained;
  $("icloud_writes").textContent = [
    saved.pending ? "当前账户有待写记录或队列不可读。更换或断开后，原账户待写记录保留在本机，无法继续提交。" : "",
    saved.retained ? "设备还保留其他账户的未完成写入，可在 X08E 日程写入记录查看。" : ""
  ].filter(Boolean).join(" ");
  $("icloud_connect").textContent = saved.connected ? "重新验证或更换账户" : "连接 iCloud";
  const base = cloudSelectionDraft?.saved ?? saved;
  const picked = cloudSelectionDraft?.picked ?? new Set(saved.selected);
  const missing = base.selected.filter(id => !base.calendars.some(row => row.id === id));
  const list = $("icloud_choices");
  const rows = [...base.calendars, ...missing.map((id, index) => ({
    id, name:"暂不可用的日历 " + (index + 1), access:"保留原选择"
  }))];
  const options = JSON.stringify(rows);
  if (list.dataset.options !== options) {
    list.dataset.options = options;
    list.replaceChildren();
    for (const row of rows) {
      const label = document.createElement("label");
      label.className = "choice";
      const check = document.createElement("input");
      check.type = "checkbox";
      check.value = row.id;
      check.onchange = () => {
        const saved = calendarState.icloud;
        cloudSelectionDraft ??= {version:saved.version, saved, picked:new Set(saved.selected)};
        if (check.checked) cloudSelectionDraft.picked.add(row.id); else cloudSelectionDraft.picked.delete(row.id);
        renderCalendarControls();
      };
      label.append(check);
      if (row.color != null) {
        const swatch = document.createElement("span");
        swatch.className = "swatch";
        swatch.style.backgroundColor = colorHex(row.color);
        label.append(swatch);
      }
      const permissions = [row.access, row.create && "添加", row.edit && "编辑", row.delete && "删除"].filter(Boolean);
      label.append(document.createTextNode(row.name + " · " + permissions.join(" · ")));
      list.append(label);
    }
    if (!rows.length) list.textContent = "未发现可选日历。";
  }
  for (const check of list.querySelectorAll("input")) check.checked = picked.has(check.value);
  intervals("icloud_minutes", saved.intervals, cloudIntervalDraft?.minutes ?? saved.minutes);
}
function colorHex(color) { return "#" + (color & 0xffffff).toString(16).padStart(6, "0"); }
function webcalRow(id = $("webcal_source").value) { return calendarState?.webcal?.sources.find(row => row.id === id); }
function webcalLinkVersion(id) { return id ? webcalRow(id)?.version : calendarState?.webcal?.version; }
function showWebcalSources() {
  const saved = calendarState.webcal;
  $("webcal_status").textContent = !saved ? "此设备暂未启用网络订阅。" : saved.busy ?
    "正在读取来源…" : saved.loadError ? "无法读取订阅，请在 X08E 检查存储。" : saved.sources.length + " 个网络订阅";
  if (!saved) return;
  const choices = saved.sources.map(row => [row.id, row.name]);
  for (const [id, draft] of webcalDrafts) {
    if (!webcalRow(id)) choices.push([id, draft.base.name + "（已移除 · 草稿）"]);
  }
  sourceOptions("webcal_source", choices, $("webcal_source").value);
  $("webcal_source_label").hidden = choices.length === 0;
  const targets = [["", "添加新订阅"], ...saved.sources.map(row => [row.id, "替换 · " + row.name])];
  if (webcalLinkDraft?.id && !webcalRow(webcalLinkDraft.id)) targets.push([webcalLinkDraft.id, "原订阅已移除"]);
  sourceOptions("webcal_target", targets, webcalLinkDraft?.id ?? $("webcal_target").value);
  showWebcalEditor();
}
function showWebcalEditor() {
  const id = $("webcal_source").value;
  const row = webcalRow(id);
  const draft = webcalDrafts.get(id);
  const fields = draft ? {...(row ?? draft.base), ...draft.values} : row;
  $("webcal_current").hidden = !fields;
  if (!fields) return;
  $("webcal_details").textContent = row ? [
    row.https ? "HTTPS · 加密连接" : "HTTP · 明文连接",
    row.summary ? row.stale ? "缓存已超过刷新周期" : "已有离线缓存" : "无可用缓存",
    row.refreshing ? "正在刷新" : "",
    row.remaining > 0 ? "服务器限流 · 约 " + Math.ceil(row.remaining / 1000) + " 秒后可重试" : "",
    row.failures ? "连续失败 " + row.failures + " 次 · " + row.error : row.error,
    "最后检查 " + sourceTime(row.checkedAt) + " · 最近成功 " + sourceTime(row.successAt),
    "缓存更新 " + sourceTime(row.updatedAt), row.summary
  ].filter(Boolean).join("\n") : "此订阅已从设备移除。";
  $("webcal_edit").dataset.source = id;
  if ($("webcal_name").value !== fields.name) $("webcal_name").value = fields.name;
  const colors = [...new Set([fields.color, ...calendarState.webcal.colors])];
  const labels = {"#1976d2":"蓝色", "#397d4b":"绿色", "#aa4652":"红色", "#7959af":"紫色", "#a15c1f":"橙色"};
  sourceOptions("webcal_color", colors.map(color => [color, labels[colorHex(color)] ?? colorHex(color).toUpperCase()]), fields.color);
  $("webcal_visible").checked = fields.visible;
  $("webcal_automatic").checked = fields.automatic;
  intervals("webcal_minutes", calendarState.webcal.intervals, fields.minutes);
}
function showWebcalPreview(preview) {
  $("webcal_preview").hidden = !preview;
  $("webcal_preview").textContent = preview ?
    "请在 X08E 核对并确认保存\n" + [preview.transport, preview.name, preview.summary].join("\n") : "";
}
function renderSourceControls(locked) {
  const cloud = calendarState.icloud;
  const cloudLocked = locked || !cloud || cloud.busy;
  $("icloud_account_fields").disabled = cloudLocked;
  $("icloud_selection_fields").disabled = cloudLocked;
  $("icloud_refresh_fields").disabled = cloudLocked;
  for (const id of ["icloud_refresh", "icloud_clear", "icloud_disconnect"]) $(id).disabled = busy || !cloud?.connected;
  for (const id of ["icloud_all", "icloud_none"]) $(id).disabled = !cloud?.connected;
  $("icloud_account_reset").disabled = !cloudAccountDraft;
  $("icloud_selection_reset").disabled = !cloudSelectionDraft;
  $("icloud_interval_reset").disabled = !cloudIntervalDraft;
  $("icloud_connect").disabled = busy || !cloudAccountDraft || sourceStale(cloudAccountDraft, cloud);
  $("icloud_selection_save").disabled = busy || !cloud?.connected || !cloudSelectionDraft || sourceStale(cloudSelectionDraft, cloud);
  $("icloud_interval_save").disabled = busy || !cloud?.connected || !cloudIntervalDraft || sourceStale(cloudIntervalDraft, cloud);
  for (const [id, draft] of [["icloud_account_draft", cloudAccountDraft], ["icloud_selection_draft", cloudSelectionDraft],
    ["icloud_interval_draft", cloudIntervalDraft]]) {
    $(id).textContent = sourceStale(draft, cloud) ? staleSourceText : draft ? "有未提交的更改" : "";
  }
  const webcal = calendarState.webcal;
  const id = $("webcal_source").value;
  const row = webcalRow(id);
  const edit = webcalDrafts.get(id);
  const webcalLocked = locked || !webcal || webcal.busy || webcal.loadError;
  $("webcal_source").disabled = locked;
  $("webcal_edit_fields").disabled = webcalLocked;
  $("webcal_link_fields").disabled = webcalLocked;
  $("webcal_configure").disabled = busy || !edit || !row || sourceStale(edit, row);
  $("webcal_edit_reset").disabled = !edit;
  $("webcal_refresh").disabled = busy || !row || row.refreshing || row.remaining > 0;
  $("webcal_delete").disabled = busy || !row;
  const latestLinkVersion = webcalLinkDraft && webcalLinkVersion(webcalLinkDraft.id);
  const staleLink = webcalLinkDraft && webcalLinkDraft.version !== latestLinkVersion;
  $("webcal_check").disabled = busy || !webcalLinkDraft || !latestLinkVersion || staleLink;
  $("webcal_link_rebase").hidden = !staleLink || !latestLinkVersion;
  $("webcal_link_rebase").disabled = busy;
  $("webcal_link_reset").disabled = !webcalLinkDraft;
  $("webcal_edit_draft").textContent = sourceStale(edit, row) ? staleSourceText : edit ? "有未保存的订阅设置" : "";
  $("webcal_link_draft").textContent = staleLink ? latestLinkVersion ?
    "设备设置已变化，链接仍在此页。请核对设备状态后确认使用最新版本。" :
    "原订阅已移除，链接仍在此页。请选择其他操作。" : "";
}
$("icloud_account").oninput = () => {
  cloudAccountDraft ??= {version:calendarState.icloud.version};
  renderCalendarControls();
};
$("icloud_account_reset").onclick = () => {
  cloudAccountDraft = null;
  $("icloud_account").reset();
  renderCalendarControls();
};
$("icloud_account").onsubmit = event => {
  event.preventDefault();
  if ($("icloud_connect").disabled) return;
  const password = $("icloud_password").value;
  $("icloud_password").value = "";
  submitCalendar("icloud_connect", cloudAccountDraft.version, {icloud_email:$("icloud_email").value, icloud_password:password});
};
function setCloudSelection(all) {
  const saved = cloudSelectionDraft?.saved ?? calendarState.icloud;
  const missing = saved.selected.filter(id => !saved.calendars.some(row => row.id === id));
  const picked = all ? new Set([...saved.calendars.map(row => row.id), ...missing]) : new Set();
  cloudSelectionDraft = {version:saved.version, saved, picked};
  showCloudSources();
  renderCalendarControls();
}
$("icloud_all").onclick = () => setCloudSelection(true);
$("icloud_none").onclick = () => setCloudSelection(false);
$("icloud_selection_save").onclick = () => submitCalendar("icloud_selection", cloudSelectionDraft.version,
  {icloud_selected:[...cloudSelectionDraft.picked].join(",")});
$("icloud_selection_reset").onclick = () => { cloudSelectionDraft = null; showCloudSources(); renderCalendarControls(); };
$("icloud_minutes").onchange = () => {
  cloudIntervalDraft = {version:cloudIntervalDraft?.version ?? calendarState.icloud.version, minutes:$("icloud_minutes").value};
  renderCalendarControls();
};
$("icloud_interval_save").onclick = () => submitCalendar("icloud_interval", cloudIntervalDraft.version, {icloud_minutes:cloudIntervalDraft.minutes});
$("icloud_interval_reset").onclick = () => { cloudIntervalDraft = null; showCloudSources(); renderCalendarControls(); };
for (const id of ["icloud_refresh", "icloud_clear", "icloud_disconnect"]) {
  $(id).onclick = () => submitCalendar(id, calendarState.icloud.version, {});
}
$("webcal_source").onchange = () => { showWebcalEditor(); renderCalendarControls(); };
const webcalEditKeys = ["name", "color", "visible", "automatic", "minutes"];
$("webcal_edit").oninput = event => {
  const field = event.target;
  const key = field.id.slice("webcal_".length);
  if (!webcalEditKeys.includes(key)) return;
  const id = $("webcal_edit").dataset.source;
  const existing = webcalDrafts.get(id);
  const base = existing?.base ?? webcalRow(id);
  const value = field.type === "checkbox" ? field.checked : key === "name" ? field.value : Number(field.value);
  webcalDrafts.set(id, {version:base.version, base, values:{...existing?.values, [key]:value}});
  renderCalendarControls();
};
$("webcal_edit").onsubmit = event => {
  event.preventDefault();
  const id = $("webcal_edit").dataset.source;
  const draft = webcalDrafts.get(id);
  if (draft && !$("webcal_configure").disabled) submitCalendar("webcal_configure", draft.version, {webcal_id:id,
    ...Object.fromEntries(webcalEditKeys.map(key => ["webcal_" + key, draft.values[key] ?? draft.base[key]]))});
};
$("webcal_edit_reset").onclick = () => { webcalDrafts.delete($("webcal_edit").dataset.source); showWebcalSources(); renderCalendarControls(); };
for (const id of ["webcal_refresh", "webcal_delete"]) {
  $(id).onclick = () => {
    const row = webcalRow();
    submitCalendar(id, row.version, {webcal_id:row.id});
  };
}
$("webcal_url").oninput = () => {
  const id = $("webcal_target").value;
  webcalLinkDraft = $("webcal_url").value ? webcalLinkDraft ?? {id, version:webcalLinkVersion(id)} : null;
  renderCalendarControls();
};
$("webcal_target").onchange = () => {
  if (!webcalLinkDraft) return;
  const id = $("webcal_target").value;
  webcalLinkDraft = {id, version:webcalLinkVersion(id)};
  renderCalendarControls();
};
$("webcal_link_rebase").onclick = () => {
  webcalLinkDraft.version = webcalLinkVersion(webcalLinkDraft.id);
  renderCalendarControls();
};
function clearWebcalLink() {
  webcalLinkDraft = null;
  $("webcal_url").value = "";
}
$("webcal_link_reset").onclick = () => { clearWebcalLink(); showWebcalSources(); renderCalendarControls(); };
window.addEventListener("pagehide", () => {
  clearWebcalLink();
  if (!ended) renderCalendarControls();
});
$("webcal_link").onsubmit = event => {
  event.preventDefault();
  if ($("webcal_check").disabled || !webcalLinkDraft) return;
  const {id, version} = webcalLinkDraft;
  submitCalendar("webcal_link", version, {webcal_id:id, webcal_url:$("webcal_url").value});
};
function icsRow(id = $("ics_source").value) {
  return calendarState?.ics?.sources.find(source => source.id === id);
}
function icsVersion(id) { return id ? icsRow(id)?.version : calendarState?.ics?.version; }
function showIcsSources() {
  const saved = calendarState.ics;
  $("ics_status").textContent = !saved ? "此设备暂未启用 ICS 文件交换。" : saved.loading ? "正在读取 ICS 来源…" :
    saved.error || (saved.sources.length ? "" : "尚未导入 ICS 文件。");
  const choices = (saved?.sources ?? []).map(row => [row.id, row.name + " · " + row.filename]);
  const edits = [...choices];
  for (const [id, draft] of icsDrafts) {
    if (!icsRow(id)) edits.push([id, draft.base.name + "（已移除 · 草稿）"]);
  }
  sourceOptions("ics_source", edits, $("ics_source").value);
  $("ics_source_label").hidden = !edits.length;
  const targets = [["", "新建来源"], ...choices.map(([id, name]) => [id, "替换 " + name])];
  if (icsUpload?.id && !icsRow(icsUpload.id)) targets.push([icsUpload.id, "替换目标已移除"]);
  sourceOptions("ics_target", targets, icsUpload?.id ?? $("ics_target").value);
  showIcsEditor();
  showIcsExport();
  const download = saved?.download;
  $("ics_download").hidden = ended || !download;
  const link = $("ics_download_link");
  if (download) {
    link.href = location.pathname + "ics-download/" + download.id;
    link.download = download.filename;
    link.textContent = "下载 " + download.filename;
  } else link.removeAttribute("href");
}
function icsSourceFields(row) {
  return {name:row.name, color:colorHex(row.color), visible:row.visible};
}
function showIcsEditor() {
  const row = icsRow(), draft = icsDrafts.get($("ics_source").value);
  const base = row ?? draft?.base;
  const fields = base && {...icsSourceFields(base), ...draft?.values};
  $("ics_current").hidden = !fields;
  if (!fields) return;
  $("ics_details").textContent = row ? [
    row.filename, "导入于 " + sourceTime(row.importedAt), row.summary || "内容摘要暂不可用"
  ].join("\n") : "设备已移除此来源。";
  if ($("ics_name").value !== fields.name) $("ics_name").value = fields.name;
  $("ics_color").value = fields.color;
  $("ics_visible").checked = fields.visible;
}
function defaultIcsExport() {
  const saved = calendarState.ics;
  return {version:saved.exportVersion, first:saved.first, last:saved.last,
    selected:new Set(saved.exportOptions.some(row => row.id === "local") ? ["local"] : [])};
}
function sameIcsExport(a, b) {
  return a.first === b.first && a.last === b.last && a.selected.size === b.selected.size &&
    [...a.selected].every(id => b.selected.has(id));
}
function icsExportDirty() {
  return Boolean(icsExport && !sameIcsExport(icsExport, icsExportBaseline));
}
function editIcsExport(update) {
  icsExportBaseline ??= defaultIcsExport();
  icsExport = {...(icsExport ?? icsExportBaseline), ...update};
  renderCalendarControls();
}
function showIcsExport() {
  const saved = calendarState.ics;
  if (!saved) return;
  const conditions = icsExport ?? defaultIcsExport();
  for (const key of ["first", "last"]) {
    const input = $("ics_" + key);
    if (input.value !== conditions[key]) input.value = conditions[key];
  }
  const choices = $("ics_choices");
  if (choices.children.length !== saved.exportOptions.length || saved.exportOptions.some((source, i) =>
    choices.children[i].firstElementChild.value !== source.id || choices.children[i].textContent !== source.name)) {
    choices.replaceChildren();
    for (const source of saved.exportOptions) {
      choice(choices, source.name, source.id, conditions.selected.has(source.id), checked => {
        const selected = new Set((icsExport ?? defaultIcsExport()).selected);
        if (checked) selected.add(source.id); else selected.delete(source.id);
        editIcsExport({selected});
      });
    }
  }
  for (const input of choices.querySelectorAll("input")) input.checked = conditions.selected.has(input.value);
}
function renderIcsControls(locked) {
  const saved = calendarState.ics, row = icsRow();
  const edit = icsDrafts.get($("ics_source").value);
  const ready = saved && !saved.loading && !saved.error;
  const editStale = sourceStale(edit, row);
  $("ics_source").disabled = locked;
  $("ics_edit_fields").disabled = locked || !saved;
  $("ics_upload_fields").disabled = locked || !ready;
  $("ics_export_fields").disabled = locked || !saved;
  $("ics_save").disabled = busy || !ready || !edit || editStale;
  $("ics_delete").disabled = busy || !ready || !row || editStale;
  $("ics_edit_reset").disabled = !edit;
  $("ics_edit_draft").textContent = editStale ? staleSourceText : edit ? "有未保存的来源设置" : "";
  const latest = icsUpload && icsVersion(icsUpload.id);
  const uploadStale = icsUpload && latest !== icsUpload.version;
  const file = $("ics_file").files[0];
  const invalidSize = file && (file.size === 0 || file.size > saved?.maxBytes);
  $("ics_send").disabled = busy || !file || !latest || uploadStale || invalidSize;
  $("ics_upload_rebase").hidden = !uploadStale || !latest;
  $("ics_upload_reset").disabled = !file;
  $("ics_file_info").textContent = file ? file.name + " · " + file.size.toLocaleString() + " 字节" : "";
  $("ics_upload_status").textContent = invalidSize ? "文件须介于 1 字节和 256 KiB 之间。" : uploadStale ?
    latest ? "设备来源已变化。请重新核对后采用最新版本。" : "原替换目标已移除，请选择导入方式。" : icsUploadMessage;
  const conditions = saved && (icsExport ?? defaultIcsExport());
  const exportStale = conditions && conditions.version !== saved.exportVersion;
  $("ics_export_preview").disabled = busy || !conditions?.selected.size || exportStale;
  $("ics_export_reset").disabled = !icsExport;
  $("ics_export_rebase").hidden = !exportStale;
  $("ics_export_status").textContent = [
    exportStale ? "可导出的来源已变化。请核对列表后继续。" : "",
    icsExportDirty() ? "有尚未执行的导出条件" : "",
    saved?.exportWarning
  ].filter(Boolean).join(" ");
}
$("ics_source").onchange = () => { showIcsEditor(); renderCalendarControls(); };
$("ics_edit").oninput = event => {
  const row = icsRow();
  if (!row) return;
  const key = event.target.id.slice("ics_".length);
  if (!["name", "color", "visible"].includes(key)) return;
  const draft = icsDrafts.get(row.id);
  const base = draft?.base ?? row;
  const values = {...draft?.values};
  const value = key === "visible" ? event.target.checked : event.target.value;
  if (value === icsSourceFields(row)[key]) delete values[key]; else values[key] = value;
  if (Object.keys(values).length) icsDrafts.set(row.id, {base, version:base.version, values});
  else {
    icsDrafts.delete(row.id);
    showIcsEditor();
  }
  renderCalendarControls();
};
$("ics_edit").onsubmit = event => {
  event.preventDefault();
  const row = icsRow(), draft = icsDrafts.get(row?.id);
  if (!draft || $("ics_save").disabled) return;
  const fields = {...icsSourceFields(row), ...draft.values};
  submitCalendar("ics_configure", draft.version, {ics_id:row.id, ics_name:fields.name,
    ics_color:fields.color, ics_visible:fields.visible});
};
$("ics_edit_reset").onclick = () => {
  icsDrafts.delete($("ics_source").value);
  showIcsSources();
  renderCalendarControls();
};
$("ics_delete").onclick = () => {
  const row = icsRow();
  if (row) submitCalendar("ics_delete", row.version, {ics_id:row.id});
};
function setIcsUploadTarget() {
  const id = $("ics_target").value;
  icsUpload = $("ics_file").files.length ? {id, version:icsVersion(id)} : null;
  icsUploadMessage = "";
  renderCalendarControls();
}
$("ics_file").onchange = setIcsUploadTarget;
$("ics_target").onchange = setIcsUploadTarget;
$("ics_upload_rebase").onclick = setIcsUploadTarget;
function clearIcsUpload() {
  icsUpload = null;
  icsUploadMessage = "";
  $("ics_file").value = "";
  $("ics_transfer").hidden = true;
}
$("ics_upload_reset").onclick = () => { clearIcsUpload(); showIcsSources(); renderCalendarControls(); };
function icsChecksum(bytes) {
  let crc = -1;
  for (const byte of bytes) {
    crc ^= byte;
    for (let bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ (crc & 1 ? 0xedb88320 : 0);
  }
  return ((~crc) >>> 0).toString(16).padStart(8, "0");
}
function transferIcs(id, bytes) {
  return new Promise((resolve, reject) => {
    const xhr = icsTransfer = new XMLHttpRequest();
    xhr.open("POST", location.pathname + "ics-upload/" + id);
    xhr.timeout = 25000;
    xhr.setRequestHeader("Content-Type", "application/octet-stream");
    xhr.setRequestHeader("X-DormPanel-CRC32", icsChecksum(bytes));
    xhr.upload.onprogress = event => { if (event.lengthComputable) $("ics_transfer").value = 100 * event.loaded / event.total; };
    xhr.onload = () => {
      if (xhr.status === 200) resolve();
      else if (xhr.status === 404) { end("会话已结束", "请在 X08E 重新打开扫码配置。"); reject(); }
      else reject({message:xhr.status === 413 ? "文件超过 256 KiB。" :
        xhr.status === 422 ? "传输校验失败，请重新上传。" : "设备未接收文件，请检查设备状态后重试。"});
    };
    xhr.onerror = xhr.ontimeout = xhr.onabort = () => reject();
    xhr.send(bytes);
  });
}
$("ics_upload").onsubmit = async event => {
  event.preventDefault();
  if (ended || busy || awaitingDevice() || $("ics_send").disabled) return;
  const file = $("ics_file").files[0], {id, version} = icsUpload;
  const uploadId = portalId();
  busy = true;
  clearTimeout(calendarPoll);
  $("ics_transfer").value = 0;
  $("ics_transfer").hidden = false;
  icsUploadMessage = "正在上传文件…";
  renderControls();
  let received = false;
  try {
    const bytes = new Uint8Array(await file.arrayBuffer());
    if (!ended) { await transferIcs(uploadId, bytes); received = true; }
  } catch (error) {
    if (!ended) icsUploadMessage = error?.message || "文件传输已中断，请重新上传。";
  } finally {
    icsTransfer = null;
    busy = false;
    $("ics_transfer").hidden = true;
    if (!ended) renderControls();
  }
  if (received && !ended) {
    icsUploadMessage = "文件已接收，设备检查进度显示在上方。";
    await submitCalendar("ics_import", version, {ics_id:id, ics_file:file.name.slice(0, 180), upload_id:uploadId});
  } else if (!ended) scheduleCalendarRead();
};
for (const key of ["first", "last"]) $("ics_" + key).oninput = () => {
  editIcsExport({[key]:$("ics_" + key).value});
};
$("ics_export_reset").onclick = () => {
  icsExport = icsExportBaseline = undefined;
  showIcsExport();
  renderCalendarControls();
};
$("ics_export_rebase").onclick = () => {
  const saved = calendarState.ics;
  editIcsExport({version:saved.exportVersion,
    selected:new Set(saved.exportOptions.filter(row => icsExport.selected.has(row.id)).map(row => row.id))});
  showIcsExport();
};
$("ics_export").onsubmit = event => {
  event.preventDefault();
  if (ended || busy || awaitingDevice() || $("ics_export_preview").disabled) return;
  icsExportBaseline ??= defaultIcsExport();
  icsExport ??= icsExportBaseline;
  submitCalendar("ics_export", icsExport.version, {ics_first:icsExport.first, ics_last:icsExport.last,
    ics_selected:[...icsExport.selected].join(",")});
};
openCalendarPage("display");
