const route = '/api/productivity';
const editRoute = route + '/edit';
const uuid = () => {
  // fnOS may serve an HTTP LAN origin where crypto.randomUUID is unavailable.
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
  return [hex.slice(0,8), hex.slice(8,12), hex.slice(12,16), hex.slice(16,20), hex.slice(20)].join('-');
};
const context = ({ workspaceId, datasetId, version, catalogVersion }) => ({ workspaceId, datasetId, version, catalogVersion });
const sameContext = (a, b) => a && b && Object.keys(context(a)).every(key => a[key] === b[key]);
const normalize = text => text.replace(/\r\n?/g, '\n');
const sameCourse = (left, right) => left?.sourceId === right?.sourceId && left?.seriesId === right?.seriesId;
const courseIdentity = course => course ? [course.sourceId, course.seriesId].filter(v => v !== null).join(' / ') : '未关联课程';
const dateText = due => due ? due.date + (due.time ? ` ${due.time} UTC${due.offset}` : '') : '';
const priorityLabels = { NORMAL:'普通', LOW:'低', HIGH:'高' };
const repeatLabels = { NONE:'不重复', DAILY:'每天', WEEKLY:'每周', MONTHLY:'每月', YEARLY:'每年' };
const academicLabels = { HOMEWORK:'作业', EXAM:'考试' };
const editablePlan = ({ anchor = null, priority = 'NORMAL', repeat = 'NONE', rule } = {}) => ({ anchor, priority, repeat,
  rule:{ interval:1, weekdays:0, monthEnd:false, until:null, count:null, zone:null, ...rule } });
function todoDetails(task, now = new Date()) {
  if (!task.plan) return '';
  const { due, plan, completed } = task;
  const today = [now.getFullYear(), String(now.getMonth()+1).padStart(2,'0'), String(now.getDate()).padStart(2,'0')].join('-');
  const late = due && !completed && !plan.ended && (due.time ? Date.parse(`${due.date}T${due.time}${due.offset}`) < +now : due.date < today);
  return [dateText(due), late && '逾期', plan.priority !== 'NORMAL' && priorityLabels[plan.priority]+'优先级',
    plan.repeat !== 'NONE' && repeatLabels[plan.repeat], plan.ended && (plan.skippedFinal ? '已跳过最后一期' : '重复已结束'),
    task.nextDue && '下期 ' + dateText(task.nextDue)].filter(Boolean).join(' · ');
}

// Textarea normalizes newlines. Keep exact raw bytes in untouched regions of each edit.
function updateBody(raw, next, pasted) {
  const before = normalize(raw);
  if (before === next) return raw;
  let prefix = 0, suffix = 0;
  while (prefix < Math.min(before.length, next.length) && before[prefix] === next[prefix]) prefix++;
  while (suffix < Math.min(before.length, next.length) - prefix && before.at(-1-suffix) === next.at(-1-suffix)) suffix++;
  const rawOffset = index => {
    let i = 0;
    for (let n = 0; n < index; n++, i++) if (raw[i] === '\r' && raw[i+1] === '\n') i++;
    return i;
  };
  const inserted = next.slice(prefix, next.length-suffix);
  const newline = raw.match(/\r\n|\r|\n/)?.[0] ?? '\n';
  return raw.slice(0, rawOffset(prefix)) +
    (pasted !== undefined && normalize(pasted) === inserted ? pasted : inserted.replaceAll('\n', newline)) +
    raw.slice(rawOffset(before.length-suffix));
}

