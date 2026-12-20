# 接入一个 MCP 服务

1. 复制你信任的 [Streamable HTTP](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports) 服务的 HTTPS 地址，或下方格式的单服务 JSON。在「设置 → 联网与 MCP」点「粘贴 MCP 配置」。也可以手动填写「MCP 端点」。此时只在本机解析文本。
2. 核对完整的目标地址。需要认证时单独填写 Bearer 令牌。点「验证并预览」才会向该地址发送请求和所选令牌。验证不发送项目文件或模型密钥，不调用远程工具。
3. 核对工具预览，点「保存并启用 MCP」；替换已有服务时点「保存并更新 MCP」。此前的配置一直有效，直到保存成功。令牌由 Android Keystore 保护的密钥加密存储。

以下是示例格式，示例域名不提供服务：

```json
{"mcpServers":{"docs":{"type":"http","url":"https://docs.example.test/mcp"}}}
```

也支持将外层的 `mcpServers` 换成 `servers`，或只复制内部的 `{"url":"https://docs.example.test/mcp"}`。支持 [Claude Code](https://code.claude.com/docs/en/mcp) 和 [VS Code](https://code.visualstudio.com/docs/agents/reference/mcp-configuration) 配置中的这个子集：`url` 必填，`type` 可省略或设为 `http`、`streamable-http`。只接入一个服务，不自动选取多个服务中的第一项。

- 粘贴上限 8,192 个字符。地址最长 2,048 个字符，不能包含用户名、密码、查询串或片段。请勿把密钥放进路径。命令、stdio、环境变量、请求头、内嵌令牌与其他附加字段均不导入。
- 编辑地址或重新粘贴会清空手输令牌。只有回到已保存的同一地址，才能手动沿用已保存的令牌。更改地址或令牌后需重新验证。
- 验证通过现有 MCP 客户端读取最多 3 页，列出最多 8 个工具名。旧版协议按需初始化并结束临时会话。预览不授予工具权限，任务仍会重新获取列表、校验参数。远端工具及其「只读」标记都由服务声明；参考 [MCP 工具规范](https://modelcontextprotocol.io/specification/2025-11-25/server/tools)，三种审批模式都对每次 `mcp_call_tool` 询问。完全权限可直接读取列表。确认调用后，参数发给 MCP 服务，结果可进入模型上下文。
- 验证不跟随重定向。遇到 3xx 时请核对服务方给出的最终 HTTPS 地址；401/403 请检查令牌和授权范围。预览为空时请检查端点是否公开了支持的工具及对象参数模式。可以取消验证、修正后重试，或点「还原」放弃修改。
- 断开时点「断开 MCP」→「保存并断开 MCP」，一并移除本机保存的令牌。任务运行时连接设置只读。

在工程工作流中读取工具目录时，只返回放得下的完整工具定义。将 `next_cursor` 作为下次 `mcp_list_tools` 的 `cursor` 即可续读。如果单个定义超过工作流回执上限，结果会返回 `direct_cursor` 而不是 `next_cursor`：结束工作流，在同一任务中直接调用 `mcp_list_tools`，将它作为 `cursor`，即可从该工具起继续，无需重新请求已取回的服务器页。读取目录不会批准工具执行。
