import { el, toast, openSheet } from './api.js';

export class ProductivityView {
  constructor(app) {
    this.app = app;
    this.data = null;
    this.activeListId = null;
  }

  async load() {
    if (!this.app.activeSpaceId) return;
    const res = await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/productivity`);
    this.data = res.productivity;
    const lists = this.data?.lists || [];
    if (!this.activeListId || !lists.some((l) => l.id === this.activeListId)) {
      this.activeListId = lists[0]?.id || null;
    }
  }

  async sendEdit(edit, successMsg) {
    const res = await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/productivity/edit`, {
      method: 'POST',
      body: edit,
    });
    this.data = res.productivity;
    if (successMsg) toast(successMsg);
    this.app.renderShellContent();
  }

  renderTodo(container) {
    container.innerHTML = '';
    const lists = this.data?.lists || [];
    const tasks = this.data?.tasks || [];
    const currentTasks = tasks.filter((t) => t.listId === this.activeListId);

    const topbar = el(
      'div',
      { class: 'topbar' },
      el('div', { class: 'week-title' }, 'Todo 清单'),
      el(
        'div',
        { class: 'topbar-group' },
        el('button', { onClick: () => this.openNewList() }, '+ 新建清单'),
        el('button', {
          class: 'primary',
          disabled: !this.activeListId,
          onClick: () => this.openTaskEditor(),
        }, '+ 任务'),
      ),
    );

    const scroll = el('div', { class: 'content-scroll' });
    const wrap = el('div', { class: 'page-wrap' });

    if (!lists.length) {
      wrap.appendChild(
        el(
          'div',
          { class: 'card', style: { textAlign: 'center', padding: '32px 16px' } },
          el('div', { class: 'muted' }, '还没有 Todo 清单'),
          el('button', { class: 'primary', style: { marginTop: '12px' }, onClick: () => this.openNewList() }, '创建第一个清单'),
        ),
      );
    } else {
      const bar = el(
        'div',
        { class: 'pill-bar' },
        ...lists.map((l) =>
          el('button', {
            class: `pill${l.id === this.activeListId ? ' active' : ''}`,
            onClick: () => {
              this.activeListId = l.id;
              this.renderTodo(container);
            },
          }, l.name),
        ),
      );
      wrap.appendChild(bar);

      const quickInput = el('input', { placeholder: '快速添加任务，按回车提交…' });
      const quickAdd = async () => {
        const text = quickInput.value.trim();
        if (!text || !this.activeListId) return;
        try {
          await this.sendEdit(
            {
              action: 'create',
              value: {
                typeId: 'todo.task',
                listId: this.activeListId,
                position: currentTasks.length,
                completed: false,
                text,
              },
            },
            '任务已添加',
          );
        } catch (e) {
          toast(e.message);
        }
      };
      quickInput.addEventListener('keydown', (e) => {
        if (e.key === 'Enter') quickAdd();
      });

      wrap.appendChild(
        el(
          'div',
          { class: 'card' },
          el(
            'div',
            { style: { display: 'flex', gap: '8px', marginBottom: '12px' } },
            quickInput,
            el('button', { class: 'primary', style: { flexShrink: 0 }, onClick: quickAdd }, '添加'),
          ),
          el(
            'div',
            { class: 'list-stack' },
            ...(currentTasks.length
              ? currentTasks.map((t) =>
                  el(
                    'div',
                    { class: 'list-row' },
                    el('input', {
                      type: 'checkbox',
                      checked: t.completed,
                      style: { width: '18px', height: '18px', flexShrink: 0 },
                      onChange: async () => {
                        try {
                          await this.sendEdit({
                            action: 'setTaskCompleted',
                            id: t.id,
                            completed: !t.completed,
                            ...(t.plan?.repeat && t.plan.repeat !== 'NONE' ? { occurrence: t.plan.occurrence } : {}),
                          });
                        } catch (e) {
                          toast(e.message);
                        }
                      },
                    }),
                    el(
                      'div',
                      { class: 'row-main', onClick: () => this.openTaskEditor(t) },
                      el('div', { class: `row-title${t.completed ? ' done' : ''}` }, t.text),
                      t.plan?.anchor?.date
                        ? el('div', { class: 'row-sub' }, `截止 ${t.plan.anchor.date}${t.plan.priority !== 'NORMAL' ? ` · ${t.plan.priority}` : ''}`)
                        : null,
                    ),
                    el('button', {
                      class: 'ghost danger',
                      onClick: async () => {
                        try {
                          await this.sendEdit({ action: 'deleteTask', id: t.id }, '任务已删除');
                        } catch (e) {
                          toast(e.message);
                        }
                      },
                    }, '删除'),
                  ),
                )
              : [el('div', { class: 'muted', style: { textAlign: 'center', padding: '16px' } }, '该清单下暂无任务')]),
          ),
        ),
      );
    }

    scroll.appendChild(wrap);
    container.append(topbar, scroll);
  }

  openNewList() {
    const input = el('input', { placeholder: '例如：学习计划 / 宿舍事务' });
    openSheet({
      title: '新建 Todo 清单',
      bodyEl: el('div', { class: 'form-field' }, el('label', {}, '清单名称'), input),
      actions: [
        { label: '取消', onClick: (c) => c() },
        {
          label: '创建',
          cls: 'primary',
          onClick: async (close) => {
            try {
              const name = input.value.trim();
              if (!name) return toast('请输入清单名称');
              await this.sendEdit({ action: 'create', value: { typeId: 'todo.list', name } }, '清单已创建');
              close();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }

  openTaskEditor(existing = null) {
    const textInput = el('input', { value: existing?.text || '', placeholder: '任务内容' });
    const dateInput = el('input', { type: 'date', value: existing?.plan?.anchor?.date || '' });
    const prioSelect = el(
      'select',
      {},
      ...[['NORMAL', '普通'], ['HIGH', '高优先级'], ['LOW', '低优先级']].map(([v, label]) =>
        el('option', { value: v, selected: (existing?.plan?.priority || 'NORMAL') === v }, label),
      ),
    );
    const body = el(
      'div',
      {},
      el('div', { class: 'form-field' }, el('label', {}, '任务内容'), textInput),
      el(
        'div',
        { class: 'form-row' },
        el('div', { class: 'form-field' }, el('label', {}, '截止日期（可选）'), dateInput),
        el('div', { class: 'form-field' }, el('label', {}, '优先级'), prioSelect),
      ),
    );
    openSheet({
      title: existing ? '编辑任务' : '新增任务',
      bodyEl: body,
      actions: [
        { label: '取消', onClick: (c) => c() },
        {
          label: '保存',
          cls: 'primary',
          onClick: async (close) => {
            try {
              const text = textInput.value.trim();
              if (!text) return toast('请输入任务内容');
              const plan = {
                anchor: dateInput.value ? { date: dateInput.value, time: null, offset: null } : null,
                priority: prioSelect.value,
                repeat: 'NONE',
                occurrence: 0,
              };
              if (existing) {
                await this.sendEdit({ action: 'editTask', id: existing.id, text, plan }, '任务已更新');
              } else {
                const count = (this.data?.tasks || []).filter((t) => t.listId === this.activeListId).length;
                await this.sendEdit(
                  {
                    action: 'create',
                    value: { typeId: 'todo.task', listId: this.activeListId, position: count, completed: false, text },
                    plan,
                  },
                  '任务已添加',
                );
              }
              close();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }

  renderMemos(container) {
    container.innerHTML = '';
    const memos = this.data?.memos || [];
    const topbar = el(
      'div',
      { class: 'topbar' },
      el('div', { class: 'week-title' }, '备忘录'),
      el('button', { class: 'primary', onClick: () => this.openMemoEditor() }, '+ 新建备忘'),
    );
    const scroll = el('div', { class: 'content-scroll' });
    const wrap = el('div', { class: 'page-wrap' });

    if (!memos.length) {
      wrap.appendChild(
        el(
          'div',
          { class: 'card', style: { textAlign: 'center', padding: '32px 16px' } },
          el('div', { class: 'muted' }, '暂无备忘录'),
        ),
      );
    } else {
      for (const m of memos) {
        const isCopy = m.title.includes('冲突副本');
        wrap.appendChild(
          el(
            'div',
            { class: 'card', style: { cursor: 'pointer' }, onClick: () => this.openMemoEditor(m) },
            el(
              'div',
              { style: { display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '8px', marginBottom: '6px' } },
              el('h3', { style: { margin: 0 } }, m.title),
              isCopy ? el('span', { class: 'adj-tag' }, '自动保留副本') : null,
            ),
            el('div', { class: 'muted', style: { whiteSpace: 'pre-wrap', maxHeight: '110px', overflow: 'hidden' } }, m.body || '（空正文）'),
          ),
        );
      }
    }
    scroll.appendChild(wrap);
    container.append(topbar, scroll);
  }

  openMemoEditor(existing = null) {
    const titleInput = el('input', { value: existing?.title || '', placeholder: '备忘标题' });
    const bodyInput = el('textarea', { rows: 8, value: existing?.body || '', placeholder: '记录内容…' });
    const body = el(
      'div',
      {},
      el('div', { class: 'form-field' }, el('label', {}, '标题'), titleInput),
      el('div', { class: 'form-field' }, el('label', {}, '正文'), bodyInput),
    );
    const actions = [{ label: '取消', onClick: (c) => c() }];
    if (existing) {
      actions.unshift({
        label: '删除',
        cls: 'danger',
        onClick: async (close) => {
          try {
            await this.sendEdit({ action: 'deleteMemo', id: existing.id }, '备忘已删除');
            close();
          } catch (e) {
            toast(e.message);
          }
        },
      });
    }
    actions.push({
      label: '保存',
      cls: 'primary',
      onClick: async (close) => {
        try {
          const title = titleInput.value.trim();
          if (!title) return toast('标题不能为空');
          if (existing) {
            if (title !== existing.title) await this.sendEdit({ action: 'renameMemo', id: existing.id, title });
            await this.sendEdit({ action: 'editMemo', id: existing.id, body: bodyInput.value }, '备忘已保存');
          } else {
            await this.sendEdit({ action: 'create', value: { typeId: 'memo.text', title, body: bodyInput.value } }, '备忘已创建');
          }
          close();
        } catch (e) {
          toast(e.message);
        }
      },
    });
    openSheet({ title: existing ? '编辑备忘录' : '新建备忘录', bodyEl: body, actions });
  }

  renderAcademic(container) {
    container.innerHTML = '';
    const items = this.data?.academics || [];
    const topbar = el(
      'div',
      { class: 'topbar' },
      el('div', { class: 'week-title' }, '作业 / 考试'),
      el('button', { class: 'primary', onClick: () => this.openAcademicEditor() }, '+ 新增事项'),
    );
    const scroll = el('div', { class: 'content-scroll' });
    const wrap = el('div', { class: 'page-wrap' });

    if (!items.length) {
      wrap.appendChild(
        el(
          'div',
          { class: 'card', style: { textAlign: 'center', padding: '32px 16px' } },
          el('div', { class: 'muted' }, '暂无作业或考试安排'),
        ),
      );
    } else {
      const list = el('div', { class: 'card' }, el('div', { class: 'list-stack' },
        ...items.map((it) =>
          el(
            'div',
            { class: 'list-row' },
            it.kind === 'HOMEWORK'
              ? el('input', {
                  type: 'checkbox',
                  checked: it.completed,
                  style: { width: '18px', height: '18px', flexShrink: 0 },
                  onChange: async () => {
                    try {
                      await this.sendEdit({
                        action: 'editAcademic',
                        id: it.id,
                        kind: it.kind,
                        completed: !it.completed,
                        title: it.title,
                        note: it.note,
                        due: it.due,
                        course: it.course,
                      });
                    } catch (e) {
                      toast(e.message);
                    }
                  },
                })
              : el('span', { class: 'adj-tag' }, '考试'),
            el(
              'div',
              { class: 'row-main' },
              el('div', { class: `row-title${it.completed ? ' done' : ''}` }, it.title),
              el('div', { class: 'row-sub' }, `${it.kind === 'EXAM' ? '考试' : '作业'} · ${it.due?.date || ''}${it.note ? ` · ${it.note}` : ''}`),
            ),
            el('button', {
              class: 'ghost danger',
              onClick: async () => {
                try {
                  await this.sendEdit({ action: 'deleteAcademic', id: it.id }, '事项已删除');
                } catch (e) {
                  toast(e.message);
                }
              },
            }, '删除'),
          ),
        ),
      ));
      wrap.appendChild(list);
    }
    scroll.appendChild(wrap);
    container.append(topbar, scroll);
  }

  openAcademicEditor() {
    const kindSelect = el('select', {}, el('option', { value: 'HOMEWORK' }, '作业'), el('option', { value: 'EXAM' }, '考试'));
    const titleInput = el('input', { placeholder: '例如：数电期末考试 / 高数第三章习题' });
    const dateInput = el('input', { type: 'date', value: new Date().toISOString().slice(0, 10) });
    const noteInput = el('input', { placeholder: '备注（可选）' });
    const body = el(
      'div',
      {},
      el(
        'div',
        { class: 'form-row' },
        el('div', { class: 'form-field' }, el('label', {}, '类型'), kindSelect),
        el('div', { class: 'form-field' }, el('label', {}, '日期'), dateInput),
      ),
      el('div', { class: 'form-field' }, el('label', {}, '标题'), titleInput),
      el('div', { class: 'form-field' }, el('label', {}, '备注'), noteInput),
    );
    openSheet({
      title: '新增作业 / 考试',
      bodyEl: body,
      actions: [
        { label: '取消', onClick: (c) => c() },
        {
          label: '保存',
          cls: 'primary',
          onClick: async (close) => {
            try {
              const title = titleInput.value.trim();
              if (!title || !dateInput.value) return toast('请填写标题和日期');
              await this.sendEdit(
                {
                  action: 'create',
                  value: {
                    typeId: 'academic.item',
                    kind: kindSelect.value,
                    completed: false,
                    title,
                    note: noteInput.value.trim() || null,
                    due: { date: dateInput.value, time: null, offset: null },
                    course: null,
                  },
                },
                '事项已添加',
              );
              close();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }
}
