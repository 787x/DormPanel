# iOS 阶段 C 验收记录

基于阶段 A（[PR #143](https://github.com/787x/DormPanel/pull/143)）与阶段 B（[PR #144](https://github.com/787x/DormPanel/pull/144)），交付完整的课程管理、多阶段学期与作息、全功能待办／备忘／作业考试、增强文件导入导出、多课表空间管理以及版本化密码加密备份与恢复。所有写入统一经过阶段 B 的 SQLite 事务与乐观版本校验入口，并直接复用 `fnos-app/src/` 与 `sync-server/src/` 规范规则引擎，确保 Android、fnOS 与 iOS 三端语义一致。

## 核心交付

### 1. 课程管理（对齐 PR70 / PR71）
- 在 `Bridge/stage-c.js` 直接复用 `fnos-app/src/course-management.mjs` 与 `Workspace.prototype.courseEditCandidate`，按稳定逻辑课程身份（`shared-course-colors.mjs` `identity`）分组。
- 支持搜索（标题、原始名称、教室、教师、来源、备注）、来源筛选、修改状态筛选（已修改／未修改／含共享时段／含替换规则／自定义颜色）及多维度排序。
- 支持多选**批量操作**（统一公共字段、批量改色或恢复自动、批量安全删除本地课程）与**复制为独立新课程**（生成新 UUID，原课程与来源不受影响）。
- `CourseManagementDetail` 与 `CourseModal` 完整保留三态覆盖语义：**继承原始（`null`）**、**显式清空（`""`）** 与 **自定义覆盖**；提供原始来源只读查看、全周／单周覆盖重置、关联节次与自定义时间切换、勾选后统一修改公共字段、16 色盘 + 系统 `ColorPicker` + 恢复自动颜色（`rgb: null`）。
- `Slots.swift` 升级为原生时间选择器，支持跨午夜时段、关联学期节次、停用开关、时段复制以及 PR70 有限周次替换规则（新增本地时段从空周集合开始，有限替换无限本地课程前必须明确确认「范围外不再上课」）。
- 保存前通过 `coursePreview` 展示受影响投影变化（前 100 项与全范围计数）、保留的单周例外及恢复的原始系列，提交时同时核验 `expectedBusinessHash` 与 `localRevision`。
- 删除本地课程与导入来源前强制执行 `courseDeleteImpact` / `sourceDeleteImpact`，显式列出受影响的共享时段规则（含停用规则）与关联作业／考试；支持按协议解除关联并完整保留作业／考试，阻止隐式级联删除。

### 2. 学期与多阶段作息、日期调整与日历事件
- `TermsManagerView` 支持学期创建、按第一周偏移自动平移多阶段的**复制学期**、修改、设默认学期及带影响预览的删除。
- 支持 IANA 全量可搜索时区选择、多阶段生效日（如冬／夏令时）、原生时间选择器、有序节次列表与**批量节次生成器**（支持上午／下午／晚间快捷模板与大课间间隔）。
- 实时检测节次重叠（`PeriodBatchGenerator.findOverlaps`）并调用 `profilePreview` 预览受影响的关联来源、立即变动的投影课程与匹配改动节次的原始导入实例。
- `AdjustmentsManagerView` 支持停课、补课与说明标签，提供调整前后当日课程预览；新增 `CalendarEventsView` 管理非课程日历事件，并同步展示于日视图及 ICS / PDF 导出。

### 3. 待办（Todo v2 全能力）
- `TodoView` 提供清单新建、重命名、安全删除（显式传递完整 `taskIds` 校验）、**今天／计划／全部／已完成**智能视图、顶部快速新增栏、跨清单移动（`moveTask`）与列表内拖拽排序（`reorderTasks`）。
- 支持高／普通／低优先级、精确截止日期与具体时间（自动附带 UTC 偏移与 IANA 时区）、完整 v2 重复规则（日／周／月／年、1–365 间隔、每周指定星期多选、月末固定、按日期 `until` 或期次 `count` 截止）。
- 完成操作严格按 `occurrence` 校验，支持左滑／菜单**跳过本次（`skipTask`）**、**停止重复（`stopTaskRepeat`）**与下一期次预览。

### 4. 备忘（长文本、草稿保护、冲突副本与 iPad 双栏）
- `MemoView` 支持标题与正文搜索（附匹配片段预览）、长文本编辑（实时显示 256B 标题／32,768B 正文 UTF-8 字节预算）、草稿未保存提示与离开确认、系统 `ShareLink` 分享与删除确认。
- 宽窗口（≥ 700 pt，iPad 横竖屏／自由窗口）自动进入左侧列表 + 右侧编辑器的双栏模式；窄窗口自动回退原生推送／抽屉。
- 自动识别并筛选 `(冲突副本 ...)` / `(离线副本 ...)`，支持与原备忘并排对照、一键追加合并或清理副本；编辑期间若远端发生变更，完整保留用户输入并提供差异摘要与三种选择（另存独立副本／覆盖最新／加载远端）。

### 5. 作业与考试
- `AcademicView` 支持从课程详情一键预关联创建或独立创建，使用规范 `academicCourses` 选择或解除课程关联（对含 `\0` 的 ICS 序列给出清晰提示避免编码拒绝）。
- 支持精确到期日期与时间、独立**考试地点／考场**输入（通过 `ExamNoteCodec` 按 `地点：xxx` 首行约定兼容存储于 `note`，不破坏 DPV3/4 跨端格式并保留 `null` 与 `""` 语义）、实时倒计时、逾期高亮分区、按课程与类型筛选。
- 作业支持勾选完成，考试按时间展示；删除关联课程或替换来源时可按协议解绑并完整保留作业／考试。

### 6. 文件交换、导出、课表空间与加密备份恢复
- **文件导入**：支持文件 App 与系统打开／分享（`.ics`、湖北大学 `.csv` / `.xls`、`.dpbk`、`.dormpanel`）；导入前通过 `importPreview` 检查 SHA-256 重复来源、展示新增／替换系列差异、可能失效的覆盖、受影响的共享时段与关联学业事项，失败整体回滚不影响原库。
- **ICS 导出**：遵循 `docs/ics-export.md` 的预览快照锁定机制（支持 1–366 天、本周／本月／当前学期快捷按钮、IANA 时区、包含日历事件开关；修改任意选项立即失效旧预览；固定导出名 `DormPanel-开始-结束.ics`），并明确区分 ICS 交换与完整备份。
- **自定义 PNG / 多页 PDF 导出**：`VisualExportSheet` + `ScheduleExportRenderer` 支持浅色／深色／黑白打印主题、A4 竖横／长图画幅、5/7 天、字号缩放、字段开关、跨午夜分段 `[续]`/`(跨日)` 标识、多周自动分页、长文本自动换行与周日历事件页脚。
- **课表空间管理**：`SQLiteStore` 无损升级至 schema v2，每空间独立保存显示偏好（`displayPrefs`）、学期与连接；支持新建、重命名、复制（生成全新独立本机副本，不克隆 writer／凭据／待发布候选）、默认启动空间、最近使用排序与带未同步／待确认／冲突影响清单的删除（绝不删除远端共享目录，仅清理本机数据库与孤立钥匙串项）。
- **版本化加密备份与恢复**：在 `DormCore` 新增 `BackupArchive`（格式 `DPBK-IOS-2`，零第三方依赖，采用系统 `CommonCrypto` PBKDF2-HMAC-SHA256 210,000 次迭代 + `CryptoKit` AES-256-GCM AAD 认证加密 + 逐空间 SHA-256 校验，并向下兼容旧版 v1 `.dormpanel`）。支持单空间与多空间选择、密码错误或文件损坏安全拒绝且不影响原库、预览校验后恢复到全新独立本机空间，严格禁止克隆 writer、设备令牌、服务器凭据或待发布候选。

## 验证记录

### Linux 本地验证（已完成）
- `node Bridge/build.mjs`：通过。
- `node Bridge/test.mjs`：基础领域逻辑、DPV3/3 + DPV3/4、Kotlin/Node 固定向量、多时段、作业与备忘全部通过。
- `node Bridge/stage-c-test.mjs`：多阶段作息与重叠校验、跨时区投影、湖北大学 CSV 导入与重复检测、覆盖继承 `null` 与显式清空 `""` 区分、逻辑课程分组／筛选／批量／复制、安全删除依赖阻断与作业解绑保留、Todo v2 清单／移动／排序／重复／跳过／停止与期次校验、备忘长文本冲突副本、日历事件／调休预览／ICS 预览／多周范围投影与替换失败整体回滚全部通过。
- `node Bridge/rotation.mjs`、`node Bridge/v3-scale-test.mjs`（1024 次提交跨 7 分代）、`node Bridge/server-test.mjs`（真实 `sync-server` 端到端回归）：全部通过。

### macOS GitHub Actions 验证（随 PR 触发）
- `swift test --package-path Core`：覆盖新增 `StageCTests`（加密／明文多空间备份、密码错误与篡改拒绝、旧版 v1 兼容、凭据／writer 剥离、工作区生命周期与空安装恢复演练、`ExamNoteCodec`、重复摘要、批生成节次与重叠检测、跨天导出分页）及全部既有阶段 A/B 测试。
- XcodeGen 生成工程、`xcodebuild` 模拟器 Debug 构建、设备 Release 构建与未签名 IPA 打包、临时 iPhone / iPad 模拟器截图冒烟。

### 尚需签名真机验收项
- 从系统文件 App / 微信 / AirDrop 分享面板直接唤起 DormPanel 导入 `.ics` / `.csv` / `.xls` / `.dpbk` 文件的真实系统交互。
- 实机上大课表多周 PDF 导出、系统分享打印及 iPad 外接键盘／台前调度下的备忘双栏长文本编辑体验。
