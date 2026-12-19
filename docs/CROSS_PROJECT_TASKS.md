# Multi-project tasks

1. Open the main Android project as usual. Open **任务工程** from the project view, tablet Files, or conversation tools.
2. Choose **添加次工程** and explicitly grant the selected directory read and write through Android's directory picker. A main project may have up to four secondary projects.
3. Submit a normal project task. Specify which project to change and which to test. During execution, the target appears on the current step, operation approvals, and project-specific results. The work record keeps the last eight characters of the project ID for each targeted step, so same-name directories remain distinguishable when you reopen a conversation. Single-project steps have no extra label.

## Scope

- A turn captures one main project and its explicit secondary projects at submission. Browsing elsewhere cannot redirect a queued or running turn. Removing a directory from the list does not delete data. Revoked or replaced grants cannot be substituted into an old turn.
- The first version accepts separate, non-overlapping directories from Android's system local storage provider. It does not relax the existing support for providers in single-project mode.
- Both engines require an explicit target for project tools in multi-project mode. The host checks the directory and grant before approvals and again when the action is dispatched. Operations follow the selected approval mode.
- Editing, built-in JUnit, and APK build are project-specific. Wrapper projects require the compatible worker/toolchain. The multi-project task can list Gradle tasks or run an explicitly selected test job; arbitrary Gradle task operations are unavailable. Gradle executes the selected project's own build scripts. Submission is not a passed test.
- APKs are archived under the project that produced them. Multi-project mode does not install or launch apps, automate UI, upload or push code, or perform a cross-project atomic rollback. Project attachments and delegated cross-project scripts are not included.
- **只跑测试，不安装** stops further writes, new Gradle submissions, and APK delivery across the frozen list. It does not automatically test every project. It can run a targeted built-in test or inspect a previously submitted Wrapper test. Work completed before the change is retained.
- For an attachment or in-chat app acceptance, choose **本轮仅主工程** to keep the secondary list for the next turn. Cancelling the choice keeps the draft. A frozen multi-project turn cannot accept an attachment.
- Queued and active turns reserve all their projects. A manual save already in progress finishes before execution starts. Other projects remain available for editing. Removing one secondary from a group leaves other groups intact. Forgetting a project removes its links in every group. The confirmation shows any remaining access through a separate grant.
- A rejected patch with a verified zero-write receipt can be corrected after reading the file again. For uncertain writes, use **核对更改** to compare journal entries with the actual files, check outstanding jobs, cancel the original turn and submit only the remaining work.
- A resumed question or plan needs a fresh decision before the next model call. Each project keeps its own test results and failure evidence. All projects share the task's repair budget. Repeating the same failure on the same input stops automatic repair.

## Acceptance

Use two distinct test directories with the same display name and a same-named source file. Ask Studio to edit each with a distinguishable change and run each project's tests. Verify target labels at approval, on-disk contents and separate receipts. Repeat with a denied write, an invalid or omitted target, a directory permission change during approval, and a task restored from an earlier single-project record. These checks should not write to another project or unexpectedly opt it into the task.
