# 供应方公开摘要

在「设置 → 模型与连接」为官方 OpenAI Responses 地址
`https://api.openai.com/v1` 配置受支持的模型后，可以选择在对话里显示公开摘要。
默认关。当前只识别 `gpt-6.3-astra`、`gpt-6.2-sol` 和 `o4-mini`，
不从模型名的前缀推断支持，不为 DeepSeek、自定义网关或 ChatGPT 方案加摘要请求。
思考强度设为关闭时不请求摘要。是否实际返回，仍取决于供应方、账户与模型。

启用后，仅从 OpenAI 确认完成的 Responses 帧读取公开 `summary_text`，并标明来源。
未完成、响应身份不匹配或未返回摘要时，不显示。不会展示原始推理、工具输入或输出；
不会把工作记录或模型通过进度工具汇报的话当成供应方摘要。摘要卡片只存在于当前
应用进程，不写会话历史或日志，保存连接设置或切换计费账户会清除已显示的摘要。
复核用无密钥的合成事件，不代表当前账号可以实际调用指定模型。

参考：[OpenAI Reasoning models](https://developers.openai.com/api/docs/guides/reasoning)、
[Responses streaming events](https://developers.openai.com/api/reference/resources/responses/streaming-events)。
