let transferPending, transferPoll, activeUpload;
try {
  const stored = JSON.parse(sessionStorage.getItem(portalStorage + "transfer"));
  if (["course","apk","config_export","config_restore"].includes(stored?.kind) &&
      /^[a-f0-9]{32}$/.test(stored.id)) transferPending = stored;
} catch (_) {}

function initializeTransfers() {
  $("incoming_files").append(
    fileTool("course", "课表文件", ".csv,.xls,.ics", 1024 * 1024),
    fileTool("apk", "单个 APK 安装包", ".apk", 256 * 1024 * 1024)
  );
  $("config_file").append(fileTool("config_restore", "恢复配置备份", ".json", 24 * 1024));
  $("config_export").onclick = () => submitTransfer("config_export", portalId());
  $("config_download").onclick = () => setTimeout(() => { $("config_download").hidden = true; }, 0);
  scheduleTransferCheck(300);
}

function fileTool(kind, name, accept, limit) {
  const panel = document.createElement("div");
  panel.className = "management-field";
  const input = productivityField(panel, name, "file");
  input.accept = accept;
  const status = document.createElement("p");
  status.className = "source-detail";
  status.setAttribute("role","status");
  const preview = document.createElement("div");
  let staged;
  const config = kind === "config_restore";
  const clear = portalButton("取消上传或清除预览", async () => {
    activeUpload?.abort();
    if (staged && !transferPending) {
      await request({_action:"transfer_discard", _operation:staged, kind}, undefined, true);
    }
    staged = null;
    input.value = "";
    preview.replaceChildren();
    status.textContent = "已清除文件。";
  });
  const upload = portalButton("上传并预览", async () => {
    if (activeUpload || busy || ended || awaitingDevice()) return;
    const file = input.files[0];
    if (!file || !file.size || file.size > limit) {
      status.textContent = "请选择符合大小限制的单个文件。";
      return;
    }
    const id = portalId();
    staged = id;
    status.textContent = "正在上传…";
    preview.replaceChildren();
    try {
      await uploadManagementFile(file, id, config ? "config" : kind, config, value => {
        status.textContent = "正在上传 " + value + "%";
      });
      if (staged !== id || ended) return;
      status.textContent = "文件已接收，正在读取预览…";
      const data = await request({_action:"transfer_preview", _operation:id, kind});
      if (staged !== id || ended) return;
      if (!data?.preview) {
        status.textContent = "无法读取预览，请核对文件格式与设备状态。";
        return;
      }
      applyCalendarOperation(data.calendarOperation);
      status.textContent = data.preview.detail || "格式版本 " + data.preview.formatVersion + " · 可预览并恢复";
      if (config) configRestoreOptions(preview,id,data.preview);
      else if (data.preview.ready) preview.append(portalButton(kind === "apk" ? "在 X08E 确认安装" : "在 X08E 确认导入",
        () => submitTransfer(kind,id)));
    } catch (_) {
      if (!ended && staged === id) status.textContent = "未能确认文件接收。请核对连接和文件后重试。";
    }
  });
  panel.append(upload, clear, status, preview);
  return panel;
}

async function uploadManagementFile(file, id, route, config, progress) {
  const checksum = config ? icsChecksum(new Uint8Array(await file.arrayBuffer())) : null;
  return new Promise((resolve, reject) => {
    const sender = new XMLHttpRequest();
    activeUpload = sender;
    sender.open("POST",location.pathname + route + "-upload/" + id);
    sender.timeout = route === "apk" ? 190000 : 25000;
    sender.setRequestHeader("Content-Type",config ? "application/json" : "application/octet-stream");
    if (checksum != null) sender.setRequestHeader("X-DormPanel-CRC32",checksum);
    sender.upload.onprogress = event => { if (event.lengthComputable) progress(Math.round(event.loaded * 100 / event.total)); };
    sender.onload = () => {
      if (sender.status === 404) end("会话已结束","请在 X08E 核对设备状态。");
      if (sender.status === 200) resolve(); else reject(Error("File upload rejected"));
    };
    sender.onerror = sender.onabort = sender.ontimeout = () => reject(Error("File upload interrupted"));
    sender.onloadend = () => { if (activeUpload === sender) activeUpload = null; };
    sender.send(file);
  });
}

