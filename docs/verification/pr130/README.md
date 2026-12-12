# X08E 空间导航验证

在 Redmi 小爱触屏音箱 Pro 8 实机上验证。系统为 Android 9（API 28），屏幕为 1280×800，密度为 160 dpi。使用独立包 `com.dormpanel.app.spatial.testbed` 和测试数据。

## 截图

| 场景 | 实机截图 |
| --- | --- |
| 深色英文默认布局设置 | [十字形页面布局](layout-default-dark.png) |
| 浅色中文自定义布局设置 | [天气在左侧，AI 在右侧](layout-custom-light-zh.png) |
| 深色英文主页 | [默认位置](home-default-dark.png) · [左右交换后](home-swapped-dark.png) |
| 浅色中文主页 | [天气与 AI 边缘提示](home-custom-light-zh.png) |
| 从主页横滑打开功能页 | [天气中心左滑返回](weather-return-light-zh.png) · [AI 中心右滑返回](ai-return-light-zh.png) |

## 验证结果

- `assembleDebug`、`assembleX08eTest` 和 `assembleX08eTestAndroidTest` 通过，9 项导航单元测试通过。
- 26 项 Android 专项用例分批在实机通过。覆盖八种横向进入与返回组合、动画方向、配置保存和回退、Activity 重建、通知定位及嵌套返回、编辑模式、黑屏、多指和提醒浮层。
- 回归用例覆盖课表翻周和标题返回、天气图表两端边界及数据点选择、Apps 网格滚动及标题返回、智能家居列表与控件、控制中心滑块及滚动保护。
- 另通过 ADB 输入实机滑动，确认默认主页与智能家居双向切换。点击控制中心的返回 MIUI Home 按钮，确认前台切换至小米 Launcher。
- 顶部 32dp 区域的应用手势屏蔽已验证。本次 ADB 注入未观察到小米原生待机表盘或系统控制中心的展开。在线 AI Bridge 灵动岛和真实 HA 设备联动未覆盖。
