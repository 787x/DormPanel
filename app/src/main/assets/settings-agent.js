function renderAgentHosts(data) {
  const container = $("agent_hosts");
  const formSlot = document.createElement("div");
  function submit(key, payload) {
    submitModule("agent", data.version, key, JSON.stringify(payload));
  }
  function edit(host) {
    const form = document.createElement("form");
    form.className = "management-field";
    const name = productivityField(form, "本机显示名", "text", host?.name || "");
    const url = productivityField(form, "HTTPS 地址", "text", host?.url || "");
    const id = productivityField(form, "Host ID", "text", host?.id || "");
    const pin = productivityField(form, "证书 SHA-256", "text", host?.sha256 || "");
    name.maxLength = 48;
    url.maxLength = 250;
    id.maxLength = 128;
    id.readOnly = !!host;
    pin.maxLength = 64;
    url.required = id.required = pin.required = true;
    const hint = document.createElement("p");
    hint.textContent = "请输入公开材料。请在 X08E 核对地址、主机和指纹，并在 X08E 输入配对码。";
    const save = portalButton("申请在 X08E 核对", () => form.requestSubmit());
    form.append(hint, save, portalButton("关闭", () => formSlot.replaceChildren()));
    form.onsubmit = event => {
      event.preventDefault();
      submit("host", {id:host?.id || "", name:name.value, url:url.value.trim(), hostId:id.value.trim(), sha256:pin.value.trim()});
    };
    formSlot.replaceChildren(form);
  }
  const rows = (data.hosts || []).map(host => {
    const row = document.createElement("article");
    row.className = "management-field";
    const label = document.createElement("strong");
    label.textContent = [host.name || host.id, host.status, host.coverageGaps ? "等待覆盖缺口 " + host.coverageGaps : ""].filter(Boolean).join(" · ");
    row.append(label, portalButton("编辑公开连接配置", () => edit(host)));
    for (const [key, text] of [[host.enabled ? "disable" : "enable",host.enabled ? "停用" : "启用"],
      [host.muted ? "unmute" : "mute",host.muted ? "恢复提醒" : "静音"],
      ["reconnect","重连"],["test","连接测试"],["unbind","本机解绑"]]) {
      const button = portalButton(text, () => submit(key,{id:host.id}));
      if (["test","reconnect"].includes(key)) button.disabled = !host.enabled || !host.paired || host.status === "全局已关闭";
      row.append(button);
    }
    return row;
  });
  container.replaceChildren(portalButton("添加主机公开配置", () => edit(null)), formSlot, ...rows);
}
