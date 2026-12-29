let courseDraft;
async function readCourses(afterSave = false) {
  if (ended || busy || modulePending) return;
  if (courseDraft) {
    if (afterSave || !window.confirm("放弃学期草稿并读取设备的最新配置吗？")) return;
  }
  $("courses_detail").textContent = "正在读取课表及同步状态…";
  const data = await request({_action:"management_state", module:"courses"});
  if (!data?.coursesPanel) {
    if (!ended) $("courses_detail").textContent = "课程状态暂不可读取。";
    return;
  }
  applyCalendarOperation(data.calendarOperation);
  $("courses_detail").textContent = data.detail;
  moduleCache.set("courses", {editors:[]});
  courseDraft = null;
  const content = $("courses_content");
  const submit = (key,value) => submitModule("courses",data.version,key,value);
  const sync = portalButton("手动同步共享课表", () => submit("sharedSync",""));
  sync.disabled = !data.canSync;
  const test = portalButton("测试 WebDAV 导入连接", () => submit("testImportAccount",""));
  test.disabled = !data.webDavConfigured;

  // 协同服务器连接、迁移与双向切换面板（免在 X08E 屏幕键盘输入）
  const serverBox = document.createElement("div");
  serverBox.className = "management-field";
  const serverInfo = data.serverSync || {};
  const serverTitle = document.createElement("p");
  serverTitle.textContent = serverInfo.active
    ? `协同服务器已连接 · ${serverInfo.spaceName || "我的课表"} (#${serverInfo.revision ?? 0})`
    : (serverInfo.hasWebDav ? "协同服务器（可随时切换，原 WebDAV 绑定完整保留）" : "协同服务器（推荐 · 免冲突实时同步）");
  serverBox.append(serverTitle);
  if (serverInfo.active) {
    const meta = document.createElement("p");
    meta.textContent = `地址：${serverInfo.serverUrl || ""} · 账号：${serverInfo.username || ""} · ${serverInfo.realtimeOnline ? "实时在线" : "按需同步"}`;
    serverBox.append(meta);
    const disconnectBtn = portalButton(
      serverInfo.hasWebDav ? "切回 WebDAV 模式（断开协同服务器）" : "断开协同服务器（保留本机数据）",
      () => submit("serverDisconnect", "")
    );
    disconnectBtn.disabled = !serverInfo.canDisconnect;
    serverBox.append(disconnectBtn);
  } else {
    const formWrap = document.createElement("details");
    formWrap.open = true;
    const sum = document.createElement("summary");
    sum.textContent = serverInfo.hasWebDav ? "配置并切换到协同服务器（迁移本机数据）" : "连接协同服务器";
    formWrap.append(sum);
    const form = document.createElement("form");
    form.className = "management-field";
    const urlIn = productivityField(form, "协同服务器地址", "text", serverInfo.defaultUrl || "http://100.93.75.119:8780");
    urlIn.required = true;
    const codeIn = productivityField(form, "6 位配对码（推荐：在网页「管理」页生成，填此项可免输账号密码）", "text", "");
    codeIn.maxLength = 6;
    const userIn = productivityField(form, "或：账号用户名", "text", "");
    userIn.maxLength = 64;
    const passIn = productivityField(form, "账号密码", "password", "");
    passIn.maxLength = 128;
    const spaceIn = productivityField(form, "可选：新建课表空间名称（留空加入已有默认空间）", "text", "");
    spaceIn.maxLength = 64;
    const uploadWrap = document.createElement("label");
    const uploadCheck = document.createElement("input");
    uploadCheck.type = "checkbox";
    uploadCheck.checked = true;
    uploadWrap.append(uploadCheck, document.createTextNode(" 保留并自动合并 X08E 本机现有课表与共享记录"));
    form.append(uploadWrap);
    const connectBtn = document.createElement("button");
    connectBtn.textContent = serverInfo.hasWebDav ? "在 X08E 确认切换并迁移" : "在 X08E 确认连接协同服务器";
    connectBtn.disabled = !serverInfo.canConnect;
    form.append(connectBtn);
    form.onsubmit = event => {
      event.preventDefault();
      submit("serverConnect", JSON.stringify({
        serverUrl: urlIn.value.trim(),
        code: codeIn.value.trim(),
        username: userIn.value.trim(),
        password: passIn.value,
        newSpaceName: spaceIn.value.trim(),
        uploadLocal: uploadCheck.checked,
      }));
    };
    formWrap.append(form);
    serverBox.append(formWrap);
  }

  const sources = document.createElement("details");
  const sourceHeading = document.createElement("summary");
  sourceHeading.textContent = "导入来源 · " + data.sources.length;
  sources.append(sourceHeading);
  for (const row of data.sources) {
    const card = document.createElement("div");
    card.className = "management-field";
    const name = document.createElement("p");
    name.textContent = row.title + (row.managed ? " · WebDAV 来源" : " · 文件来源");
    card.append(name);
    const manage = portalButton(row.managed ? (row.syncing ? "正在刷新" : "刷新来源") : "移除本机来源",
      () => submit(row.managed ? "syncImport" : "deleteImport",row.id));
    manage.disabled = row.syncing || !data.editable;
    card.append(manage);
    sources.append(card);
  }
  const profiles = document.createElement("details");
  const heading = document.createElement("summary");
  heading.textContent = "学期配置";
  profiles.append(heading);
  const editor = document.createElement("div");
  function edit(profile) {
    if (courseDraft && !window.confirm("放弃当前学期草稿吗？")) return;
    const form = document.createElement("form");
    form.className = "management-field";
    const term = productivityField(form,"学期标识","text",profile?.term);
    const zone = productivityField(form,"IANA 时区","text",profile?.zone || "Asia/Shanghai");
    const week = productivityField(form,"首周周一","date",profile?.week);
    const phases = productivityField(form,"节次表 · 先填生效日期，再逐行填写节次、开始、结束","textarea",profile?.phases);
    phases.placeholder = "2026-08-31\n1 08:00 08:45\n2 08:55 09:40";
    term.maxLength = 80; zone.maxLength = 80; phases.maxLength = 6000;
    for (const input of [term,zone,week,phases]) input.required = true;
    const save = document.createElement("button");
    save.textContent = "在 X08E 确认保存学期";
    form.append(save,portalButton("关闭编辑", () => { courseDraft = null; editor.replaceChildren(); }));
    courseDraft = () => JSON.stringify({term:term.value,zone:zone.value,week:week.value,phases:phases.value});
    form.onsubmit = event => { event.preventDefault(); submit("saveProfile",courseDraft()); };
    editor.replaceChildren(form);
  }
  for (const profile of data.profiles) {
    const item = document.createElement("p");
    item.textContent = profile.term + " · " + profile.week + " · " + profile.zone;
    const button = portalButton("编辑 " + profile.term, () => edit(profile));
    button.disabled = !data.editable;
    profiles.append(item,button);
  }
  const add = portalButton("新增学期配置", () => edit());
  add.disabled = !data.editable;
  profiles.append(add,editor);
  content.replaceChildren(serverBox,sync,test,sources,profiles);
}
