# 供应方公开摘要

在「设置 → 模型与连接」为官方 OpenAI Responses 地址
`https://api.openai.com/v1` 配置受支持的模型后，可以选择在对话里显示公开摘要。
默认关，仅支持 AAH（Kotlin）引擎的 Responses 直连，Codex 引擎本轮不显示。当前只识别 `gpt-6.3-astra`和 `o4-mini`，
不从模型名的前缀推断支持，不为 DeepSeek、自定义网关或 ChatGPT 方案加摘要请求。
思考强度设为关闭时不请求摘要；切换至 Codex 引擎或暂时关闭思考强度不会清除该连接上已保存的选择。
是否实际返回，仍取决于供应方、账户与模型。

启用后，仅从 OpenAI 确认完成的 Responses 帧读取公开 `summary_text`；
响应还须通过 AAH 引擎原有的答案和工具调用校验，摘要才会在对话中显示并标明来源。
新请求开始立即清除上一次摘要；未完成、响应身份不匹配或未返回摘要时，不显示。引擎续接仍按原有协议校验和保留所需字段（包括身份与加密内容），但不回放因本功能请求的公开摘要。不会展示原始推理、工具输入或输出；
不会把工作记录或模型通过进度工具汇报的话当成供应方摘要。摘要卡片只存在于当前
应用进程，不写会话历史或日志，保存连接设置或切换计费账户会清除已显示的摘要。
复核用无密钥的合成事件，不代表当前账号可以实际调用指定模型。
Android 外观用例仅在明确允许的全新离线模拟器中运行，仅用合成对话生成
`aah-summary-visual.png`，不发出模型请求。

参考：[OpenAI Reasoning models](https://developers.openai.com/api/docs/guides/reasoning#reasoning-summaries)、
[Responses streaming events](https://developers.openai.com/api/reference/resources/responses/streaming-events)。
