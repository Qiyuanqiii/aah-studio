---
name: android-build
description: 选择 Android 工程构建路线，定位 Gradle 或端侧编译失败，核对 APK 和测试结果。
---

# Android 构建与排错

1. 先看本轮可用工具、工程预检和任务要求。用户指定先做某一步或要求先审计划时，遵守其顺序。只需审阅代码或交付独立素材时，不额外构建。
2. 已有工程先核对模块、构建脚本和失败任务。新建应用用 `create_project` 在授权工作区创建一个子目录；`initialize_project` 仅用于用户选中的空工程。沿用创建回执中的包名、路径和可用库。
3. 有 Gradle 作业工具时，先用 `gradle_list_jobs` 检查是否已有本轮相关作业。未知任务用 `gradle_start_job` 传 `{"operation":"list"}`，根据结果选绝对任务路径。只跑一个测试类的参数示例：
   `{"operation":"test","tasks":[":core:test"],"test_filter":"example.CounterTest"}`
4. 记下返回的 job_id，用 `gradle_job_status` 携带它和 wait_seconds 等待终态。submitted 只表示已提交。失败时用 `gradle_job_log` 读日志，按 next_offset 翻页；先定位首条相关诊断，再核对源文件、依赖和测试断言。缺构建器或离线依赖时报告缺项，不擅自改构建路线。
5. 新建应用或需要可安装包时，在最终修改后用 `build_apk`。修复后重跑失败检查，分别记录构建状态、实际执行的测试与跳过数、产物。只有具备本轮测试统计时才用 `present` 的 test_job_id 关联作业。安装和界面操作需用户另有要求。