function configRestoreOptions(container,id,preview) {
  const picks = preview.sections.map(section => {
    const detail = document.createElement("details");
    const heading = document.createElement("summary");
    heading.textContent = section.label + " · " + (section.changes.length ? section.changes.length + " 项差异" : "无差异");
    detail.append(heading);
    const description = document.createElement("p");
    description.textContent = section.detail;
    detail.append(description);
    const show = value => typeof value === "object" && value !== null ? JSON.stringify(value) : String(value ?? "未设置");
    const names = {brightness:"亮度",follow:"跟随系统",awake:"常亮",theme:"主题",opacity:"不透明度",startup:"开机自启",
      airplayEnabled:"AirPlay 接收",airplayName:"AirPlay 名称",airplayBoot:"AirPlay 自动启动",enabled:"提醒开关",
      course:"课程提醒",calendar:"日程提醒",allDay:"全天提醒",quietStart:"静默开始",quietEnd:"静默结束",todo:"待办提醒",
      homework:"作业提醒",exam:"考试提醒",visual:"视觉提示",sound:"提示音",tone:"音效",volume:"音量",
      blackoutSound:"黑屏提示音",mixMedia:"媒体播放时提示",week:"周视图",courses:"课程叠加",mode:"刷新策略"};
    for (const row of section.changes) {
      const text = document.createElement("p");
      text.textContent = (names[row.key] || row.key) + " · " + show(row.before) + " → " + show(row.after);
      detail.append(text);
    }
    const input = productivityField(detail,"恢复此分区","checkbox",false);
    container.append(detail);
    return [section.id,input];
  });
  container.append(portalButton("在 X08E 确认恢复", () => {
    const selection = picks.filter(([,box]) => box.checked).map(([id]) => id).join(",");
    if (!selection) {
      $("feedback").textContent = "请至少选择一个要恢复的配置分区。";
      return;
    }
    submitTransfer("config_restore",id,{version:preview.version,selection});
  }));
}

function rememberTransfer(value) {
  transferPending = value;
  try {
    if (value) sessionStorage.setItem(portalStorage + "transfer",JSON.stringify(value));
    else sessionStorage.removeItem(portalStorage + "transfer");
  } catch (_) {}
}
function scheduleTransferCheck(delay = 3000) {
  clearTimeout(transferPoll);
  if (transferPending && !ended && !document.hidden && navigator.onLine) transferPoll = setTimeout(checkTransfer,delay);
}
function acceptTransfer(data) {
  if (!data?.receipt || data.receipt.id !== transferPending?.id) return false;
  const receipt = data.receipt;
  applyCalendarOperation(data.calendarOperation);
  $("feedback").textContent = receipt.message || "设备未收到这次操作，请核对文件状态。";
  if (!operationBusy(receipt)) {
    if (receipt.state === "success" && transferPending.kind === "config_export") {
      $("config_download").href = location.pathname + "config-download/" + transferPending.id;
      $("config_download").hidden = false;
    }
    rememberTransfer(null);
  }
  renderControls();
  scheduleTransferCheck();
  return true;
}
async function checkTransfer() {
  if (!transferPending || ended) return;
  if (busy) { scheduleTransferCheck(); return; }
  const data = await request({_action:"transfer_status", _operation:transferPending.id},undefined,true);
  if (!acceptTransfer(data) && !ended) {
    $("feedback").textContent = "文件操作结果暂不确定，正在核对设备回执。";
    scheduleTransferCheck(6000);
  }
}
async function submitTransfer(kind,id,options = {}) {
  if (awaitingDevice() || ended || busy || activeUpload) return;
  rememberTransfer({kind,id});
  let rejected = false;
  const data = await request({_action:"transfer_submit",_operation:id,_revision:calendarOperation.revision,kind,...options},
    code => { rejected = [400,413,422].includes(code); });
  if (acceptTransfer(data) || ended) return;
  if (rejected) {
    rememberTransfer(null);
    renderControls();
    applyStatus(await request({_action:"status"},undefined,true));
  } else scheduleTransferCheck(500);
}
document.addEventListener("visibilitychange", () => scheduleTransferCheck(300));
window.addEventListener("online", () => scheduleTransferCheck(300));
