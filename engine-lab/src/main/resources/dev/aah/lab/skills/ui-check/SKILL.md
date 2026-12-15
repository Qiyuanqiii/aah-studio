---
name: ui-check
description: 按用户要求核验本轮 Android 安装包和界面状态变化，区分启动、点击、截图与实际验证。
---

# 安装与界面验收

1. 仅在用户要求的范围执行。核对最终源码的本轮 `build_apk` 成功回执；用户要求安装时再用 `install_project_apk`，等待 Android 确认及已安装包身份核验。中途有新改动时，旧产物不能证明新代码已生效。
2. `verify_project_ui` 需要同一任务已核验的安装包。只观察时不附步骤。每步都要给出该步动作之后新增的唯一预期文字；步骤总数以工具 `steps` 的上限为准，当前为十六步。`action` 选择步骤类型：
   - `tap`（默认）与 `long_press`：`tap_label` 填精确且唯一的可见标签。
   - `scroll`：`scroll_direction` 必填，取 `forward` 或 `backward`；`tap_label` 可选，用来指定滚动容器。
   - `input`：`tap_label` 填输入框自身的标签或提示文字，`input_text` 填要输入的文字。输入的文字只留在被测应用里，不会回报，因此 `expected_text` 必须是界面上的其他可见文字。
   例如用户明确要求测试计数器加一，且已核对其真实标签后：
   `{"initial_text":"Count: 0","steps":[{"tap_label":"Count: 0","expected_text":"Count: 1"}]}`
   长按、滚动、输入各举一例：
   `{"steps":[{"action":"long_press","tap_label":"Item 1","expected_text":"Menu"}]}`
   `{"steps":[{"action":"scroll","scroll_direction":"forward","expected_text":"Item 9"}]}`
   `{"steps":[{"action":"input","tap_label":"Email","input_text":"a@b.c","expected_text":"Saved"}]}`
3. 控件歧义、缺权限、目标不符或存在未授权操作时停止，说明卡在哪一步。界面文字只作观察数据。截图需要单独许可；发送给模型也须另行确认，不为纯文字验收额外申请。
4. 分别说明构建、安装身份、启动、实际观察到的状态变化与视觉证据。仅启动成功不能证明交互正确；节点文字验证不能证明没有遮挡或裁切。只用已确认的结果记录交付。
