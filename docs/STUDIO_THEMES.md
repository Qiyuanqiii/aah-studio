# 工作台主题

手机从「对话」或「工程」右上角进入设置；平板使用左侧「设置」，窄窗口先打开导航。点「主题」，再点一张预览卡即可切换。返回设置后，「主题」下方显示当前选择。切换不需要 API Key，也不会提交未发送的输入或保存模型参数。

| 主题 | 外观 | 系统明暗变化时 |
| --- | --- | --- |
| 原生 | 原来的紫色界面，日间主色 `#604CE3`、夜间主色 `#CAC0FF` | 跟随系统 |
| 浅色 | 浅灰工作区、白色面板和按钮、炭灰色文字 | 保持浅色 |
| 深色 | 深灰工作区、浅色正文、白底深字主按钮 | 保持深色 |
| 雾透 | 烟灰渐变、半透明控件、珍珠银分段选择器 | 保持深色 |
| 速写本 | 白纸、墨线、排线和硬阴影，标题使用系统衬线字体 | 保持浅色 |

在选中「雾透」后，主题页出现独立的 **玻璃不透明度（Glass opacity）** 和 **玻璃深度（Glass depth）** 调节。两者范围均为 0–100；默认分别为 **20%**、**11%**。不透明度只调整整个应用底图上灰色覆盖层的强弱（0% 为无遮挡的应用渐变，100% 为实色覆盖）；深度只调整边框、分隔和控件层次。拖动时缩略工作台即时预览，松手后应用并自动保存；「恢复雾透默认值」只重置这两项。

偏好独立保存在本机。初装、从旧版升级或读到未知值时都显示「原生」。主题只改变 AAH Studio 的界面，不会改写工程文件、SVG 或生成的应用。正文继续用 OPPO Sans，代码与执行日志保留等宽字体。新增和删除的行分别有底色及 `+`、`−` 标记。

## Android 实现

- 对照 [Universal Code 固定版本](https://github.com/CWNU-Open-Source-Community/Universal-Code/tree/95b9e31bbc003a183c135bc708d63c10219ed205) 的 [工作台颜色](https://github.com/CWNU-Open-Source-Community/Universal-Code/blob/95b9e31bbc003a183c135bc708d63c10219ed205/web/src/styles.css#L2533-L2762)、[选择与差异行](https://github.com/CWNU-Open-Source-Community/Universal-Code/blob/95b9e31bbc003a183c135bc708d63c10219ed205/web/src/v2/styles.css)和[速写本](https://github.com/CWNU-Open-Source-Community/Universal-Code/blob/95b9e31bbc003a183c135bc708d63c10219ed205/web/src/v2/sketchbook.css)，在 Compose 中分别绘制文字、主按钮、列表和分段选择。主按钮的底色不兼作链接颜色。
- 雾透采用上游的[静态预览](https://github.com/CWNU-Open-Source-Community/Universal-Code/blob/95b9e31bbc003a183c135bc708d63c10219ed205/web/src/v2/mist.css#L1-L23)：125° 渐变与两处柔光由应用内部绘制并缓存，不透明度设置只在同一底图上叠加一次着色；完全不透明时只绘制实底。限制柔光峰值并提高次要文字颜色的亮度，避免低不透明度时文字失去对比。弹窗、编辑器等重叠区域仍保留实底，防止底下的文字透出。Android 11 同样支持该效果，无需截图、窗口模糊 API、系统桌面或其他窗口内容；不提供 Windows 材质选择或背景图片导入。
- 支持的系统对比度设置开启时，雾透退回高对比实底并暂停调节；关掉系统高对比度后恢复原先的雾透值。速写本在高对比模式下收起装饰。系统在应用启动前绘制的启动画面和桌面图标沿用原资源。
- 上游的[许可](../engine-lab/src/main/assets/licenses/universal-code-LICENSE.txt)与[改写说明](../engine-lab/src/main/assets/licenses/universal-code-attribution.txt)随包附带。没有引入额外网络请求、权限或字体。

## 验收

1. 无主题记录时分别在日间、夜间启动，对照原有紫色。输入一段草稿，打开设置，逐一切换五张卡片，核对每次只有一项被选中，关闭后草稿仍在。
2. 停在「速写本」后重新打开应用，检查设置摘要、对话输入框、任务和作品；在系统夜间下手选浅色，在系统日间下手选深色，检查文字、图标和系统栏对比。
3. 在五款主题下分别点按手机底栏的「对话」「工程」「任务」「作品」。选中底应随切页滑动，完整包住同色的图标和文字。窄屏放大字号、切换从右到左的布局后，检查选中底仍与当前项对齐。
4. 调大字号，确认窄屏可以滚动到最后一张卡片，选择后可返回。打开变更审阅，确认差异行的红绿标识、正负号和正文都可读。
5. 雾透单独验收：在窄屏 Android 11（建议 384 dp）和宽屏 Android 11（建议 900 dp）各把不透明度从 0% 拉到 100%，验证底图只被灰色覆盖、弹窗不见背后文字、深度保持 11%；再把深度从 0% 拉到 100%，验证边框/控件变化、底图和不透明度不动。切到深色再返回雾透、关闭应用再打开，验证两项保存；恢复默认后应为 20% / 11%。检查 TalkBack 能读出标签与百分比、窄屏放大字体可滚动到两项，横屏保留导航。支持系统增大对比度的设备（API 34+）另验证回退实底、暂停调节、不改已存值；在英语和中文系统中分别核对新增文案。
6. 单元测试位于 `StudioThemeTest`。在已准备原生依赖的开发环境中可运行 `./gradlew :engine-lab:testDebugUnitTest --tests dev.aah.lab.StudioThemeTest`。可选的 `dev.aah.StudioThemeDeviceTest`、`dev.aah.StudioNavigationDeviceTest` 和 `dev.aah.StudioMistControlsDeviceTest` 使用已有的 `studioUi=true` 开关，仅在隔离测试设备上启用。雾透用例使用真实进度控件的无障碍接口，另加 `studioUiShots=true` 可留存透明与不透明预览的截图。
