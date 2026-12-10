let dashboardModel;
let dashboardDraft;
$("dashboard_backup").onclick = () => openTab("layout");

async function readDashboard(afterSave = false) {
  if (ended || busy || modulePending) return;
  if (dashboardDraft) {
    if (afterSave) {
      $("dashboard_detail").textContent = "布局已保存。当前草稿仍在，请核对最新布局后继续。";
      return;
    }
    if (!window.confirm("放弃当前桌面编辑草稿并读取最新布局吗？")) return;
  }
  $("dashboard_detail").textContent = "正在读取布局…";
  const data = await request({_action:"management_state", module:"dashboard"});
  if (!data?.dashboard) {
    if (!ended) $("dashboard_detail").textContent = "布局暂不可读取，请重试。";
    return;
  }
  applyCalendarOperation(data.calendarOperation);
  $("dashboard_detail").textContent = data.detail;
  dashboardDraft = null;
  dashboardModel = data;
  moduleCache.set("dashboard", {editors:[]});
  renderDashboard(data);
}

function dashboardSave(key, data) {
  const value = JSON.stringify(data);
  submitModule("dashboard", dashboardModel.version, key, value, "");
}
function dashboardOptions(rows, first = {}) {
  return Object.assign(first, Object.fromEntries(rows.map(row => [row.id, row.label])));
}
function renderDashboard(data) {
  const content = $("dashboard_content");
  const map = document.createElement("div");
  map.className = "layout-map";
  map.style.gridTemplateColumns = "repeat(" + data.columns + ", minmax(0, 1fr))";
  map.style.gridTemplateRows = "repeat(" + data.rows + ", minmax(20px,3vw))";
  map.setAttribute("aria-label", "桌面网格");
  const add = document.createElement("div");
  if (data.catalog.length && data.version) {
    const picker = productivityField(add,"卡片目录","select","",dashboardOptions(data.catalog, {"":"选择卡片"}));
    add.append(portalButton("申请添加", () => {
      if (picker.value) dashboardSave("add", {candidate:picker.value});
    }));
  }
  const editor = document.createElement("div");
  const cards = document.createElement("div");
  for (const [index, card] of data.cards.entries()) {
    const square = document.createElement("a");
    square.href = "#";
    square.style.gridColumn = (card.column + 1) + " / span " + card.width;
    square.style.gridRow = (card.row + 1) + " / span " + card.height;
    square.textContent = card.label;
    map.append(square);
    const target = document.createElement("details");
    const title = document.createElement("summary");
    title.textContent = card.label + " · " + (card.row + 1) + " 行 " + (card.column + 1) + " 列 · " + card.width + "×" + card.height;
    const detail = document.createElement("p");
    detail.className = "source-detail";
    detail.textContent = [card.issues, card.result, ...card.evaluations.map(row =>
      [row.label,row.match,row.reason].filter(Boolean).join(" · "))].filter(Boolean).join("\n");
    target.append(title, detail);
    square.onclick = event => { event.preventDefault(); target.open = true; target.scrollIntoView({block:"center"}); };
    if (data.version) {
      const actions = document.createElement("div");
      actions.className = "actions";
      const show = (key, title, build) => (() => dashboardEditor(editor, key, title, card, build));
      actions.append(
        portalButton("位置与尺寸", show("placement", "位置与尺寸", form => {
          const col = productivityField(form,"列","number",card.column + 1);
          const row = productivityField(form,"行","number",card.row + 1);
          col.min = row.min = 1; col.max = data.columns; row.max = data.rows; col.required = row.required = true;
          const sizes = Object.fromEntries(card.sizes.map(value => [value,value.replace("x"," × ")]));
          const size = productivityField(form,"尺寸","select",card.width + "x" + card.height,sizes);
          return () => {
            const [width,height] = size.value.split("x").map(Number);
            return {column:Number(col.value) - 1,row:Number(row.value) - 1,width,height};
          };
        })),
        portalButton("显示条件", show("visibility", "显示条件", form => ruleEditor(form, card, data))),
        portalButton("删除", () => dashboardSave("delete", {id:card.id}))
      );
      if (card.agent) actions.append(portalButton("AI 卡片设置", show("agentCard", "AI 卡片设置", form => {
        const selector = (label, items, selected) => {
          const options = dashboardOptions(items, {"":"全部"});
          if (selected && !Object.hasOwn(options, selected)) options[selected] = "原引用暂不可用 · " + selected;
          return productivityField(form,label,"select",selected,options);
        };
        const host = selector("主机",data.agentHosts,card.agent.host || "");
        const provider = selector("Provider",data.agentProviders,card.agent.provider || "");
        const project = selector("项目（选定后使用其所属主机）",data.agentProjects,
          card.agent.project ? card.agent.host + "|" + card.agent.project : "");
        const checks = [["single","只显示主要任务"],["elapsed","显示耗时"],["ended","显示已结束任务"],["statistics","显示统计摘要"]]
          .map(([key,label]) => [key,productivityField(form,label,"checkbox",card.agent[key] ?? (key === "statistics"))]);
        return () => {
          const [projectHost,projectId] = project.value.split("|");
          const selectedHost = projectHost || host.value;
          return {config:{
            ...(selectedHost ? {host:selectedHost} : {}),
            ...(provider.value ? {provider:provider.value} : {}),
            ...(projectId ? {project:projectId} : {}),
            ...Object.fromEntries(checks.map(([key,input]) => [key,input.checked]))
          }};
        };
      })));
      if (card.today) actions.append(portalButton("今日概览设置", show("today", "今日概览设置", form => {
        const checks = data.sections.map(section => [
          section.id, productivityField(form,section.label,"checkbox",card.today.sections.includes(section.id))
        ]);
        const selected = card.today.todo || "";
        const sources = dashboardOptions(data.sources, {"":"未选择"});
        if (selected && !Object.hasOwn(sources,selected)) sources[selected] = "原有来源暂不可核验";
        const todo = productivityField(form,"待办来源","select",selected,sources);
        return () => ({config:{sections:checks.filter(([,box]) => box.checked).map(([id]) => id),
          ...(todo.value ? {todo:todo.value} : {})}});
      })));
      if (card.bindings.length) actions.append(portalButton("重新绑定", show("bind", "重新绑定卡片来源", form => {
        const picker = productivityField(form,"当前可用来源","select","",dashboardOptions(card.bindings, {"":"选择来源"}));
        picker.required = true;
        return () => ({candidate:picker.value});
      })));
      if (card.productivity) actions.append(portalButton("待办或备忘来源", show("productivityBinding", "卡片数据来源", form => {
        const original = card.productivity.source;
        const choices = dashboardOptions(card.productivity.choices, {"":"仅本机"});
        if (original && !Object.hasOwn(choices,original)) choices[original] = "原来源暂不可核验";
        const source = productivityField(form,"数据来源","select",original,choices);
        return () => ({previous:original,source:source.value});
      })));
      if (card.weather) actions.append(portalButton("天气卡片设置", show("weatherCard", "天气卡片设置", form => {
        const choices = dashboardOptions(data.weatherSources, {"":"跟随默认地点"});
        if (card.weather.source && !Object.hasOwn(choices,card.weather.source)) choices[card.weather.source] = "原地点或来源暂不可核验";
        const source = productivityField(form,"地点及来源","select",card.weather.source,choices);
        const name = productivityField(form,"自定义名称","text",card.weather.name);
        name.maxLength = 80;
        const metric = productivityField(form,"显示指标","select",card.weather.metric,
          {"":"跟随默认",FEELS_LIKE:"体感温度",HUMIDITY:"湿度",WIND:"风速"});
        const update = () => { name.disabled = metric.disabled = !source.value; };
        source.onchange = update; update();
        return () => ({source:source.value,name:name.value,metric:metric.value});
      })));
      if (card.ha) actions.append(portalButton("HA 卡片设置", show("haCard", "HA 卡片设置", form => {
        const history = card.ha.kind === "HISTORY";
        const name = productivityField(form,"自定义名称","text",card.ha.name);
        name.maxLength = 80;
        const icon = productivityField(form,"图标","select",card.ha.icon,
          {DEFAULT:"默认",STAR:"星形",MOON:"月亮",SUN:"太阳",PLAY:"播放"});
        const labels = {DAY:"一天",WEEK:"一周",MONTH:"一个月",HOUR:"一小时"};
        const range = productivityField(form,"历史范围","select",card.ha.range,
          Object.fromEntries(data.historyRanges.map(row => [row.id,labels[row.id] || row.label])));
        const confirm = productivityField(form,"在 X08E 启动脚本前确认","checkbox",card.ha.confirm);
        name.parentElement.hidden = icon.parentElement.hidden = history;
        range.parentElement.hidden = !history;
        confirm.parentElement.hidden = card.ha.kind !== "SCRIPT";
        return () => ({name:name.value,icon:icon.value,range:range.value,confirm:confirm.checked});
      })));
      target.append(actions);
    }
    cards.append(target);
  }
  if (!data.cards.length) cards.textContent = "桌面暂无卡片。";
  content.replaceChildren(map, add, editor, cards);
}

