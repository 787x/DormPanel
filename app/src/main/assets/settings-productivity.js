const productivityViews = new Map();
const priorityOptions = {NORMAL:"普通", LOW:"低", HIGH:"高"};
const repeatOptions = {NONE:"不重复", DAILY:"每天", WEEKLY:"每周", MONTHLY:"每月", YEARLY:"每年"};

async function readProductivity(module, target, page = 0, replace = false) {
  if (ended || busy || modulePending) return;
  const previous = productivityViews.get(module);
  if (!replace && previous?.dirty && !window.confirm("当前有未保存的草稿，确定放弃并读取设备上的数据吗？")) {
    if ($(module + "_source")) $(module + "_source").value = previous.target;
    return;
  }
  const detail = $(module + "_detail");
  detail.textContent = "正在读取…";
  const data = await request({_action:"management_state", module, target:target ? target + "~" + page : ""});
  if (!data?.sourced) {
    if (!ended) detail.textContent = "此来源暂不可读取，请检查设备状态或重新选择。";
    return;
  }
  applyCalendarOperation(data.calendarOperation);
  detail.textContent = data.detail;
  moduleCache.set(module, {editors:[]});
  const content = $(module + "_content");
  if (data.sources) {
    $(module + "_source").replaceChildren(new Option("请选择来源",""),
      ...data.sources.map(row => new Option(row.label, row.id)));
    content.textContent = data.sources.length ? "选择来源后读取正文。" : "暂无可用来源。可在 X08E 添加相应卡片或设置共享清单。";
    productivityViews.delete(module);
    return;
  }
  data.dirty = false;
  productivityViews.set(module, data);
  if (module === "memo") {
    const label = document.createElement("label");
    label.textContent = "备忘正文";
    const input = document.createElement("textarea");
    input.rows = 10;
    input.value = data.body;
    const save = portalButton("申请保存备忘", () => saveProductivity(module, data, "save", {body:input.value}));
    save.disabled = true;
    input.disabled = !data.writable;
    input.oninput = () => {
      data.dirty = input.value !== data.body;
      save.disabled = !data.dirty;
    };
    data.draft = () => JSON.stringify({body:input.value});
    label.append(input);
    content.replaceChildren(label, save);
    return;
  }
  renderProductivityItems(module, data);
}