export function installProductivity({ host, get, post, el, button, confirmAction, sync, sources, openConflictReview, reload, obsoleteView, canWrite }) {
  let mode, scope, epoch = 0, models = {};
  const model = () => models[mode] ??= { offset:0, taskOffset:0, conflictOffset:0 };
  const read = (view, params = {}) => get(route + '?' + new URLSearchParams({ view, ...params }));
  function leave() { ++epoch; mode = null; host.hidden = true; }
  function open(page, workspace) {
    if (scope !== workspace) { scope = workspace; models = {}; }
    mode = page;
    host.hidden = false;
    if (workspace) return refresh();
    host.replaceChildren(el('p', '正在读取工作区…'));
  }
  async function refresh() {
    if (!mode) return;
    const state = model(), ticket = ++epoch, todo = mode === 'todo', academic = mode === 'academic';
    host.setAttribute('aria-busy', 'true');
    if (!state.draft) host.replaceChildren(el('p', '正在读取…'));
    else for (const b of host.querySelectorAll('button[type=submit]')) b.disabled = true;
    try {
      const filter = state.course ? { seriesId:state.course.seriesId,
        ...(state.course.sourceId === null ? {} : { sourceId:state.course.sourceId }) } : {};
      const list = await read(academic ? 'academic.list' : todo ? 'todo.lists' : 'memo.list', { offset:state.offset, ...filter });
      if (ticket !== epoch) return;
      if (!list.rows?.length && state.offset && list.total) { state.offset = 0; return refresh(); }
      if (!academic && list.availability === 'ready' && !state.selected) state.selected = list.rows[0]?.id;
      let detail = null;
      if (academic && list.availability === 'ready') {
        detail = await read('academic.courses', { offset:state.courseOffset ?? 0 });
        if (!sameContext(list, detail)) throw Error('课程版本已变化，请重新读取');
        if (detail.offset && !detail.rows.length) { state.courseOffset = 0; return refresh(); }
      } else if (list.availability === 'ready' && state.selected) {
        if (todo) {
          const selected = await read('todo.get', { id:state.selected });
          if (ticket !== epoch) return;
          if (!sameContext(list, selected)) throw Error('工作区版本已变化，请重新读取');
          if (selected.list) {
            const tasks = await read('todo.tasks', { id:state.selected, offset:state.taskOffset });
            if (!sameContext(selected, tasks)) throw Error('任务版本已变化，请重新读取');
            if (ticket !== epoch) return;
            if (!tasks.rows.length && state.taskOffset && tasks.total) { state.taskOffset = 0; return refresh(); }
            detail = { ...tasks, taskIds:selected.taskIds };
          }
        } else {
          const selected = await read('memo.get', { id:state.selected });
          if (!sameContext(list, selected)) throw Error('备忘版本已变化，请重新读取');
          if (selected.memo) detail = selected;
        }
      }
      const conflicts = list.conflict && list.availability === 'ready'
        ? await read('productivity.conflicts', { offset:state.conflictOffset }) : null;
      if (ticket !== epoch) return;
      if (conflicts && !sameContext(list, conflicts)) throw Error('冲突版本已变化，请重新读取');
      if (conflicts?.total && !conflicts.rows.length) { state.conflictOffset = 0; return refresh(); }
      state.data = { list, detail, conflicts };
      render();
    } catch (error) {
      if (ticket !== epoch || obsoleteView(error)) return;
      state.data = null;
      state.message = '读取失败：' + error.message;
      render();
    } finally {
      if (ticket === epoch) host.removeAttribute('aria-busy');
    }
  }

  function pageButtons(value, step, change) {
    const nav = el('nav');
    if (value.offset > 0) nav.append(button('上一页', () => change(Math.max(value.offset - step, 0))));
    if (value.next !== null) nav.append(button('下一页', () => change(value.next)));
    return nav;
  }
  function writable(control, allowed) { control.disabled = !allowed; return control; }
  async function apply(snapshot, request, draft) {
    const state = model(), ticket = epoch;
    const current = () => mode && state === model() && ticket === epoch;
    try {
      if (!canWrite()) throw Error('请先等待写入结束或核对上一次结果');
      if (!sameContext(snapshot, state.data?.list)) throw Error('草稿版本已过期，请重新读取');
      if (draft) draft.sending = true;
      await post(editRoute, { ...context(snapshot), ...request });
      if (draft && state.draft === draft) delete state.draft;
      if (current()) {
        if (request.action === 'todo.createList' || request.action === 'memo.create') {
          state.selected = request.id;
          state.taskOffset = 0;
        }
        state.message = '';
      }
      if (mode && state === model()) await reload();
    } catch (error) {
      if (obsoleteView(error)) return;
      if (draft && state.draft === draft) draft.error = error.message;
      if (current()) { state.message = error.message; render(); }
    } finally {
      if (draft) draft.sending = false;
      if (current()) render();
    }
  }
  async function discard(state) {
    if (!state.draft) return true;
    if (state.draft.changed && !await confirmAction('当前草稿尚未保存。放弃草稿？', '放弃草稿')) return false;
    delete state.draft;
    return true;
  }
  function start(snapshot, action, values, fields) {
    const state = model();
    state.draft = { snapshot, action, values, fields };
    render();
    host.querySelector('.productivity-form input, .productivity-form textarea')?.focus();
  }
  function selectField(parent, label, options, value, change) {
    const field = el('label', label), select = el('select');
    select.setAttribute('aria-label', label);
    for (const [key, text] of options) {
      const option = el('option', text); option.value = key;
      select.append(option);
    }
    select.value = value;
    select.onchange = () => change(select.value);
    field.append(select); parent.append(field);
  }
  function dateFields(parent, label, value, change, required) {
    const result = { date:'', time:null, offset:null, ...value };
    for (const [key, name, type, size] of [['date',label,'date',10], ['time','具体时间','time',5],
      ['offset','具体时间的 UTC 偏移（如 +08:00）','text',6]]) {
      const field = el('label', name), control = el('input');
      control.type = type; control.value = result[key] ?? ''; control.maxLength = size;
      if (key === 'date') { control.required = required; control.min = '0001-01-01'; control.max = '9999-12-31'; }
      control.oninput = () => {
        result[key] = control.value || (key === 'date' ? '' : null);
        change(result.date || result.time || result.offset ? { ...result } : null);
      };
      field.append(control); parent.append(field);
    }
  }
  function courseSelector(parent, state, selected, change, empty) {
    const page = state.data?.detail;
    const choices = page?.rows ? [...page.rows] : [];
    if (selected && !choices.some(row => sameCourse(row.course, selected))) {
      choices.unshift({ course:selected, title:'当前选择' });
    }
    selectField(parent, '课程', [['',empty], ...choices.map(({ title, course }, i) =>
      [String(i), `${title} · ${courseIdentity(course)}`])],
    selected ? String(choices.findIndex(row => sameCourse(row.course, selected))) : '',
    value => change(value === '' ? null : choices[Number(value)].course));
    if (page?.rows) parent.append(pageButtons(page, 20, offset => { state.courseOffset = offset; return refresh(); }));
  }
  function editor(state, allowed) {
    const draft = state.draft;
    const form = el('form', null, 'panel productivity-form'), status = el('p', null, 'hint');
    const valid = sameContext(draft.snapshot, state.data?.list);
    const statusText = () => status.textContent = !valid ? '编辑版本已失效。可复制草稿，取消后重新读取。'
      : draft.changed ? '有未保存的草稿' : '正在编辑';
    form.append(status);
    for (const [key, label, bytes] of draft.fields) {
      const field = el('label', label), control = el('textarea');
      control.value = draft.values[key] ?? '';
      control.rows = key === 'body' ? 12 : key === 'text' ? 3 : 1;
      const count = el('small');
      let pasted;
      control.onpaste = event => { pasted = event.clipboardData?.getData('text/plain'); };
      const countBytes = () => {
        const size = new TextEncoder().encode(draft.values[key] ?? '').length;
        count.textContent = `${size} / ${bytes} B`;
        control.setCustomValidity(size > bytes ? '超过 UTF-8 字节限制' : '');
      };
      control.oninput = () => {
        draft.values[key] = updateBody(draft.values[key] ?? '', control.value, pasted);
        pasted = undefined;
        draft.changed = true;
        statusText();
        countBytes();
      };
      if (key !== 'body' && key !== 'note') control.required = true;
      countBytes();
      if (key === 'note') {
        const presence = el('input');
        presence.type = 'checkbox';
        presence.checked = draft.values.note !== null;
        control.disabled = !presence.checked;
        presence.onchange = () => {
          draft.values.note = presence.checked ? '' : null;
          control.value = '';
          control.disabled = !presence.checked;
          change();
          countBytes();
        };
        const choice = el('label');
        choice.append(presence, ' 包含备注');
        form.append(choice);
      }
      field.append(control, count); form.append(field);
    }
    const change = () => { draft.changed = true; statusText(); };
    if (draft.values.plan) {
      const plan = draft.values.plan;
      dateFields(form, '截止日期', plan.anchor, anchor => { plan.anchor = anchor; change(); }, false);
      selectField(form, '优先级', Object.entries(priorityLabels), plan.priority, value => { plan.priority = value; change(); });
      const options = el('fieldset'), weekly = el('div'), monthly = el('div');
      const visibility = () => {
        options.disabled = options.hidden = plan.repeat === 'NONE';
        weekly.hidden = plan.repeat !== 'WEEKLY';
        monthly.hidden = plan.repeat !== 'MONTHLY';
      };
      selectField(form, '重复', Object.entries(repeatLabels), plan.repeat, value => {
        plan.repeat = value;
        visibility(); change();
      });
      function ruleInput(container, label, key, type, min, max) {
        const field = el('label', label), input = el('input');
        input.type = type;
        if (type === 'checkbox') input.checked = plan.rule[key];
        else input.value = plan.rule[key] ?? '';
        if (min) input.min = min;
        if (max) input.max = max;
        input.oninput = () => {
          plan.rule[key] = type === 'checkbox' ? input.checked :
            input.value === '' ? null : type === 'number' ? input.valueAsNumber : input.value.trim() || null;
          change();
        };
        if (key === 'interval') input.required = true;
        field.append(input); container.append(field);
      }
      ruleInput(options, '间隔 N', 'interval', 'number', 1, 365);
      for (const [index, name] of Array.from('一二三四五六日').entries()) {
        const field = el('label', '星期' + name), input = el('input'), bit = 1 << index;
        input.type = 'checkbox';
        input.checked = !!(plan.rule.weekdays & bit);
        input.onchange = () => {
          if (input.checked) plan.rule.weekdays |= bit;
          else plan.rule.weekdays &= ~bit;
          change();
        };
        field.append(input); weekly.append(field);
      }
      options.append(weekly, monthly);
      ruleInput(monthly, '每月最后一天', 'monthEnd', 'checkbox');
      ruleInput(options, '截至日期（含当天）', 'until', 'date');
      ruleInput(options, '结束次数', 'count', 'number', 1, 3652059);
      ruleInput(options, 'IANA 时区（留空沿用固定 UTC 偏移）', 'zone', 'text');
      options.append(el('p', '结束日期和次数任选一项，均留空时永不结束。修改重复规则或日期后从第一期开始。'));
      form.append(options); visibility();
    }
    if (draft.action.startsWith('academic.')) {
      selectField(form, '类型', Object.entries(academicLabels), draft.values.kind, kind => {
        draft.values.kind = kind;
        if (kind === 'EXAM') draft.values.completed = false;
        change();
      });
      dateFields(form, '日期', draft.values.due, due => { draft.values.due = due; change(); }, true);
      courseSelector(form, state, draft.values.course, course => { draft.values.course = course; change(); }, '未关联课程');
    }
    statusText();
    const error = el('p', draft.error, 'warning'); error.setAttribute('role', 'alert');
    const save = el('button', '保存本机', 'primary');
    save.type = 'submit';
    save.disabled = !valid || !allowed || draft.sending;
    form.append(error, save, button('取消编辑', () => { delete state.draft; render(); }));
    form.onsubmit = async event => {
      event.preventDefault();
      if (save.disabled) return;
      save.disabled = true;
      const values = { ...draft.values };
      if (values.plan) {
        const { repeat, rule } = values.plan;
        values.plan = { ...values.plan, rule:repeat === 'NONE' ? editablePlan().rule : { ...rule,
          weekdays:repeat === 'WEEKLY' ? rule.weekdays : 0, monthEnd:repeat === 'MONTHLY' && rule.monthEnd } };
      }
      await apply(draft.snapshot, { action:draft.action, ...values }, draft);
      if (save.isConnected) save.disabled = !sameContext(draft.snapshot, state.data?.list) || !canWrite();
    };
    return form;
  }

  function conflictRows(panel, conflicts) {
    const sides = [['base','共同基线'],['local','fnOS 本机'],['remote','远端方案']];
    const types = { 'todo.list':'Todo 清单', 'todo.task':'Todo 任务', 'memo.text':'备忘', 'class':'课程',
      'event':'事件', 'source':'导入来源', 'date':'日期调整', 'edit':'课程覆盖', 'term':'学期',
      'course.color':'课程颜色', 'course.schedule':'课程时段', 'todo.plan':'Todo 属性', 'academic.item':'作业／考试' };
    const fields = { 'todo.list':[['name','名称']], 'memo.text':[['title','标题'],['body','正文']],
      'todo.task':[['listId','所属清单（listId）'],['position','顺序（position）'],
        ['completed','完成状态（completed）'],['text','任务正文（text）']] };
    for (const row of conflicts.rows) {
      panel.append(el('h4', `关联组 ${row.group} · ${types[row.typeId] ?? '未知记录'}`),
        el('p', `${row.typeId} / ${row.recordId}`));
      if (row.parts) panel.append(el('p', `记录内容分段 ${row.part} / ${row.parts}`));
      const group = el('div', null, 'productivity-conflict');
      for (const [key, label] of sides) {
        const side = row[key], column = el('div');
        column.append(el('strong', label));
        if (row.unknownSides.includes(key)) column.append(el('p', '该侧记录无法完整读取'));
        else if (side === null) column.append(el('p', '不存在'));
        else if (!fields[row.typeId]) column.append(el('pre', row.parts ? side : JSON.stringify(side, null, 2)));
        else for (const [field, name] of fields[row.typeId]) {
          const changed = new Set(sides.map(([s]) => row[s]?.[field])).size > 1;
          column.append(el('small', name, changed ? 'warning' : undefined),
            el('pre', field === 'completed' ? (side[field] ? '已完成' : '未完成') : String(side[field])));
        }
        group.append(column);
      }
      panel.append(group);
    }
    if (conflicts.rows.length) panel.append(el('p', `关联记录 ${conflicts.offset+1} / ${conflicts.total}`));
  }

  function decisionButtons(panel, enabled, decide) {
    for (const [choice, label] of [['local','采用本机冲突方案'],['remote','采用远端冲突方案']]) {
      panel.append(writable(button(label, () => decide(choice, label)), enabled));
    }
  }

  function renderConflicts(conflicts, state) {
    const panel = el('section', null, 'panel');
    panel.append(el('h3', '共享效率冲突'));
    conflictRows(panel, conflicts);
    panel.append(pageButtons(conflicts, 1, offset => { state.conflictOffset = offset; return refresh(); }));
    panel.append(el('p', conflicts.hidden ? '此页未展示课程等其他业务记录。请检查完整范围后决定。'
      : '请检查全部关联记录后决定。'), button('查看完整共享冲突', openConflictReview));
    return panel;
  }

  async function reviewConflicts(form, panel, close) {
    let initial, request = 0, confirmScope;
    const examined = new Set();
    const cursors = new Map();
    async function page(offset) {
      const ticket = ++request;
      const reviewCursor = cursors.get(offset);
      const current = await read('productivity.conflicts', { scope:'all', offset, ...(reviewCursor ? { reviewCursor } : {}) });
      if (!form.current() || ticket !== request) return;
      initial ??= current;
      if (!sameContext(initial, current) || initial.token !== current.token || initial.scopeId !== current.scopeId) {
        panel.replaceChildren(el('p', '冲突版本已变化，请关闭后重新打开。'));
        return;
      }
      if (!current.conflict) {
        panel.replaceChildren(el('p', '当前没有共享冲突。'));
        return;
      }
      if (current.rows.length) examined.add(offset);
      if (current.reviewCursor) cursors.set(current.next, current.reviewCursor);
      if (current.confirmScope) confirmScope = current.confirmScope;
      panel.replaceChildren(el('p', `本次决定覆盖全部 ${current.groups} 个冲突组。独立修改仍保留。`));
      conflictRows(panel, current);
      panel.append(pageButtons(current, 1, page));
      if (!current.complete) panel.append(el('p', '有记录无法完整展示。当前无法提交决定。'));
      else if (examined.size !== current.total) panel.append(el('p', `请逐页检查关联记录（${examined.size} / ${current.total}）。`));
      decisionButtons(panel, !!confirmScope && examined.size === current.total && !current.contextBlock && canWrite(),
        async (choice, label) => {
          if (!await confirmAction(`${label}？此次决定应用于全部冲突组。`, label) || !form.current() || ticket !== request) return;
          close();
          try {
            await post(editRoute, { ...context(current), action:'productivity.resolve', token:current.token, choice, confirmScope });
            await reload();
          } catch { /* The shared write status displays the rejection or pending verification. */ }
        });
    }
    await page(0);
  }

  function render() {
    const state = model(), todo = mode === 'todo', academic = mode === 'academic';
    const { list, detail, conflicts } = state.data ?? {};
    const actions = el('nav');
    actions.append(button('重新读取', refresh), button('检查并同步', sync), button('课程表与共享', sources));
    host.replaceChildren(actions);
    if (state.message) {
      const message = el('p', state.message);
      message.setAttribute('role', 'status');
      host.append(message);
    }
    if (!list) {
      if (state.draft) host.append(editor(state, false));
      return;
    }
    const statuses = [
      list.availability === 'unsupported' && '当前格式不支持共享效率内容。请在课程表与共享中使用创建、加入或安全迁移入口。',
      list.availability === 'uninitialized' && '尚未完成共享数据集初始化或加入验证。请打开课程表与共享。',
      list.recovery && '恢复保护生效',
      list.conflict && '存在共享冲突',
      list.syncError && '同步异常，请检查连接和同步状态',
      list.pending ? '发布结果待确认' : list.dirty ? '本机已保存，待发布' : list.remoteConfirmed && '最近发布已取得远端精确回读确认',
    ].filter(Boolean);
    host.append(el('p', [...statuses, '其他设备接收情况未知。'].join(' · ')));
    if (list.writeBlock) host.append(el('p', '编辑受限：' + list.writeBlock, 'warning'));
    const types = academic ? ['academic.item'] : todo ? ['todo.list','todo.task','todo.plan'] : ['memo.text'];
    const unreadable = list.unreadableTypes?.some(type => types.includes(type));
    if (unreadable) host.append(el('p', '部分记录版本不受支持，只显示当前可以读取的内容。', 'warning'));
    if (conflicts) host.append(renderConflicts(conflicts, state));
    const allowed = !list.writeBlock && !list.writeInFlight && canWrite();
    if (state.draft) host.append(editor(state, allowed));
    if (list.availability !== 'ready') return;
    const layout = el('div', null, 'productivity-layout'), sidebar = el('section', null, 'panel'), content = el('section', null, 'panel');
    const choose = async id => {
      const ticket = epoch;
      if (!await discard(state) || ticket !== epoch) return;
      state.selected = id; state.taskOffset = 0; state.message = '';
      await refresh();
    };
    const edit = (label, action, values, fields) => writable(button(label, () => start(list, action, values, fields)), allowed && !state.draft);
    const remove = (label, description, request) => writable(button(label, async () => {
      const ticket = epoch;
      if (await confirmAction(description, label) && ticket === epoch) await apply(list, request);
    }), allowed && !state.draft);
    const listName = ['name','清单名称',256], taskText = ['text','任务正文',4096];
    const memoTitle = ['title','备忘标题',256], memoBody = ['body','备忘正文',32768];
    if (academic) {
      courseSelector(sidebar, state, state.course, async course => {
        const ticket = epoch;
        if (!await discard(state)) { if (ticket === epoch) render(); return; }
        if (ticket !== epoch) return;
        state.course = course; state.offset = 0; await refresh();
      }, '全部课程');
      const fields = [['title','标题',256], ['note','备注',4096]];
      sidebar.append(edit('新增作业／考试', 'academic.create', { id:uuid(), kind:'HOMEWORK', title:'', note:null,
        due:null, course:state.course ?? null, completed:false }, fields));
      if (!list.total && !unreadable) content.append(el('p', '暂无作业或考试'));
      for (const { typeId, courseTitle, ...item } of list.rows) {
        const row = el('div', null, 'productivity-item');
        const course = item.course ? `${courseTitle ?? '课程不可用'} · ${courseIdentity(item.course)}` : '未关联课程';
        row.append(el('h3', academicLabels[item.kind] + ' · ' + item.title),
          el('p', dateText(item.due) + ' · ' + course));
        if (item.note !== null) row.append(item.note ? el('pre', item.note) : el('small', '空备注'));
        if (item.kind === 'HOMEWORK') row.append(writable(button(item.completed ? '取消完成' : '标为完成', () =>
          apply(list, { action:'academic.edit', ...item, completed:!item.completed })), allowed && !state.draft));
        row.append(edit('编辑事项', 'academic.edit', item, fields),
          remove('删除事项', `删除「${item.title}」？`, { action:'academic.delete', id:item.id }));
        content.append(row);
      }
      content.append(pageButtons(list, 20, offset => { state.offset = offset; return refresh(); }));
      layout.append(sidebar, content); host.append(layout);
      return;
    }
    sidebar.append(el('h2', todo ? 'Todo 清单' : '备忘列表'), edit(todo ? '新建清单' : '新建备忘',
      todo ? 'todo.createList' : 'memo.create', todo ? { id:uuid(), name:'' } : { id:uuid(), title:'', body:'' },
      todo ? [listName] : [memoTitle, memoBody]));
    if (!list.total && !unreadable) sidebar.append(el('p', todo ? '还没有清单。' : '还没有备忘。'));
    for (const row of list.rows) {
      const item = el('div', null, 'productivity-item'), select = button(row.name ?? row.title, () => choose(row.id));
      select.setAttribute('aria-pressed', String(state.selected === row.id));
      item.append(select, el('small', todo ? `${row.remaining} 项未完成 · 共 ${row.total} 项` : row.preview));
      sidebar.append(item);
    }
    sidebar.append(pageButtons(list, 20, offset => { state.offset = offset; return refresh(); }));
    if (!detail) content.append(el('p', todo ? '请选择 Todo 清单。' : '请选择备忘。'));
    else if (todo) {
      const { id, name, remaining, total } = detail.list;
      content.append(el('h2', name), el('p', `${remaining} 项未完成 · 共 ${total} 项`),
        edit('重命名清单', 'todo.renameList', { id, name }, [listName]),
        edit('新增任务', 'todo.createTask', { id:uuid(), listId:id, text:'', plan:editablePlan() }, [taskText]),
        remove('删除清单', `删除「${name}」及其全部 ${total} 项任务？`, { action:'todo.deleteList', id, taskIds:detail.taskIds }));
      if (!total && !unreadable) content.append(el('p', '还没有任务。'));
      for (const task of detail.rows) {
        const row = el('div', null, 'productivity-item');
        const occurrence = task.plan?.repeat && task.plan.repeat !== 'NONE' ? task.plan.occurrence : undefined;
        row.append(el('p', task.text));
        const details = todoDetails(task);
        if (details) row.append(el('p', details));
        if (occurrence !== undefined) {
          if (!task.plan.ended) row.append(writable(button('跳过本期', () =>
            apply(list, { action:'todo.skipTask', id:task.id, occurrence })), allowed && !state.draft));
          row.append(writable(button('停止重复', () => {
            if (window.confirm('停止重复并保留当前任务和截止日期？'))
              apply(list, { action:'todo.stopRepeat', id:task.id, occurrence });
          }), allowed && !state.draft));
        }
        row.append(writable(button(task.plan?.ended ? '重复已结束' : occurrence !== undefined ? '完成本期' : task.completed ? '✓ 已完成 · 设为未完成' : '未完成 · 标为完成', () =>
          apply(list, { action:'todo.setCompleted', id:task.id, completed:!task.completed, occurrence })), allowed && !state.draft && !task.plan?.ended),
          ...location.protocol === 'https:' && !task.plan?.ended ? [button('关联 AI 任务', () => {
            const fields = { workspace:detail.workspaceId, dataset:detail.datasetId, owner:id, task:task.id,
              occurrence:occurrence ?? '' };
            location.assign('./agent-hub.html#' + new URLSearchParams(fields));
          })] : [],
          edit('编辑任务', 'todo.editTask', { id:task.id, text:task.text, plan:editablePlan(task.plan) }, [taskText]),
          remove('删除任务', '删除这项任务？', { action:'todo.deleteTask', id:task.id }));
        content.append(row);
      }
      content.append(pageButtons(detail, 20, offset => { state.taskOffset = offset; return refresh(); }));
    } else {
      const { id, title, body } = detail.memo;
      content.append(el('h2', title), el('pre', body || '（正文为空）'),
        edit('编辑备忘', 'memo.edit', { id, title, body }, [memoTitle, memoBody]),
        remove('删除备忘', `删除「${title}」？`, { action:'memo.delete', id }));
    }
    layout.append(sidebar, content); host.append(layout);
  }

  window.addEventListener('beforeunload', event => {
    if (Object.values(models).some(state => state.draft?.changed)) {
      event.preventDefault(); event.returnValue = '';
    }
  });
  return { open, leave, reviewConflicts, hasDraft:() => Object.values(models).some(state => state.draft?.changed) };
}
