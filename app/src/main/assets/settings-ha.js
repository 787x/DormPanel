// The draft lives only in this tab. Saved secrets never appear in the model.
if (model.ha.fleet) (() => {
  const root = $("ha_manager"), payload = $("ha_fleet");
  groups.include_ha = ["ha_fleet"];
  secrets.push("ha_fleet");
  $("ha_legacy").hidden = true;
  let fleet, selected, stopCamera = () => {};
  const uid = () => Array.from(crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2,"0")).join("");
  function node(parent, tag, text = "", className = "") {
    const el = document.createElement(tag);
    el.textContent = text;
    el.className = className;
    parent.append(el);
    return el;
  }
  function button(parent, title, action, primary = false) {
    const b = node(parent, "button", title, primary ? "primary" : "");
    b.type = "button";
    b.onclick = action;
    return b;
  }
  const actions = parent => node(parent,"div","","actions");
  function nextName(items, prefix) {
    let n = 1;
    while (items.some(item => item.name === prefix + n)) n++;
    return prefix + n;
  }
  function changed(redraw = false) {
    payload.value = JSON.stringify(fleet);
    $("include_ha").checked = true;
    configDrafts.add("include_ha");
    if (redraw) render();
  }
  function input(parent, label, obj, field, type = "text", placeholder = "") {
    const el = node(node(parent, "label", label), "input");
    el.type = type;
    el.maxLength = type === "password" ? 8192 : field === "url" ? 2048 : field === "name" ? 64 : 255;
    el.autocomplete = type === "password" ? "new-password" : "off";
    el.spellcheck = false;
    el.placeholder = placeholder;
    el.value = obj[field] || "";
    el.oninput = () => { obj[field] = el.value; changed(); };
    return el;
  }
  function select(parent, title, entries, value, apply) {
    const el = node(node(parent,"label",title),"select");
    for (const [id, name] of entries) el.add(new Option(name,id));
    el.value = value;
    el.onchange = () => apply(el.value);
    return el;
  }
  function scanner(parent, input) {
    const controls = actions(parent);
    const status = node(parent, "output");
    const canvas = document.createElement("canvas");
    function decode(source, width, height) {
      if (!width || !height) return false;
      const scale = Math.min(1, 2048 / Math.max(width, height));
      canvas.width = Math.round(width * scale);
      canvas.height = Math.round(height * scale);
      const ctx = canvas.getContext("2d", {willReadFrequently:true});
      ctx.drawImage(source,0,0,canvas.width,canvas.height);
      const image = ctx.getImageData(0,0,canvas.width,canvas.height);
      const code = jsQR(image.data, image.width, image.height);
      canvas.width = canvas.height = 0;
      if (!code) return false;
      const value = code.data.trim();
      if (value.length > 8192 || !/^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(value)) {
        status.textContent = "二维码内容不像 HA 长期令牌，请重新选择。";
        return true;
      }
      if (!input.isConnected || ended) return true;
      input.value = value;
      input.dispatchEvent(new Event("input",{bubbles:true}));
      status.textContent = "已识别令牌，请核对凭据名称后提交。";
      return true;
    }
    function pick(camera) {
      stopCamera();
      const file = document.createElement("input");
      file.type = "file";
      file.accept = "image/*";
      if (camera) file.setAttribute("capture","environment");
      file.onchange = async () => {
        const image = file.files[0];
        if (!image) return;
        status.textContent = "正在本机识别…";
        try {
          const bitmap = await createImageBitmap(image);
          try {
            if (!decode(bitmap,bitmap.width,bitmap.height)) status.textContent = "未找到二维码，请裁剪图片后重试或粘贴令牌。";
          } finally { bitmap.close(); }
        } catch (_) { status.textContent = "无法读取图片，请选择 PNG 或 JPEG 截图。"; }
      };
      file.click();
    }
    button(controls,"扫一扫",async () => {
      if (!window.isSecureContext || !navigator.mediaDevices?.getUserMedia) return pick(true);
      stopCamera();
      const video = node(parent,"video");
      video.playsInline = true;
      video.muted = true;
      const close = button(parent,"关闭相机",() => stopCamera());
      let timer, stream, closed = false;
      const stop = stopCamera = () => {
        closed = true;
        clearTimeout(timer);
        stream?.getTracks().forEach(t => t.stop());
        video.remove();
        close.remove();
      };
      try {
        stream = await navigator.mediaDevices.getUserMedia({video:{facingMode:{ideal:"environment"}}});
        if (closed) return stop();
        video.srcObject = stream;
        await video.play();
        function read() {
          if (closed || root.closest("[hidden]") || document.hidden) return stop();
          if (decode(video, video.videoWidth, video.videoHeight)) stop();
          else timer = setTimeout(read,350);
        }
        read();
      } catch (_) { stop(); status.textContent = "相机不可用，请使用拍照或相册。"; }
    });
    button(controls,"拍照",() => pick(true));
    button(controls,"从相册选择",() => pick(false));
  }
  function render() {
    stopCamera();
    root.replaceChildren();
    const list = fleet.servers;
    const server = list.find(s => s.id === selected);
    node(root,"p","仅在可信局域网使用。图片在手机上识别，新令牌通过 HTTP 明文提交。请在音箱上核对并确认。","muted");
    if (list.length) select(root,"正在编辑",list.map(s => [s.id,(s.id === fleet.selected ? "● " : "") + s.name]),selected,id => {
      selected = id; render();
    });
    const top = actions(root);
    button(top,"＋ 服务器",() => {
      selected = uid();
      list.push({id:selected,name:nextName(list,"服务器 "),keys:[],addresses:[],weather:""});
      if (!fleet.selected) { fleet.selected = selected; fleet.mode = "HOME_ASSISTANT"; }
      changed(true);
    }, !list.length);
    if (!server) return;
    const state = node(root,"p","","muted");
    const enabled = server.addresses.filter(a => a.enabled && a.key).length;
    state.textContent = enabled ? "已启用 " + enabled + " 个地址" : "尚无可连接地址，请添加凭据并绑定地址。";
    const active = selected === fleet.selected && fleet.mode === "HOME_ASSISTANT";
    button(top,active ? "已选用" : "切换到此服务器",() => {
      fleet.selected = selected; fleet.mode = "HOME_ASSISTANT"; changed(true);
    }, !active).disabled = active;
    button(top,"删除服务器",() => {
      if (!confirm("删除「" + server.name + "」及其地址、凭据？关联卡片将隐藏。")) return;
      list.splice(list.indexOf(server),1);
      if (selected === fleet.selected) fleet.selected = list[0]?.id || "";
      selected = fleet.selected;
      changed(true);
    });
    input(root,"服务器名称",server,"name").addEventListener("input", () => {
      root.querySelectorAll("option").forEach(o => { if (o.value === selected) o.textContent = server.name; });
    });
    select(root,"连接模式",[["HOME_ASSISTANT","连接 HA"],["DEMO","演示模式"]],fleet.mode,v => {fleet.mode=v;changed(true);});
    input(root,"首选天气实体（可选）",server,"weather","text","weather.home");
    const keys = server.keys, addresses = server.addresses;
    node(root,"h3","访问地址 · 从上到下依次尝试");
    addresses.forEach((a,i) => {
      const card = node(root,"article");
      input(card,"优先级 " + (i+1),a,"url","text","http://homeassistant.local:8123").inputMode = "url";
      select(card,"使用凭据",[["","未绑定 · 停用"],...keys.map(k => [k.id,k.name])],a.key,id => {
        a.key = id; a.enabled = !!id; changed(true);
      });
      const tools = actions(card);
      for (const [title,offset] of [["↑ 上移",-1],["↓ 下移",1]]) {
        const j = i + offset;
        if (addresses[j]) button(tools,title,() => {
          [addresses[i],addresses[j]] = [addresses[j],addresses[i]]; changed(true);
        });
      }
      if (a.key) button(tools,a.enabled ? "停用" : "启用",() => { a.enabled = !a.enabled; changed(true); });
      button(tools,"移除",() => { addresses.splice(i,1); changed(true); });
    });
    button(root,"＋ 添加地址",() => {
      addresses.push({id:uid(),fresh:true,url:"",key:keys[0]?.id || "",enabled:!!keys.length});
      changed(true);
      Array.from(root.querySelectorAll('input[inputmode="url"]')).pop()?.focus();
    });
    node(root,"h3","凭据");
    keys.forEach((key,i) => {
      const card = node(root,"article");
      const used = addresses.filter(a => a.key === key.id);
      input(card,"凭据名称",key,"name").addEventListener("input",() => {
        root.querySelectorAll("option").forEach(o => { if (o.value === key.id) o.textContent = key.name; });
      });
      const token = input(card,"长期访问令牌",key,"token","password",key.fresh ? "在此粘贴或扫码" : "留空保留，更新会影响所有引用地址");
      scanner(card,token);
      node(card,"p",used.length ? "用于 " + used.map(a => a.url || "新地址").join("、") : "尚未使用","muted");
      button(card,"删除 / 批量换绑",() => {
        const box = node(card,"div");
        const replacement = select(box,"删除后如何处理关联地址",[["","停用并保留地址"],...keys.filter(k => k !== key).map(k => [k.id,"换绑到 " + k.name])],"",()=>{});
        const bar = actions(box);
        button(bar,"取消",() => box.remove());
        button(bar,"确认删除",() => {
          addresses.filter(a => a.key === key.id).forEach(a => {
            a.key = replacement.value;
            if (!a.key) a.enabled = false;
          });
          keys.splice(i,1);
          changed(true);
        });
      });
    });
    button(root,"＋ 添加凭据",() => {
      const key = {id:uid(),name:nextName(keys,"凭据 "),fresh:true};
      keys.push(key);
      if (keys.length === 1) addresses.filter(a => !a.key && a.fresh).forEach(a => {a.key = key.id; a.enabled = true;});
      changed(true);
      Array.from(root.querySelectorAll('input[type="password"]')).pop()?.focus();
    });
  }
  window.updateHaStatus = data => {
    const states = {NOT_CONFIGURED:"未配置",CONNECTING:"连接中",SYNCING:"同步状态中",CONNECTED:"已连接",
      RECONNECTING:"重连中",AUTH_ERROR:"认证失败",ERROR:"连接异常"};
    const active = data.fleet.servers.find(s => s.id === data.fleet.selected);
    $("ha_status").textContent = [active?.name,states[data.state],data.live,data.problem].filter(Boolean).join(" · ");
  };
  window.updateHaEditor = data => {
    fleet = JSON.parse(JSON.stringify(data.fleet));
    selected = fleet.selected;
    payload.value = "";
    render();
  };
  $("include_ha").addEventListener("change", () => {
    if ($("include_ha").checked && fleet) changed();
  });
  window.validateHaEditor = () => {
    for (const s of fleet.servers) {
      let message = "";
      if (!s.name.trim() || fleet.servers.some(other => other !== s && other.name.trim() === s.name.trim()))
        message = "请填写不重复的服务器名称。";
      else if (s.keys.some(k => !k.name.trim() || (k.fresh && !k.token?.trim()) ||
        s.keys.some(other => other !== k && other.name.trim() === k.name.trim())))
        message = "请补全凭据名称和令牌，名称不能重复。";
      else if (s.addresses.some(a => !a.url.trim())) message = "请补全访问地址或移除空行。";
      if (message) {
        selected = s.id;
        render();
        openTab("ha");
        const warning = document.createElement("p");
        warning.className = "error";
        warning.textContent = message;
        root.prepend(warning);
        warning.scrollIntoView({block:"center"});
        return false;
      }
    }
    return true;
  };
  window.clearHaEditor = () => { stopCamera(); root.replaceChildren(); fleet = null; payload.value = ""; };
  document.addEventListener("visibilitychange",() => { if (document.hidden) stopCamera(); });
  window.addEventListener("pagehide",() => stopCamera());
  window.updateHaStatus(model.ha);
  window.updateHaEditor(model.ha);
})();