function saveProductivity(module, data, key, values) {
  submitModule(module, data.version, key, JSON.stringify(values), data.target);
}
async function refreshProductivityAfterSave(pending) {
  const current = productivityViews.get(pending.module);
  if (current?.target !== pending.target) return;
  if (current.dirty && typeof current.draft === "function" && current.draft() !== pending.value) {
    $(pending.module + "_detail").textContent = "上次提交已保存。当前草稿已保留，请先核对设备上的最新数据。";
    return;
  }
  await readProductivity(pending.module, pending.target, current.page, true);
}
function productivitySelect(options, selected) {
  const select = document.createElement("select");
  for (const [key, label] of Object.entries(options)) select.add(new Option(label, key));
  select.value = selected;
  return select;
}
function productivityField(container, name, type, value, options) {
  const label = document.createElement("label");
  label.textContent = name;
  let input;
  if (type === "select") input = productivitySelect(options, value);
  else {
    input = document.createElement(type === "textarea" ? "textarea" : "input");
    if (type !== "textarea") input.type = type;
    else input.rows = 3;
    if (type === "checkbox") input.checked = Boolean(value);
    else input.value = value ?? "";
  }
  label.append(input);
  container.append(label);
  return input;
}
function dateFields(container, label, current) {
  const date = productivityField(container, label, "date", current?.date);
  const time = productivityField(container, "具体时间（可选）", "time", current?.time);
  const offset = productivityField(container, "时间的 UTC 偏移", "text", current?.offset);
  offset.placeholder = "+08:00";
  const parts = [date, time, offset];
  const update = () => {
    offset.required = Boolean(time.value);
    offset.parentElement.hidden = !time.value;
    if (time.value && !offset.value && date.value) {
      const local = new Date(date.value + "T" + time.value);
      const minutes = -local.getTimezoneOffset();
      if (Number.isFinite(minutes)) offset.value = (minutes < 0 ? "-" : "+") +
        String(Math.floor(Math.abs(minutes) / 60)).padStart(2, "0") + ":" + String(Math.abs(minutes) % 60).padStart(2, "0");
    }
  };
  for (const input of parts) input.onchange = update;
  update();
  return {
    date, value: () => date.value ? {date:date.value, time:time.value, offset:time.value ? offset.value : ""} : null
  };
}
function renderProductivityItems(module, data) {
  const content = $(module + "_content");
  const academic = module === "academic";
  const filter = productivitySelect({all:"全部", today:"今天", overdue:"逾期", soon:"未来 7 天",
    done:"已完成", open:"未完成"}, "all");
  filter.setAttribute("aria-label", "按日期和完成状态筛选当前页");
  const output = document.createElement("div");
  const editor = document.createElement("div");
  const nav = document.createElement("div");
  nav.className = "actions";
  const filters = document.createElement("div");
  filters.className = "actions";
  filters.append(filter);
  let kindFilter, courseFilter;
  if (academic) {
    kindFilter = productivitySelect({all:"全部类别", HOMEWORK:"作业", EXAM:"考试"}, "all");
    courseFilter = document.createElement("select");
    courseFilter.add(new Option("全部课程", "all"));
    for (const [index, title] of data.courses.entries()) courseFilter.add(new Option(title, String(index)));
    kindFilter.setAttribute("aria-label", "按类别筛选当前页");
    courseFilter.setAttribute("aria-label", "按课程筛选当前页");
    filters.append(kindFilter, courseFilter);
  }
  const filtered = () => {
    const today = new Intl.DateTimeFormat("sv-SE", {timeZone:data.zone, year:"numeric", month:"2-digit", day:"2-digit"}).format();
    const week = new Date(Date.parse(today) + 7 * 86400000).toISOString().slice(0,10);
    const rows = data.items.filter(item => {
      if (kindFilter && kindFilter.value !== "all" && kindFilter.value !== item.kind) return false;
      if (courseFilter && courseFilter.value !== "all" && courseFilter.value !== String(item.course)) return false;
      switch (filter.value) {
        case "done": return item.completed;
        case "open": return !item.completed && !item.ended;
        case "today": return item.day === today;
        case "overdue": return !item.completed && !item.ended && item.due &&
          (item.due.time ? Date.parse(item.due.date + "T" + item.due.time + item.due.offset) < Date.now() : item.due.date < today);
        case "soon": return !item.completed && !item.ended && item.day >= today && item.day <= week;
        default: return true;
      }
    });
    output.replaceChildren(...rows.map(item => {
      const article = document.createElement("article");
      article.className = "management-field";
      const title = document.createElement("strong");
      title.textContent = (academic ? (item.kind === "EXAM" ? "考试 · " : "作业 · ") : "") + item.text;
      const detail = document.createElement("p");
      detail.className = "source-detail";
      detail.textContent = [item.completed ? "已完成" : item.ended ? "重复已结束" : "待完成",
        item.due ? [item.due.date,item.due.time,item.due.offset].filter(Boolean).join(" ") : "",
        item.plan && item.plan.repeat !== "NONE" ? repeatOptions[item.plan.repeat] : "",
        item.missingCourse ? "课程关联暂不可用" : data.courses?.[item.course], item.note].filter(Boolean).join(" · ");
      article.append(title, detail);
      if (!data.writable) return article;
      const actions = document.createElement("div");
      actions.className = "actions";
      const edit = () => showProductivityEditor(module, data, editor, item);
      actions.append(portalButton("编辑", edit));
      const act = key => saveProductivity(module, data, key,
        academic ? {id:item.id} : {id:item.id, occurrence:item.occurrence});
      if (!academic) {
        const repeat = item.plan.repeat !== "NONE";
        if (!item.ended) actions.append(portalButton(repeat ? "完成本期" : item.completed ? "取消完成" : "完成", () => act("toggle")));
        if (repeat && !item.ended) actions.append(portalButton("跳过本期", () => act("skip")));
        if (repeat) actions.append(portalButton("停止重复", () => act("stop")));
      }
      actions.append(portalButton("删除", () => act("delete")));
      article.append(actions);
      return article;
    }));
    if (!rows.length) output.textContent = "此页暂无符合条件的事项。";
  };
  for (const input of [filter, kindFilter, courseFilter].filter(Boolean)) input.onchange = filtered;
  if (data.writable) nav.append(portalButton(academic ? "新增事项" : "添加待办", () => showProductivityEditor(module,data,editor)));
  if (data.page > 0) nav.append(portalButton("上一页", () => readProductivity(module,data.target,data.page - 1)));
  if ((data.page + 1) * 48 < data.total) nav.append(portalButton("下一页", () => readProductivity(module,data.target,data.page + 1)));
  if (data.total > 48) {
    const page = document.createElement("p");
    page.textContent = "第 " + (data.page + 1) + " 页 · 共 " + data.total + " 项 · 筛选应用于当前页";
    nav.append(page);
  }
  content.replaceChildren(nav, editor, filters, output);
  filtered();
}
function showProductivityEditor(module, data, container, item) {
  if (data.dirty && !window.confirm("放弃当前草稿并打开另一项吗？")) return;
  const academic = module === "academic";
  const form = document.createElement("form");
  form.className = "management-field";
  const label = document.createElement("h3");
  label.textContent = item ? "编辑事项" : "新增事项";
  form.append(label);
  const text = productivityField(form, academic ? "标题" : "任务正文", "text", item?.text);
  text.required = true;
  const dates = dateFields(form, academic ? "日期" : "起始截止日期", academic ? item?.due : item?.plan.anchor);
  let payload;
  if (academic) {
    dates.date.required = true;
    const kind = productivityField(form,"类别","select",item?.kind || "HOMEWORK",{HOMEWORK:"作业", EXAM:"考试"});
    const note = productivityField(form,"备注","textarea",item?.note);
    const completed = productivityField(form,"已完成","checkbox",item?.completed);
    const options = {"-1":"未关联课程"};
    if (item?.missingCourse) options["-2"] = "保留原有课程关联";
    for (const [index, title] of data.courses.entries()) options[index] = title;
    const course = productivityField(form,"关联课程","select",item?.missingCourse ? "-2" : String(item?.course ?? -1),options);
    const update = () => { completed.parentElement.hidden = kind.value === "EXAM"; };
    kind.onchange = update;
    update();
    payload = () => ({id:item?.id || "", text:text.value, kind:kind.value,
      note:note.value || (item?.note === "" ? "" : null), due:dates.value(), course:Number(course.value),
      completed:kind.value === "HOMEWORK" && completed.checked});
  } else {
    const plan = item?.plan;
    const priority = productivityField(form,"优先级","select",plan?.priority || "NORMAL",priorityOptions);
    const repeat = productivityField(form,"重复","select",plan?.repeat || "NONE",repeatOptions);
    const recurrence = document.createElement("details");
    const summary = document.createElement("summary");
    summary.textContent = "重复规则与结束条件";
    recurrence.append(summary);
    form.append(recurrence);
    const interval = productivityField(recurrence,"每隔几次","number",plan?.interval || 1);
    interval.min = 1; interval.max = 365; interval.required = true;
    const weekdays = [1,2,3,4,5,6,7].map((day,index) =>
      productivityField(recurrence, "星期" + "一二三四五六日"[index], "checkbox", (plan?.weekdays || 0) & (1 << (day - 1))));
    const monthEnd = productivityField(recurrence,"每月最后一天","checkbox",plan?.monthEnd);
    const until = productivityField(recurrence,"结束日期","date",plan?.until);
    const count = productivityField(recurrence,"总次数","number",plan?.count);
    count.min = 1; count.max = 3652059;
    const zone = productivityField(recurrence,"重复时区（可选）","text",plan?.zone);
    zone.placeholder = data.zone;
    const update = () => {
      const active = repeat.value !== "NONE";
      recurrence.hidden = !active;
      dates.date.required = active;
      interval.disabled = !active;
      for (const day of weekdays) day.parentElement.hidden = repeat.value !== "WEEKLY";
      monthEnd.parentElement.hidden = repeat.value !== "MONTHLY";
    };
    repeat.onchange = update;
    update();
    payload = () => {
      const active = repeat.value !== "NONE";
      return {id:item?.id || "",text:text.value,plan:{
        anchor:dates.value(),priority:priority.value,repeat:repeat.value,interval:active ? Number(interval.value) : 1,
        weekdays:repeat.value === "WEEKLY" ? weekdays.reduce((bits, input, index) => bits | (input.checked ? 1 << index : 0), 0) : 0,
        monthEnd:repeat.value === "MONTHLY" && monthEnd.checked,until:active ? until.value : "",
        count:active ? count.value : "",zone:active ? zone.value : ""
      }};
    };
  }
  data.draft = () => JSON.stringify(payload());
  data.dirty = true;
  const actions = document.createElement("div");
  actions.className = "actions";
  const save = document.createElement("button");
  save.textContent = "在 X08E 确认保存";
  actions.append(save, portalButton("关闭编辑", () => { data.dirty = false; container.replaceChildren(); }));
  form.append(actions);
  form.onsubmit = event => {
    event.preventDefault();
    saveProductivity(module,data,"save",payload());
  };
  container.replaceChildren(form);
  text.focus();
}
