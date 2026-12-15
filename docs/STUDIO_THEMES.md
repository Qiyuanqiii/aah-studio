# 工作台主题

手机从「对话」或「工程」右上角进入设置；平板使用左侧「设置」，窄窗口先打开导航。点「主题」，再点一张预览卡即可切换。返回设置后，「主题」下方显示当前选择。切换不需要 API Key，也不会提交未发送的输入或保存模型参数。

| 主题 | 外观 | 系统明暗变化时 |
| --- | --- | --- |
| 原生 | 原来的紫色界面，日间主色 `#604CE3`、夜间主色 `#CAC0FF` | 跟随系统 |
| 浅色 | 浅灰工作区、白色面板和按钮、炭灰色文字 | 保持浅色 |
| 深色 | 深灰工作区、浅色正文、白底深字主按钮 | 保持深色 |
| 雾透 | 烟灰渐变、半透明控件、珍珠银分段选择器 | 保持深色 |
| 速写本 | 白纸、墨线、排线和硬阴影，标题使用系统衬线字体 | 保持浅色 |

偏好独立保存在本机。初装、从旧版升级或读到未知值时都显示「原生」。主题只改变 AAH Studio 的界面，不会改写工程文件、SVG 或生成的应用。正文继续用 OPPO Sans，代码与执行日志保留等宽字体。新增和删除的行分别有底色及 `+`、`−` 标记。

## Android 实现

- 对照 [Universal Code 固定版本](https://github.com/CWNU-Open-Source-Community/Universal-Code/tree/95b9e31bbc003a183c135bc708d63c10219ed205) 的 [工作台颜色](https://github.com/CWNU-Open-Source-Community/Universal-Code/blob/95b9e31bbc003a183c135bc708d63c10219ed205/web/src/styles.css#L2533-L2762)、[选择与差异行](https://github.com/CWNU-Open-Source-Community/Universal-Code/blob/95b9e31bbc003a183c135bc708d63c10219ed205/web/src/v2/styles.css)和[速写本](https://github.com/CWNU-Open-Source-Community/Universal-Code/blob/95b9e31bbc003a183c135bc708d63c10219ed205/web/src/v2/sketchbook.css)，在 Compose 中分别绘制文字、主按钮、列表和分段选择。主按钮的底色不兼作链接颜色。
- 雾透采用上游的[静态预览](https://github.com/CWNU-Open-Source-Community/Universal-Code/blob/95b9e31bbc003a183c135bc708d63c10219ed205/web/src/v2/mist.css#L1-L23)：125° 渐变、两处柔光，叠加一次 20% 窗口着色；11% 深度控制边框与控件。弹窗、编辑器等重叠区域保留实底，防止底下的文字透出。界面不读取系统桌面或其他窗口；不提供 Windows 材质选择、背景图片导入或玻璃调节面板。
- 支持的系统对比度设置开启时，雾透退回高对比实底，速写本收起装饰。系统在应用启动前绘制的启动画面和桌面图标沿用原资源。
- 上游的[许可](../engine-lab/src/main/assets/licenses/universal-code-LICENSE.txt)与[改写说明](../engine-lab/src/main/assets/licenses/universal-code-attribution.txt)随包附带。没有引入额外网络请求、权限或字体。

## 验收

1. 无主题记录时分别在日间、夜间启动，对照原有紫色。输入一段草稿，打开设置，逐一切换五张卡片，核对每次只有一项被选中，关闭后草稿仍在。
2. 停在「速写本」后重新打开应用，检查设置摘要、对话输入框、任务和作品；在系统夜间下手选浅色，在系统日间下手选深色，检查文字、图标和系统栏对比。
3. 在五款主题下分别点按手机底栏的「对话」「工程」「任务」「作品」。选中底应随切页滑动，完整包住同色的图标和文字。窄屏放大字号、切换从右到左的布局后，检查选中底仍与当前项对齐。
4. 调大字号，确认窄屏可以滚动到最后一张卡片，选择后可返回。打开变更审阅，确认差异行的红绿标识、正负号和正文都可读。
5. 单元测试位于 `StudioThemeTest`。在已准备原生依赖的开发环境中可运行 `./gradlew :engine-lab:testDebugUnitTest --tests dev.aah.lab.StudioThemeTest`。可选的 `dev.aah.StudioThemeDeviceTest` 和 `dev.aah.StudioNavigationDeviceTest` 使用已有的 `studioUi=true` 开关，仅在隔离测试设备上启用。
