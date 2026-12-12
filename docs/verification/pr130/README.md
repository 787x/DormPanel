# X08E 空间导航验证

在 Redmi 小爱触屏音箱 Pro 8 实机上验证。系统为 Android 9（API 28），屏幕为 1280×800，密度为 160 dpi。使用独立包 `com.dormpanel.app.spatial.testbed` 和测试数据。

## 初版截图

| 场景 | 实机截图 |
| --- | --- |
| 深色英文默认布局设置 | [十字形页面布局](layout-default-dark.png) |
| 浅色中文自定义布局设置 | [天气在左侧，AI 在右侧](layout-custom-light-zh.png) |
| 深色英文主页 | [默认位置](home-default-dark.png) · [左右交换后](home-swapped-dark.png) |
| 浅色中文主页 | [天气与 AI 边缘提示](home-custom-light-zh.png) |
| 从主页横滑打开功能页 | [天气中心左滑返回](weather-return-light-zh.png) · [AI 中心右滑返回](ai-return-light-zh.png) |

## 初版验证结果

- `assembleDebug`、`assembleX08eTest` 和 `assembleX08eTestAndroidTest` 通过，9 项导航单元测试通过。
- 26 项 Android 专项用例分批在实机通过。覆盖八种横向进入与返回组合、动画方向、配置保存和回退、Activity 重建、通知定位及嵌套返回、编辑模式、黑屏、多指和提醒浮层。
- 回归用例覆盖课表翻周和标题返回、Apps 网格滚动及标题返回、智能家居列表与控件、控制中心滑块及滚动保护。初版天气图表由测试直接装载 View，正式导航上下文的验证见下方复审结果。
- 另通过 ADB 输入实机滑动，确认默认主页与智能家居双向切换。点击控制中心的返回 MIUI Home 按钮，确认前台切换至小米 Launcher。
- 顶部 32dp 区域的应用手势屏蔽已验证。本次 ADB 注入未观察到小米原生待机表盘或系统控制中心的展开。在线 AI Bridge 灵动岛和真实 HA 设备联动未覆盖。

## 复审修复验证

- `assembleDebug`、`assembleX08eTest` 和 `assembleX08eTestAndroidTest` 构建通过。以下回归使用同一台 Android 9 X08E 实机，按受影响范围分批运行。
- `AgentCenterBridgeTest.formalActivityUsesTwoTlsBridgesAndPreservesAckSemantics` 完整通过。两台隔离的 TLS Demo Bridge 通过 USB 转发接入，覆盖了七个页面的 AI 浮层呈现、灵动岛展开与收起、黑屏、弹窗、桌面编辑，以及后续 AI 卡片和统计断言。
- `CourseCardReviewAndroidTest.dashboardEdgesColumnsClicksAndDateNavigation` 通过。保留了正式导航状态与实际页面的一致性检查，覆盖课程列表边界、点击、日期定位和返回。
- `WeatherCenterAndroidTest` 的三个相关用例通过。新增用例从主页真实横滑进入左右两侧的天气中心，验证图表左右滚动、两端边界、数据点选择，以及同一方向在标题区可以真实返回主页。原天气业务夹具改为从控制中心进入，保留原有天气业务断言和返回来源验证。
- 页面布局的两个主题用例、天气与 AI 嵌套返回、主页天气卡片的地点和来源恢复、控制中心滑块与滚动保护、顶部 32dp 的应用手势屏蔽均通过。设置卡片和选择器打开期间，背景控制中心顶部保持完整。选择器关闭后恢复外层设置卡片的沉浸状态，设置卡片关闭后控制中心保持全屏。
- 本轮覆盖了隔离的在线 TLS Demo Bridge。生产 AI Bridge、真实 Provider 和 HA 设备联动未覆盖，小米原生待机表盘和系统控制中心的展开未确认。

| 复审场景 | 实机截图 |
| --- | --- |
| 深色英文 | [页面布局](layout-immersive-dark.png) · [左侧选择器](chooser-immersive-dark.png) · [关闭后的控制中心](layout-closed-dark.png) |
| 浅色中文 | [页面布局](layout-immersive-light-zh.png) · [右侧选择器](chooser-immersive-light-zh.png) |
