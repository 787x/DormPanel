# iOS 阶段 A 验收记录

[PR #143](https://github.com/787x/DormPanel/pull/143) 基于 #142，沿用现有业务投影、共享格式和同步算法。

## 交互预览

在 Mac 的仓库根目录运行以下命令。使用 Xcode 16 或更高版本、iOS 18 或更高版本模拟器、Node 22 和 XcodeGen。

```sh
cd ios-app
npm ci
node Bridge/build.mjs
xcodegen generate
open DormPanel.xcodeproj
```

选择 DormPanel scheme 和模拟器，打开 App/Main.swift，打开 Editor → Canvas 并点击 Resume，选择浅色或深色的 Live Preview。也可在 Debug 的 Run Arguments 添加 `-DormPanelDemo` 运行相同示例。预览的课表保存在内存，重建后恢复。正式应用内「打开独立示例课表」会新建本机空间，重启后仍保留。

1. 点击周六的实验课，编辑本次安排并返回。翻到下一周确认不受影响。
2. 长按空白时段检查预填时间。缩放后重复操作，检查当前时段线、课块和节次位置。
3. 打开待办或课程编辑器，输入未保存内容，调整窗口宽度。检查标题与日期仍然存在。
4. 在「我的」选择系统原生、固定底栏或分栏，独立更改课表布局，检查周次与今日信息栏的收起顺序。
5. 双窗口验收使用普通 Debug 版本的两个隔离测试空间。两窗口分别选不同空间再同时打开同一课程，先保存一边，检查另一边保留草稿并阻止覆盖。

## 验证范围

- Linux Swift 6.1 运行 `swift test --package-path Core`，9 项通过。TodayTests 涵盖时区、跨午夜、同时上课、课间、停课、结束、轴反算及 375、600、900、1200 pt 前后边界的默认信息栏决策。
- Node 运行 Bridge/build.mjs、test.mjs、rotation.mjs、server-test.mjs。固定 2026-03-02 周和上海时区，核对周五跨日、单次调到周六、下一周恢复、停课及作业关联。配色对照 Android CourseColorAllocation 的空缓存分配规则和共享颜色投影。Android 设备历史本地颜色缓存不随共享目录转移。
- [iOS 构建](https://github.com/787x/DormPanel/actions/workflows/ios.yml) 运行模拟器和未签名设备构建。PR 工作流使用临时模拟器生成 DormPanel-iOS-screenshots。截图仅用于检查启动及布局，交互、VoiceOver、键盘、触控板、分屏、台前调度、实际双窗口和签名设备需另行验收。
- 窗口恢复记录当前空间 ID、日期、标签、日周模式、周表滚动分钟、记录列表位置和设置路由。内存编辑器随窗口独立，进程被终止时未提交草稿不持久化。SQLite 和版本差异处理属于阶段 B。
