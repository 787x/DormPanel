import {
  el,
  toast,
  openSheet,
  closeSheet,
  COURSE_PALETTE,
  courseCardColors,
  isDarkMode,
  fmtMinute,
  parseTimeToMinute,
} from './api.js';

const DOW = ['周一', '周二', '周三', '周四', '周五', '周六', '周日'];

function isoToday() {
  const d = new Date();
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

function addDaysIso(iso, delta) {
  const [y, m, d] = iso.split('-').map(Number);
  const dt = new Date(Date.UTC(y, m - 1, d + delta));
  return dt.toISOString().slice(0, 10);
}

function mondayOf(iso) {
  const [y, m, d] = iso.split('-').map(Number);
  const dt = new Date(Date.UTC(y, m - 1, d));
  const day = dt.getUTCDay() || 7;
  dt.setUTCDate(dt.getUTCDate() - (day - 1));
  return dt.toISOString().slice(0, 10);
}

function dayDiff(a, b) {
  return Math.round((Date.parse(`${b}T00:00:00Z`) - Date.parse(`${a}T00:00:00Z`)) / 86400000);
}

function findActiveProfile(profiles, mondayIso) {
  if (!profiles?.length) return null;
  const sorted = [...profiles].sort((a, b) => (a.week1Monday < b.week1Monday ? 1 : -1));
  return sorted.find((p) => p.week1Monday <= mondayIso) || sorted[0];
}

function activePhasePeriods(profile, targetDate) {
  if (!profile?.phases?.length) return null;
  const phases = [...profile.phases].sort((a, b) => (a.effectiveFrom < b.effectiveFrom ? -1 : 1));
  let chosen = phases[0];
  for (const ph of phases) {
    if (ph.effectiveFrom <= targetDate) chosen = ph;
  }
  return chosen?.periods ?? null;
}

export class ScheduleView {
  constructor(app) {
    this.app = app;
    this.selectedDate = localStorage.getItem('dp_selected_date') || isoToday();
    this.weekMode = localStorage.getItem('dp_week_mode') !== 'day';
    this.periodMode = localStorage.getItem('dp_period_mode') === '1';
    this.weekdaysOnly = localStorage.getItem('dp_weekdays_only') === '1';
    this.zone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'Asia/Shanghai';
    this.weekData = null;
  }

  savePrefs() {
    localStorage.setItem('dp_selected_date', this.selectedDate);
    localStorage.setItem('dp_week_mode', this.weekMode ? 'week' : 'day');
    localStorage.setItem('dp_period_mode', this.periodMode ? '1' : '0');
    localStorage.setItem('dp_weekdays_only', this.weekdaysOnly ? '1' : '0');
  }

  async load() {
    if (!this.app.activeSpaceId) return;
    const params = new URLSearchParams({ date: this.selectedDate, zone: this.zone });
    this.weekData = await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/week?${params}`);
  }

  render(container) {
    container.innerHTML = '';
    const data = this.weekData;
    const mon = data?.monday || mondayOf(this.selectedDate);
    const profiles = data?.profiles || [];
    const profile = findActiveProfile(profiles, mon);
    const teachingWeek = profile ? Math.floor(dayDiff(profile.week1Monday, mon) / 7) + 1 : null;
    const endIso = addDaysIso(mon, (this.weekdaysOnly ? 5 : 7) - 1);

    const topbar = el(
      'div',
      { class: 'topbar' },
      el(
        'div',
        { class: 'topbar-group' },
        el('button', {
          class: 'icon-btn',
          'aria-label': '上一周期',
          onClick: () => {
            this.selectedDate = addDaysIso(this.selectedDate, this.weekMode ? -7 : -1);
            this.savePrefs();
            this.app.refreshCurrentTab();
          },
        }, '‹'),
        el('button', {
          onClick: () => {
            this.selectedDate = isoToday();
            this.savePrefs();
            this.app.refreshCurrentTab();
          },
        }, '今天'),
        el('button', {
          class: 'icon-btn',
          'aria-label': '下一周期',
          onClick: () => {
            this.selectedDate = addDaysIso(this.selectedDate, this.weekMode ? 7 : 1);
            this.savePrefs();
            this.app.refreshCurrentTab();
          },
        }, '›'),
        el(
          'div',
          {},
          el(
            'div',
            { class: 'week-title' },
            teachingWeek && teachingWeek >= 1
              ? `第 ${teachingWeek} 周`
              : `${mon.slice(5)} – ${endIso.slice(5)}`,
          ),
          teachingWeek && teachingWeek >= 1
            ? el('div', { class: 'week-sub' }, `${mon.slice(5)} – ${endIso.slice(5)}`)
            : null,
        ),
      ),
      el(
        'div',
        { class: 'topbar-group' },
        el(
          'div',
          { class: 'seg' },
          el('button', {
            class: this.weekMode ? 'active' : '',
            onClick: () => { this.weekMode = true; this.savePrefs(); this.render(container); },
          }, '周'),
          el('button', {
            class: !this.weekMode ? 'active' : '',
            onClick: () => { this.weekMode = false; this.savePrefs(); this.render(container); },
          }, '日'),
        ),
        this.weekMode
          ? el(
              'div',
              { class: 'seg' },
              el('button', {
                class: this.periodMode ? 'active' : '',
                onClick: () => { this.periodMode = true; this.savePrefs(); this.render(container); },
              }, '节次'),
              el('button', {
                class: !this.periodMode ? 'active' : '',
                onClick: () => { this.periodMode = false; this.savePrefs(); this.render(container); },
              }, '时间'),
            )
          : null,
        this.weekMode
          ? el(
              'div',
              { class: 'seg' },
              el('button', {
                class: this.weekdaysOnly ? 'active' : '',
                onClick: () => { this.weekdaysOnly = true; this.savePrefs(); this.render(container); },
              }, '5天'),
              el('button', {
                class: !this.weekdaysOnly ? 'active' : '',
                onClick: () => { this.weekdaysOnly = false; this.savePrefs(); this.render(container); },
              }, '7天'),
            )
          : null,
        el('button', { class: 'primary', onClick: () => this.openCourseEditor() }, '+ 课程'),
      ),
    );

    const scroll = el('div', { class: 'content-scroll' });
    if (!data) {
      scroll.appendChild(el('div', { class: 'boot-loading' }, '正在加载课表…'));
    } else if (this.weekMode) {
      this.renderWeekGrid(scroll, data, mon, profile);
    } else {
      this.renderDayList(scroll, data);
    }

    container.append(topbar, scroll);
  }

  renderWeekGrid(scroll, data, mon, profile) {
    const dayCount = this.weekdaysOnly ? 5 : 7;
    const today = isoToday();
    const dark = isDarkMode();
    const adjMap = new Map((data.dayAdjustments || []).map((a) => [a.date, a]));
    const occs = (data.occurrences || []).filter((o) => {
      const idx = dayDiff(mon, o.date);
      return idx >= 0 && idx < dayCount;
    });

    const minStart = occs.length ? Math.min(480, ...occs.map((o) => o.startMinute)) : 480;
    const maxEnd = occs.length ? Math.max(1260, ...occs.map((o) => o.endMinute)) : 1260;
    const firstMin = Math.floor(minStart / 60) * 60;
    const lastMin = Math.ceil(maxEnd / 60) * 60;
    const pxPerMin = 0.95;
    const totalHeight = Math.max(540, Math.round((lastMin - firstMin) * pxPerMin) + 28);

    const periods = this.periodMode ? activePhasePeriods(profile, mon) : null;

    // Sticky week header
    const headerRow = el(
      'div',
      { class: 'week-header-row' },
      el('div', { class: 'week-gutter-head' }, periods ? '节次' : '时间'),
    );
    for (let i = 0; i < dayCount; i++) {
      const d = addDaysIso(mon, i);
      const adj = adjMap.get(d);
      const isToday = d === today;
      headerRow.appendChild(
        el(
          'div',
          {
            class: `week-day-head${isToday ? ' today' : ''}`,
            onClick: () => {
              this.selectedDate = d;
              this.weekMode = false;
              this.savePrefs();
              this.app.renderShellContent();
            },
          },
          el('div', { class: 'dow' }, DOW[i]),
          el('div', { class: 'dom' }, d.slice(5)),
          adj
            ? el('span', { class: 'adj-tag' }, adj.mode === 'none' ? '停课' : `补${DOW[(adj.weekday || 1) - 1]}`)
            : null,
        ),
      );
    }

    // Body
    const body = el('div', { class: 'week-body', style: { height: `${totalHeight}px` } });
    const axis = el('div', { class: 'week-axis', style: { height: `${totalHeight}px` } });
    const gridLines = [];

    if (periods && periods.length) {
      for (const p of periods) {
        const sMin = parseTimeToMinute(p.start);
        const top = Math.round((sMin - firstMin) * pxPerMin);
        if (top < 0 || top > totalHeight - 16) continue;
        gridLines.push(top);
        axis.appendChild(
          el(
            'div',
            { class: 'axis-label', style: { top: `${top}px` } },
            el('strong', {}, p.periodNumber),
            el('span', {}, p.start),
          ),
        );
      }
    } else {
      for (let m = firstMin; m <= lastMin; m += 60) {
        const top = Math.round((m - firstMin) * pxPerMin);
        gridLines.push(top);
        axis.appendChild(
          el('div', { class: 'axis-label', style: { top: `${top}px` } }, fmtMinute(m)),
        );
      }
    }
    body.appendChild(axis);

    const now = new Date();
    const nowMin = now.getHours() * 60 + now.getMinutes();

    for (let i = 0; i < dayCount; i++) {
      const d = addDaysIso(mon, i);
      const isToday = d === today;
      const col = el('div', { class: `week-col${isToday ? ' today' : ''}`, style: { height: `${totalHeight}px` } });

      for (const top of gridLines) {
        col.appendChild(el('div', { class: 'grid-line', style: { top: `${top}px` } }));
      }

      const dayOccs = occs.filter((o) => o.date === d);
      for (const item of dayOccs) {
        const top = Math.max(0, Math.round((item.startMinute - firstMin) * pxPerMin));
        const height = Math.max(26, Math.round((item.endMinute - item.startMinute) * pxPerMin) - 2);
        const rgb = item.sharedRgb ?? COURSE_PALETTE[0];
        const colors = courseCardColors(rgb, dark);
        const editedMark = item.thisWeekEdited || item.allWeeksEdited ? '• ' : '';

        const card = el(
          'div',
          {
            class: 'course-card',
            style: {
              top: `${top}px`,
              height: `${height}px`,
              background: colors.bg,
              color: colors.fg,
              borderColor: colors.border,
            },
            onClick: () => this.openCourseDetail(item),
          },
          el('div', { class: 'c-title' }, `${editedMark}${item.title}`),
          item.location ? el('div', { class: 'c-meta' }, item.location) : null,
          height >= 48
            ? el('div', { class: 'c-meta' }, `${fmtMinute(item.startMinute)}–${fmtMinute(item.endMinute)}`)
            : null,
          height >= 64 && item.teacher ? el('div', { class: 'c-meta' }, item.teacher) : null,
        );
        col.appendChild(card);
      }

      if (isToday && nowMin >= firstMin && nowMin <= lastMin) {
        col.appendChild(el('div', { class: 'now-line', style: { top: `${Math.round((nowMin - firstMin) * pxPerMin)}px` } }));
      }
      body.appendChild(col);
    }

    scroll.append(headerRow, body);
  }

  renderDayList(scroll, data) {
    const dayOccs = (data.occurrences || []).filter((o) => o.date === this.selectedDate);
    const wrap = el('div', { class: 'day-list' });
    wrap.appendChild(
      el(
        'div',
        { class: 'muted', style: { marginBottom: '4px' } },
        `${this.selectedDate} · 共 ${dayOccs.length} 节课程`,
      ),
    );
    if (!dayOccs.length) {
      wrap.appendChild(
        el(
          'div',
          { class: 'card', style: { textAlign: 'center', padding: '32px 16px' } },
          el('div', { class: 'muted' }, '今天暂无课程'),
          el('button', {
            class: 'primary',
            style: { marginTop: '12px' },
            onClick: () => this.openCourseEditor(),
          }, '+ 新增课程'),
        ),
      );
    } else {
      for (const item of dayOccs) {
        const rgb = item.sharedRgb ?? COURSE_PALETTE[0];
        const hex = `#${rgb.toString(16).padStart(6, '0')}`;
        wrap.appendChild(
          el(
            'div',
            {
              class: 'day-card',
              style: { borderLeftColor: hex },
              onClick: () => this.openCourseDetail(item),
            },
            el(
              'div',
              {},
              el('h3', {}, item.title),
              el(
                'div',
                { class: 'meta' },
                `${fmtMinute(item.startMinute)}–${fmtMinute(item.endMinute)}${item.periodLabel ? ` · ${item.periodLabel}` : ''}`,
              ),
              el('div', { class: 'meta' }, [item.location, item.teacher].filter(Boolean).join(' · ') || '未填写教室/教师'),
            ),
            el('span', { class: 'muted' }, '详情 ›'),
          ),
        );
      }
    }
    scroll.appendChild(wrap);
  }

  openCourseDetail(item) {
    const colorSeries = item.colorSeriesId ?? item.seriesId;
    const currentRgb = item.sharedRgb ?? COURSE_PALETTE[0];
    const body = el(
      'div',
      {},
      el('div', { class: 'list-stack', style: { marginBottom: '14px' } },
        el('div', { class: 'list-row' }, el('span', { class: 'muted' }, '时间'), el('strong', {}, `${item.date} ${fmtMinute(item.startMinute)}–${fmtMinute(item.endMinute)}`)),
        item.periodLabel ? el('div', { class: 'list-row' }, el('span', { class: 'muted' }, '节次'), el('span', {}, item.periodLabel)) : null,
        el('div', { class: 'list-row' }, el('span', { class: 'muted' }, '地点'), el('span', {}, item.location || '未填写')),
        item.teacher ? el('div', { class: 'list-row' }, el('span', { class: 'muted' }, '教师'), el('span', {}, item.teacher)) : null,
        item.note ? el('div', { class: 'list-row' }, el('span', { class: 'muted' }, '备注'), el('span', {}, item.note)) : null,
      ),
      el('div', { class: 'form-field' },
        el('label', {}, '课程颜色'),
        el(
          'div',
          { class: 'color-grid' },
          ...COURSE_PALETTE.map((rgb) =>
            el('button', {
              class: `color-swatch${rgb === currentRgb ? ' selected' : ''}`,
              style: { background: `#${rgb.toString(16).padStart(6, '0')}` },
              title: `#${rgb.toString(16).padStart(6, '0')}`,
              onClick: async () => {
                try {
                  await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/course-color`, {
                    method: 'POST',
                    body: { sourceId: item.sourceId ?? null, seriesId: colorSeries, rgb },
                  });
                  toast('课程颜色已更新');
                  closeSheet();
                  await this.app.refreshCurrentTab();
                } catch (e) {
                  toast(e.message);
                }
              },
            }),
          ),
          el('button', {
            style: { fontSize: '12px', padding: '4px 10px' },
            onClick: async () => {
              try {
                await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/course-color`, {
                  method: 'POST',
                  body: { sourceId: item.sourceId ?? null, seriesId: colorSeries, rgb: null },
                });
                toast('已恢复自动配色');
                closeSheet();
                await this.app.refreshCurrentTab();
              } catch (e) {
                toast(e.message);
              }
            },
          }, '自动'),
        ),
      ),
    );

    const actions = [
      {
        label: '修改本周',
        onClick: () => this.openOverrideEditor(item, true),
      },
      {
        label: '修改全周',
        cls: 'primary',
        onClick: () => {
          if (item.sourceId === null) this.openCourseEditor(item);
          else this.openOverrideEditor(item, false);
        },
      },
    ];
    if (item.sourceId === null) {
      actions.unshift({
        label: '删除课程',
        cls: 'danger',
        onClick: async (close) => {
          try {
            await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/entries/${encodeURIComponent(item.seriesId)}`, {
              method: 'DELETE',
            });
            toast('课程已删除');
            close();
            await this.app.refreshCurrentTab();
          } catch (e) {
            toast(e.message);
          }
        },
      });
    }

    openSheet({ title: item.title, bodyEl: body, actions });
  }

  openCourseEditor(existing = null) {
    const titleInput = el('input', { value: existing?.title || '', placeholder: '例如：高等数学' });
    const daySelect = el(
      'select',
      {},
      ...DOW.map((label, idx) =>
        el('option', { value: String(idx + 1), selected: (existing?.day || 1) === idx + 1 }, label),
      ),
    );
    const startInput = el('input', { type: 'time', value: fmtMinute(existing?.startMinute ?? 480) });
    const endInput = el('input', { type: 'time', value: fmtMinute(existing?.endMinute ?? 570) });
    const locInput = el('input', { value: existing?.location || '', placeholder: '例如：教一 101' });

    const body = el(
      'div',
      {},
      el('div', { class: 'form-field' }, el('label', {}, '课程名称'), titleInput),
      el('div', { class: 'form-field' }, el('label', {}, '星期'), daySelect),
      el(
        'div',
        { class: 'form-row' },
        el('div', { class: 'form-field' }, el('label', {}, '开始时间'), startInput),
        el('div', { class: 'form-field' }, el('label', {}, '结束时间'), endInput),
      ),
      el('div', { class: 'form-field' }, el('label', {}, '上课地点'), locInput),
    );

    openSheet({
      title: existing ? '编辑课程' : '新增课程',
      bodyEl: body,
      actions: [
        { label: '取消', onClick: (close) => close() },
        {
          label: '保存',
          cls: 'primary',
          onClick: async (close) => {
            try {
              await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/entries`, {
                method: 'POST',
                body: {
                  id: existing?.seriesId || undefined,
                  title: titleInput.value.trim(),
                  day: Number(daySelect.value),
                  startMinute: parseTimeToMinute(startInput.value),
                  endMinute: parseTimeToMinute(endInput.value),
                  location: locInput.value.trim(),
                },
              });
              toast('课表已保存并同步');
              close();
              await this.app.refreshCurrentTab();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }

  openOverrideEditor(item, thisWeekOnly) {
    const titleInput = el('input', { value: item.title || '' });
    const locInput = el('input', { value: item.location || '' });
    const teacherInput = el('input', { value: item.teacher || '' });
    const noteInput = el('input', { value: item.note || '' });
    const startInput = el('input', { type: 'time', value: fmtMinute(item.startMinute) });
    const endInput = el('input', { type: 'time', value: fmtMinute(item.endMinute) });

    const body = el(
      'div',
      {},
      el('div', { class: 'form-field' }, el('label', {}, '课程名称'), titleInput),
      el(
        'div',
        { class: 'form-row' },
        el('div', { class: 'form-field' }, el('label', {}, '开始时间'), startInput),
        el('div', { class: 'form-field' }, el('label', {}, '结束时间'), endInput),
      ),
      el('div', { class: 'form-field' }, el('label', {}, '地点'), locInput),
      el('div', { class: 'form-field' }, el('label', {}, '教师'), teacherInput),
      el('div', { class: 'form-field' }, el('label', {}, '备注'), noteInput),
    );

    openSheet({
      title: thisWeekOnly ? `仅修改本周（${item.anchorDate}）` : '修改全周课程',
      bodyEl: body,
      actions: [
        {
          label: '重置修改',
          cls: 'danger',
          onClick: async (close) => {
            try {
              await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/overrides`, {
                method: 'POST',
                body: {
                  sourceId: item.sourceId ?? null,
                  seriesId: item.seriesId,
                  anchorDate: thisWeekOnly ? item.anchorDate : null,
                  reset: true,
                },
              });
              toast('已恢复原始安排');
              close();
              await this.app.refreshCurrentTab();
            } catch (e) {
              toast(e.message);
            }
          },
        },
        {
          label: '保存修改',
          cls: 'primary',
          onClick: async (close) => {
            try {
              await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/overrides`, {
                method: 'POST',
                body: {
                  sourceId: item.sourceId ?? null,
                  seriesId: item.seriesId,
                  anchorDate: thisWeekOnly ? item.anchorDate : null,
                  title: titleInput.value.trim(),
                  location: locInput.value.trim(),
                  teacher: teacherInput.value.trim(),
                  note: noteInput.value.trim(),
                  timingMode: 'custom',
                  startMinute: parseTimeToMinute(startInput.value),
                  endMinute: parseTimeToMinute(endInput.value),
                },
              });
              toast('修改已保存并同步');
              close();
              await this.app.refreshCurrentTab();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }
}
