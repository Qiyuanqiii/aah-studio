# 工程工具：精读、定位与验证

在「打开工程」选择已有 Android 工程后，可以让助手**先定位，再读一小段，最后只替换唯一的原文**。例如：“找到首页标题的定义，只读附近 5 行，告诉我准备改哪里。”工具仍使用已授权的目录、原有读写范围和审批档位。下列参数适用于内置工具和工作流调用。

## 定位与续读

在 `project_workflow` 中使用 `list_files`、`list_project_files` 或 `search_project` 时，每一页保留完整的路径或命中行，以及可直接使用的 `after` 续页位置；较长的 Unicode 路径可能需要更多页。目录续读从最后返回的文件之后开始，搜索按回执中的游标继续；保留原查询条件。直接调用的分页和已有权限不变。

| 工具 | 行为 |
| --- | --- |
| `search_project` | 保留 `路径:行号 预览` 格式。当命中位置超过第 80 列时，附上 `[first_column=…]`，可直接读取长行中命中的位置。普通文本和正则搜索均适用。 |
| `read_project_lines` | 在原有的 `path`、`first_line`、可选 `first_column` 之外，可指定 `max_lines`（1–100）与 `max_chars`（1–10000）。省略时仍按 100 行、10000 个 UTF-16 码元读取，任一条件先达到就分页。通过 `project_workflow` 调用 `read_file` 或 `read_project_lines` 时，中文或转义符较多的页面可能更短，以便正文和下一页行列坐标完整放入回执；直接调用不变。 |
| `replace_in_file` | 只执行一次精确且唯一的替换。原文缺失时提示检查空白和换行；多处匹配时给出前两处行列，便于加入相邻文本再提交。两种情况都不写入文件。 |

行列从 1 开始。列与字符预算按 UTF-16 计算，行号和续读提示不计入内容长度。为保留完整的 CRLF 或代理对，页尾最多可多读一个码元。续读使用返回的 `first_line` 和 `first_column`，不要根据预览长度猜下一页位置。若工作流显示 `truncated`，请缩小 `max_chars` 重读；字符预算与工作流 JSON 的字节上限不同。

例如，长行第 4095 列开始是 `needle; needle`，要看第一个词：

```json
{"path":"app/src/main/assets/note.txt","first_line":2,"first_column":4095,"max_lines":1,"max_chars":6}
```

```text
2:4095 needle
[Continues. Use first_line=2 and first_column=4101]
```

若需仅修改第一个词，先确认 `needle;` 在文件内唯一，再用它作 `old_text`，并在 `new_text` 中保留分号。行号、列号与续读提示均不属于文件原文。

## 发生部分写入时

`apply_project_patch` 的 `partial` 仍为失败回执。根据 `changed`、`failure.path`、`failure.may_have_changed` 和 `remaining` 回读实际文件，只重试未完成的改动。可通过「变更审阅」核对或撤销已记录的改动。仅预检冲突时没有写入，无需撤销。

写入成功或补丁部分写入后，先前的本轮交付、APK、安装、界面与测试回执不再用作当前源码的验证依据。老作业仍可在「Gradle 作业」中查看日志；要把测试结果列入当前交付，请在最后一次编辑后重新提交作业。

同一任务中，如果工程内容确实发生了变化，且构建器确认此前提交的作业已经成功或失败，可以按原参数再次提交，审批流程不变。未改变内容的写入、仅报告“可能变化”的失败和未核对的提交不会解除重复保护。旧作业仍在运行、等待确认、已取消、已中断或查不到状态时，请先核对「Gradle 作业」，不要重复提交。

## APK 和测试是两项结果

构建器从 Gradle 的 `TEST-*.xml`（每个文件一个 `testsuite`）汇总测试总数、失败数、错误数和跳过数。如果报告不完整、计数缺失或相互矛盾，将保留构建诊断，不给出通过凭据。

只有统计完整、至少执行一项且失败和错误均为零时，才能满足任务的测试要求。Gradle 作业成功但全部跳过，或构建日志中仅出现类似 JUnit 的文本，都不满足该要求。旧版构建器仍可返回 APK 和诊断；需要测试确认时，请同时更新同签名的 Gradle 构建器或运行可返回测试统计的 Gradle 作业。

单元回归：`ProjectTextToolsTest`、`ProjectRepositoryContextTest`、`StudioDevelopmentTest`、`StudioGradleResubmissionTest`、`JUnitSummaryTest`。设备回归：先在测试设备选择可写工作区，再运行 `dev.aah.ProjectTextToolsDeviceTest`。测试使用临时子工程，结束后由测试夹具清理。
