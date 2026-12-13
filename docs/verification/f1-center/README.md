# X08E F1 中心验收记录

验收在 2026 年 12 月 12 日进行。运行环境包括 1280×800、Android 9 / API 28 的 X08E 真机和同分辨率的 Android 9 模拟器。使用独立的 `.f1center` 测试应用与其 instrumentation 包。

## 构建与测试

- `:app:assembleDebug`、`:app:assembleX08eTest` 和 `:app:assembleX08eTestAndroidTest`。
- 52 项 JVM 用例覆盖 F1 协议、分页失败与旧缓存保护、赛程、日历身份、提醒、页面路由、桌面卡片注册与布局备份。
- 真机通过 8 项 Android 用例，包含 40 个卡片尺寸配置检查。模拟器通过 11 项集成用例，另有扫码门户确认、非敏感配置备份及设备诊断检查。截图场景使用可重复的内置赛事测试数据。
- 真机短时检查中，暂停 F1 卡片消费者后 90 秒内发起的 F1 Fake API 查询数保持为 24，进程 PSS 从 73,797 KiB 变为 73,953 KiB。该样本覆盖消费者暂停与请求释放，实机多日常驻和真实赛事周末连续运行未测。
- 测试记录位于 [results](results/)。

## 上游真实请求

Android 传输层直接请求公开 Jolpica Ergast API，验证 2024 赛程关联、1950 年正赛成绩，以及 2024 年排位、冲刺、车手榜、车队榜、进站和逐圈数据。巴林站逐圈完整拼接 1,129 条 Timing 记录，进站 43 条。全量冒烟随后收到 HTTP 429 并结束。等待退避窗口后，独立目录检查通过，覆盖赛季、车手、车队、赛道、完赛状态和蒙扎历史举办记录。

2027 Jolpica 赛程当次返回空结果，独立检查继续使用 CalendarF1 的真实 ICS，接收 24 个已发布 UTC 开始时间的正赛。来自 CalendarF1 的季前测试和推广事件通过明确规则排除，赛程仍核验公布的分站总数和轮次唯一性。用 ICS 明确标注的 UTC 开始时间显示正赛，日期型周末只显示已公布的日期。备用来源保留本地赛事身份，Jolpica 轮次及赛道 ID 继续留空。

## X08E 真机截图

| 页面 | 真机截图 |
| --- | --- |
| 总览与赛历 | [深色总览](x08e/01-overview-dark.png) · [全年赛历](x08e/02-schedule.png) |
| 比赛成绩 | [正赛](x08e/03-race.png) · [排位赛](x08e/04-qualifying.png) |
| 赛事分析 | [逐圈排名](x08e/05-lap-positions.png) · [圈速比较](x08e/06-lap-times.png) · [进站分析](x08e/07-pit-stops.png) |
| 榜单与档案 | [积分榜](x08e/08-standings.png) · [车手档案](x08e/09-driver.png) · [历史](x08e/10-history.png) |
| 主题与离线 | [浅色总览](x08e/11-overview-light.png) · [离线缓存](x08e/12-offline.png) |
| 桌面 | [概览、倒计时、周末、车手榜与入口](x08e/13-dashboard-overview.png) · [车队榜、成绩和关注卡片](x08e/14-dashboard-following.png) |

截图是实际 Android 界面的真机截屏，比赛成绩、时间、积分和图表序列均来自测试数据。真实 API 结果以冒烟日志为准。
