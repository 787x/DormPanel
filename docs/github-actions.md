# DormPanel 自动检查

在 Actions → DormPanel CI → Run workflow 选择分支和套件。首次合并到 main 后可手动运行和定时运行。

| 事件 | 检查范围 |
|---|---|
| 发往 main 的 PR | 按相对共同祖先的路径差集选择套件，重命名同时检查新旧路径。再次推送取消旧运行 |
| main 推送 | 比较整次推送前后的文件。纯文档变更只运行分流与汇总，其余变更或无法确认差异时运行全部 CI 检查。Android Release 和 FPK 候选打包仍按标签或手动选项触发 |
| 任意标签、手动 all | 所有 CI 套件及候选产物 |
| 每周一 02:17 UTC | 仅 Trivy 文件系统依赖与敏感信息扫描，高危及以上阻断 |
| 手动 sync | Python 向量、Android 单测及构建、fnOS 测试、Room 回归 |

手动 android 包含两个客户端的 Debug 构建、四个模块的本地单测和 Lint。room、panel、phone 分别选择 API 28 模拟器的数据库恢复与迁移、1280×800 桌面和手机课表用例。fnos 包含 Node 测试、四组浏览器测试与 FPK 校验。ha、bridge、security 可单独运行。

路径映射见 [.github/ci/plan.py](../.github/ci/plan.py)。纯文档 PR 只执行分流与汇总。无法识别的路径保守运行全部套件。建议在分支保护中要求 `gate`，避免要求按路径跳过的单项检查。修改映射时运行 `python -m unittest discover -s .github/ci`。

从运行页 Artifacts 下载报告和候选包。Android Release 未使用正式签名，不能直接覆盖安装日用版本。CI 不发布 Release，不连接日用 NAS 或真机。模拟器只运行脚本列出的测试，发布验收仍需单独核对真机、实际升级与签名。
