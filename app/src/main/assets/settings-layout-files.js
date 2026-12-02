let layoutId, layoutKind;
try {
  const stored = JSON.parse(sessionStorage.getItem(portalStorage + "layout"));
  if (["export","restore"].includes(stored?.kind) && /^[a-f0-9]{32}$/.test(stored.id)) {
    layoutId = stored.id;
    layoutKind = stored.kind;
  }
} catch (_) {}
let layoutBusy = false;
let layoutPoll;
let readingDiagnostics = false;

function rememberLayout(id, kind) {
  layoutId = id;
  layoutKind = kind;
  try {
    if (id) sessionStorage.setItem(portalStorage + "layout", JSON.stringify({id,kind}));
    else sessionStorage.removeItem(portalStorage + "layout");
  } catch (_) {}
}
function scheduleLayoutRead(delay = 2500) {
  clearTimeout(layoutPoll);
  if (layoutId && !ended && !document.hidden && navigator.onLine) layoutPoll = setTimeout(checkLayout,delay);
}

async function deviceRequest(fields, uploadId, bytes) {
  if (ended || Date.now() >= expires) throw new Error("扫码会话已过期，请重新扫码。");
  const timeout = new AbortController();
  const deadline = setTimeout(() => timeout.abort(), 15000);
  try {
    const response = await fetch(location.pathname + (uploadId ? "layout-upload/" + uploadId : ""), {
      method: "POST", cache: "no-store", signal: timeout.signal,
      body: bytes || new URLSearchParams(fields),
      headers: bytes ? {"Content-Type": "application/json", "X-DormPanel-CRC32": icsChecksum(new Uint8Array(bytes))} : undefined
    });
    if (response.status === 404) throw new Error("扫码会话已结束，请重新扫码。");
    if (uploadId) {
      if (!response.ok) throw new Error(await response.text());
      return;
    }
    const data = await response.json().catch(() => ({}));
    if (!response.ok) {
      const error = new Error(data.message || "设备暂时无法处理请求。");
      error.rejected = response.status === 422;
      throw error;
    }
    return data;
  } finally { clearTimeout(deadline); }
}

function layoutControls() {
  const disabled = ended || layoutBusy || Boolean(layoutId);
  $("layout_export").disabled = $("layout_restore").disabled = $("layout_file").disabled = disabled;
  $("layout_check").disabled = ended || layoutBusy || !layoutId;
}

function showLayoutReceipt(receipt) {
  if (!receipt || receipt.id !== layoutId) return;
  $("layout_result").textContent = receipt.message || "设备未接受此请求，请重新提交。";
  if (["checking", "pending", "running"].includes(receipt.state)) {
    scheduleLayoutRead();
    return;
  }
  if (receipt.state === "success" && layoutKind === "export") {
    const link = $("layout_download");
    link.href = location.pathname + "layout-download/" + layoutId;
    link.download = "DormPanel-layout.json";
    link.hidden = false;
  }
  if (receipt.state === "success" && layoutKind === "restore") $("layout_file").value = "";
  rememberLayout(null);
  renderControls();
}

async function checkLayout() {
  if (ended || layoutBusy || !layoutId) return;
  if (busy) { scheduleLayoutRead(); return; }
  clearTimeout(layoutPoll);
  layoutBusy = true;
  layoutControls();
  try {
    const data = await deviceRequest({_action:"layout_status", _operation:layoutId});
    applyCalendarOperation(data.operation);
    showLayoutReceipt(data.receipt);
  } catch (error) {
    $("layout_result").textContent = error.name === "AbortError" || error instanceof TypeError
      ? "暂时无法读取结果，请检查局域网或重新扫码。" : error.message;
    scheduleLayoutRead(6000);
  } finally { layoutBusy = false; layoutControls(); }
}

async function submitLayout(kind) {
  if (ended || layoutBusy || layoutId || busy || awaitingDevice()) return;
  const file = $("layout_file").files[0];
  if (kind === "restore" && (!file || !file.size || file.size > 128 * 1024)) {
    $("layout_result").textContent = "请选择非空且不超过 128 KiB 的 JSON 文件。";
    return;
  }
  layoutBusy = true;
  layoutControls();
  $("layout_download").hidden = true;
  $("layout_result").textContent = kind === "restore" ? "正在上传布局备份…" : "正在请求下载授权…";
  const id = portalId();
  try {
    const state = await deviceRequest({_action:"layout_state"});
    if (kind === "restore") await deviceRequest(null, id, await file.arrayBuffer());
    rememberLayout(id,kind);
    const reply = await deviceRequest({_action:"layout_submit", _operation:id, _revision:state.operation.revision, kind});
    applyCalendarOperation(reply.operation);
    showLayoutReceipt(reply.receipt);
  } catch (error) {
    if (error.rejected) rememberLayout(null);
    else scheduleLayoutRead(700);
    $("layout_result").textContent = error.name === "AbortError" || error instanceof TypeError
      ? "连接中断。如果请求已发送，请点击查看操作结果。" : error.message;
  } finally { layoutBusy = false; layoutControls(); }
}

async function readDiagnostics() {
  if (ended || readingDiagnostics) return;
  readingDiagnostics = true;
  $("diagnostic_refresh").disabled = true;
  try {
    const data = await deviceRequest({_action:"diagnostics"});
    $("diagnostic_report").value = data.report;
    renderDiagnosticSnapshot(data.snapshot);
    $("diagnostic_status").textContent = "";
  } catch (error) {
    $("diagnostic_status").textContent = error.name === "AbortError" || error instanceof TypeError
      ? "暂时无法读取诊断，请检查扫码会话和局域网。" : error.message;
  } finally { readingDiagnostics = false; $("diagnostic_refresh").disabled = ended; }
}

$("layout_export").onclick = () => submitLayout("export");
$("layout_restore").onclick = () => submitLayout("restore");
$("layout_check").onclick = checkLayout;
$("layout_download").onclick = () => setTimeout(() => { $("layout_download").hidden = true; }, 0);
$("diagnostic_refresh").onclick = readDiagnostics;
$("diagnostic_copy").onclick = async () => {
  const report = $("diagnostic_report");
  if (!report.value) return;
  report.select();
  let copied = false;
  try {
    if (navigator.clipboard) { await navigator.clipboard.writeText(report.value); copied = true; }
    else copied = document.execCommand("copy");
  } catch (_) {}
  $("diagnostic_status").textContent = copied ? "已复制脱敏报告。" : "报告已选中，请使用浏览器的复制命令。";
};
