# 在个人设备上测试 ChatGPT 方案连接

**状态：仅限显式开启的本地调试构建。** 默认调试包、CI 常规产物和 release 构建保留 API Key 入口。没有以真实账户完成授权、计费、模型调用或设备验收。不要把离线通过解读为 OpenAI 已批准本应用或特定账户可用。

## 适用范围

- [OpenAI 接入说明](https://developers.openai.com/siwc/quickstart)区分登录身份与订阅推理。ID Token 只能验证身份；只有令牌响应明确授予 `chatgpt.tokens.use.direct` 和 `resource.invoke` 才能在此使用方案。可用性还取决于订阅、工作区、地区和实际请求。应用不会获得用户的 OpenAI API Key 或 ChatGPT 历史对话。
- 此实验采用[本地项目动态注册](https://developers.openai.com/siwc/token-sharing-open-source/sign-in)。[官方示例](https://developers.openai.com/cookbook/articles/sign-in-with-chatgpt)列出本地运行的个人项目及开源工具。AAH 原创代码尚未指定开源许可证。仓库公开不能代替分发准入；公开分发、付费或托管前，维护者需核实相应资格、许可、隐私披露和[接入条款第 3.1 节](https://openai.com/policies/sign-in-with-chatgpt-terms/)。
- [合作方 Android 客户端](https://developers.openai.com/siwc/native-mobile)使用单独审核的客户端和已登记 HTTPS App Link。本文实验不使用合作方凭据，不模拟官方客户端，也不要求复制任何登录令牌。

## 构建与使用

按 [README 的构建要求](../README.md#在电脑上构建编程助手)准备 Android 和原生依赖。仅在你的个人测试环境中运行：

```powershell
python engine-lab/tools/prepare_codex.py
.\gradlew.bat -PaahLocalChatGpt=true :app:assembleDebug
```

1. 在系统默认浏览器中登录。打开「设置 → ChatGPT 方案」，阅读本机保存内容和用量提示，再点「继续使用 ChatGPT」。默认浏览器支持自定义标签页时可用该模式，否则可在同一浏览器打开普通页面。应用不查询已安装的浏览器服务，也不增添 Manifest 权限或可见性；若没有适用的默认浏览器，请先在系统设置中选择。请在同一台设备完成授权；回调由本机监听，3 分钟超时。若应用进程被系统回收，重新发起即可。
2. 返回应用，选择账户和模型。模型来自该账户的[可见列表](https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference)。勾选允许自己提交的任务在后台继续使用此方案（包括子任务、摘要、重试），再点「使用 ChatGPT 方案」。若从任务框进入，「使用 ChatGPT 方案并发送」才会提交任务。登录成功本身不替换原有 API Key。
3. 首次验证建议发一个不带私密数据的只读任务。调用会使用该账户的方案额度或点数，实际成功以 `response.completed` 和任务结果为准。使用中可在设置里打开[管理用量](https://chatgpt.com/settings/usage)。
4. 若收到明确的方案或应用用量上限通知，该账户的请求会暂停，其他账户不受影响。在「设置 → ChatGPT 方案」核对用量后，选中原账户，点「恢复此账户的请求」，再到任务列表逐项继续。重新登录、切换模型和打开应用都不会自动解除暂停。普通的短期限流只会中止本次任务。
5. 切回 API Key：在设置里确认原服务地址和模型，保留原地址时，Key 输入框留空可沿用已保存的 Key，换地址必须重填。即使旧实验记录无法读取，仍可明确选择并保存 API Key；应用会保留旧账户记录，不会自动更换计费方式。要结束授权，在对应账户点「退出账户」。远端撤销未确认时，还需在 ChatGPT 设置中断开连接。更换成未启用实验的构建前建议先退出。

## 连接和失败处理

- 每次登录打开短时 `127.0.0.1` 随机端口，使用新 state、nonce 和 S256 PKCE。令牌只发往[官方发现文档](https://auth.openai.com/.well-known/openid-configuration)列出的固定 HTTPS 端点。校验 RS256 签名、受众、发行者、有效期、nonce 和重复登录的账户身份。重新授权沿用本机和注册标识，显示系统账户选择器；不把 ID Token 放入浏览器 URL。
- API Key 与 ChatGPT 账户分别使用 Android Keystore 的独立 AES-GCM 密钥。会话只记录随机本地账户引用，旧记录仍归 API Key。切换账户、计费方式或模型后，需要恢复原连接才能续作。退出清除账户的授权凭据，保留本机与账户注册关联供重新登录。
- 从只读步骤恢复时，若之前使用的工具已无法提供（例如 Gradle 构建器已移除），恢复请求会成对跳过该工具的历史调用和回执。原记录保留在本机，不会因此重新启用工具。
- AAH 与 Codex 使用同一宿主 HTTPS 层；Codex 子进程只能访问当前任务的本机中继。订阅请求只发至 `https://api.openai.com/v1/responses`，使用 `stream: true`、`store: false` 和显式历史。按照[预览限制](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations)，仅把白名单内的本地函数放入工具命名空间；不发送自定义输出上限、服务等级或托管工具。MCP 的令牌仍由独立设置管理。
- 拒绝授权、账户无权使用、超限或令牌失效时，不切换账户、不回落到 API Key。接近过期时串行轮换凭据；终止性刷新错误要求重新登录，暂时性连接错误保留配置。参见[账户管理](https://developers.openai.com/siwc/token-sharing-open-source/profiles-and-sessions)和[错误处理](https://developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery)。
- 如果浏览器提示拒绝或登录结束后看不到模型，请先核对选中的账户及工作区，再按需重新授权。不要将网页登录状态、授权链接或令牌粘贴到 API Key 输入框或问题报告。

## 离线复核

```powershell
.\gradlew.bat :engine-lab:testDebugUnitTest --tests "*ChatGpt*" --tests "*ResponsesStreamTest*"
```

测试使用本机短时回调、临时 RSA 签名和拦截全部外部请求的模拟服务。覆盖首次登录、拒绝、取消、校验失败、模型列表、命名空间工具往返、同邮箱多工作区、任务隔离、并发刷新、轮换、退出和旧 API Key 路径。仍需在授权测试设备上复核真实浏览器返回、系统后台行为、Keystore 冷启动、上游模型权限和真实限额反馈；无需也不应向项目提交凭据。