function dashboardEditor(container, key, title, card, build) {
  if (dashboardDraft && !window.confirm("放弃当前桌面草稿并编辑另一项吗？")) return;
  const form = document.createElement("form");
  form.className = "management-field";
  const heading = document.createElement("h3");
  heading.textContent = title + " · " + card.label;
  form.append(heading);
  const read = build(form);
  const save = document.createElement("button");
  save.textContent = "在 X08E 确认保存";
  form.append(save, portalButton("关闭编辑", () => { dashboardDraft = null; container.replaceChildren(); }));
  dashboardDraft = () => JSON.stringify({id:card.id, ...read()});
  form.onsubmit = event => {
    event.preventDefault();
    dashboardSave(key, {id:card.id, ...read()});
  };
  container.replaceChildren(form);
  form.scrollIntoView({block:"nearest"});
}

function ruleEditor(form, card, data) {
  const combine = productivityField(form, "显示条件组合", "select", card.rule?.all === false ? "any" : "all",
    {all:"全部条件成立",any:"任一条件成立"});
  const rows = [];
  const list = document.createElement("div");
  form.append(list);
  const add = portalButton("添加条件", () => insert({type:"course",lead:15}));
  form.append(add);
  const types = {hours:"星期与时段",course:"课程临近",work:"有待完成事项",deadline:"截止临近",ha:"HA 连接",entity:"HA 实体"};
  function insert(condition) {
    if (rows.length >= 3) return;
    const row = document.createElement("fieldset");
    row.className = "management-field";
    const type = productivityField(row,"条件类型","select",condition.type,types);
    const fields = document.createElement("div");
    const handle = {read:null};
    const checked = (name, previous) => productivityField(fields,name,"checkbox",previous);
    const select = (name, options, selected) => productivityField(fields,name,"select",selected,options);
    const todo = selected => {
      const options = dashboardOptions(data.sources, {"":"选择清单"});
      if (selected && !Object.hasOwn(options,selected)) options[selected] = "原来源暂不可核验";
      return select("待办来源",options,selected || "");
    };
    function render(previous) {
      fields.replaceChildren();
      const kind = type.value;
      switch (kind) {
        case "hours": {
          const days = [1,2,3,4,5,6,7].map(day => checked("周" + "一二三四五六日"[day - 1],previous.days?.includes(day) ?? true));
          const start = productivityField(fields,"开始时间","time",previous.start || "08:00");
          const end = productivityField(fields,"结束时间","time",previous.end || "22:00");
          start.required = end.required = true;
          handle.read = () => ({days:days.flatMap((box,index) => box.checked ? [index + 1] : []),start:start.value,end:end.value});
          break;
        }
        case "course": {
          const lead = productivityField(fields,"提前分钟数","number",previous.lead ?? 15);
          lead.min = 0; lead.max = 120; lead.required = true;
          handle.read = () => ({lead:Number(lead.value)});
          break;
        }
        case "work":
        case "deadline": {
          const kinds = kind === "work" ? {TODO:"待办",ACADEMIC:"作业与考试"} : {TODO:"待办",HOMEWORK:"作业",EXAM:"考试"};
          const category = select("事项类别",kinds,previous.kind || (previous.academic ? "ACADEMIC" : "TODO"));
          const source = todo(previous.todo);
          const update = () => {
            source.required = category.value === "TODO";
            source.parentElement.hidden = !source.required;
          };
          category.onchange = update; update();
          const range = kind === "deadline" && select("范围",{"0":"今天","1":"未来 1 天","3":"未来 3 天","7":"未来 7 天"},String(previous.days ?? 0));
          handle.read = () => ({
            ...(range ? {kind:category.value,days:Number(range.value)} : {academic:category.value === "ACADEMIC"}),
            ...(source.required ? {todo:source.value} : {})
          });
          break;
        }
        case "ha": {
          const connected = checked("已连接时成立",previous.connected ?? true);
          handle.read = () => ({connected:connected.checked});
          break;
        }
        case "entity": {
          const choices = dashboardOptions(data.entities, {"":"选择实体"});
          if (previous.id && (previous.scope !== data.scope || !Object.hasOwn(choices,previous.id))) choices.keep = "原实体 " + previous.id;
          const entity = select("实体",choices,choices.keep ? "keep" : previous.id || "");
          entity.required = true;
          const on = checked("开启时成立",previous.on ?? true);
          handle.read = () => ({id:entity.value === "keep" ? previous.id : entity.value,
            scope:entity.value === "keep" ? previous.scope : data.scope,on:on.checked});
          break;
        }
      }
    }
    row.append(fields,portalButton("移除此条件", () => {
      rows.splice(rows.indexOf(handle),1);
      row.remove();
      add.disabled = false;
    }));
    type.onchange = () => render({});
    render(condition);
    handle.condition = () => ({type:type.value,...handle.read()});
    rows.push(handle);
    list.append(row);
    add.disabled = rows.length >= 3;
  }
  for (const condition of card.rule?.conditions || []) insert(condition);
  return () => ({rule:rows.length ? {v:1,all:combine.value === "all",conditions:rows.map(row => row.condition())} : null});
}
