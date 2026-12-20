# 同屏指导与两种语音入口

在 AgentOS 首页确认已登录。普通聊天不需要开启无障碍。请用不含账号、地址或隐私的短句做测试。语音服务可能占用 ChatGPT 额度，连接失败时保留文字入口。

| 场景 | 验收步骤 | 预期 |
|---|---|---|
| 单次语音 | 点击后按提示授权，说“请列出三种颜色”，停顿约 1.2 秒 | 先关麦，再云端转写。显示转写结果，只提交一条消息。也可手动结束录音 |
| 追加 | 回答过程中先直接说话，再点一次单次语音，说“只保留冷色” | 前一次未开麦。第二次在当前任务内追加，任务已完成时沿用同一会话 |
| 空白与取消 | 安静等待约 8 秒，或在转写中取消，再次录一条 | 静音不提交，取消的旧结果不能变成新问题。每段最长 30 秒 |
| 持续通话 | 单独点击持续通话，连接后说话，在对方回答时插话，然后结束 | 通话期间能收发声音。结束后关麦，不自动转入单次语音 |
| 错误恢复 | 拒绝录音权限、在连接时结束、录音中离开普通聊天页 | 不自动重录，不切换识别方式，文本输入仍可用 |
| 同屏 | 主动配置同屏指导，仅选一个普通非敏感应用并确认时限 | 观察模式不能开麦或标注。指导模式可询问“圈出搜索框”，手指仍可操作目标页 |
| 撤销 | 换到别的应用、锁屏、手动停止或等待 5 分钟 | 旧会话失效，音频和标注消失，回到应用不自动恢复 |

## 验收边界

单次语音在手机上根据音量判断是否停顿，语音内容由云端识别。录音只在内存中处理。转写作为用户消息进入所选会话。取消可阻止后续提交，已经发往云端的数据无法收回。普通会话沿用本机登录和已保存线程。同屏线程单独创建，结束后不用于普通历史恢复。

单段转写适配 [Codex 客户端的 transcribe_audio](https://github.com/openai/codex/blob/main/codex-rs/backend-client/src/client.rs) 行为。持续通话使用随包 Codex 的实验性 `thread/realtime` 协议。账号可用性、服务端变动、网络和系统麦克风策略都可能影响实测结果。GPT-6.1 Terra 标准档约束文本任务，语音识别与实时语音服务另行验证。

## 回归

在仓库根目录的 Linux 或 WSL 环境执行以下命令。它们不使用登录账号。

```bash
(cd native/runtime && go test -race ./... && go vet ./...)
python3 -B -m unittest discover -s native/build-tools -p 'test_*.py'
out=$(mktemp -d)
javac --release 8 -d "$out" native/app/src/ai/agentos/nativeprobe/VoiceEndpoint.java native/tests/VoiceEndpointTest.java
java -cp "$out" ai.agentos.nativeprobe.VoiceEndpointTest
```
