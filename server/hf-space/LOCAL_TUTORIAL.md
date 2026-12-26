# 本机部署版日语 TTS 详细教程（kokoro-onnx CPU）

你的电脑已经装好了，而且服务已验证能出声（合成了「こんにちは、テストです。」→ 41KB mp3）。

## 已装好的东西（位置）

| 内容 | 位置 |
|---|---|
| TTS 服务 + 模型 | `D:\AstrBotLite\tools\kokoro-tts\`（模型 88MB int8 + 声线 27MB） |
| Python 虚拟环境 | `D:\AstrBotLite\tools\kokoro-tts\venv\`（独立，不影响系统 Python） |
| 启动器 | 双击 `D:\AstrBotLite\tools\kokoro-tts\kokoro.bat` |
| 接口 | `http://127.0.0.1:7863`（GET /status 查看状态；POST /tts 合成） |

4 个日语声线：`jf_alpha`（女·清亮）、`jf_gongitsune`（女·活泼）、`jf_nezumi`（女·元气）、`jm_kumo`（男）。

## 一、日常使用（两步）

**第 1 步：启动本机 TTS 服务**
双击 `kokoro.bat`，窗口停在 `Uvicorn running on http://127.0.0.1:7863` 即成功。
（想让它开机自启、无人值守常驻 → 见第四节）

**第 2 步：配 App**
App → 设置 → **TTS引擎** →
- 选「Irodori-TTS 云端（纯日语）」（它就是"自部署 HTTP 服务"，填本机地址一样用）
- 服务地址：`http://127.0.0.1:7863`（App 和 TTS 同一台设备时）
- 音色：`jf_alpha`
- 点「测试」→ 出现「成功：返回 xxKB 音频」→ 保存

之后 AI 回复自动转日语语音（走 tts 插件的发送通道；1.7.490 起**不装 tts 插件、
只要引擎配好也会生效**，测试台回复同样会变成 🔊 语音气泡）。

## 二、App 在另一台设备上（手机/机顶盒）怎么填

App 设备与本机不在同一台时，`127.0.0.1` 指不到你的电脑，两种办法：

**方法 A：局域网直连（同一 WiFi）**
1. 查电脑内网 IP：`ipconfig` 看「IPv4 地址」，例如 `192.168.1.100`
2. 用带 `--lan` 参数启动：命令行执行 `kokoro.bat --lan`（监听 0.0.0.0）
3. Windows 防火墙放行 7863 端口（管理员 PowerShell 执行一次）：
   ```
   netsh advfirewall firewall add rule name="KokoroTTS" dir=in action=allow protocol=TCP localport=7863
   ```
4. App 里地址填 `http://192.168.1.100:7863`

**方法 B：装了 cloudflared 的话**（可选，能拿公网地址，手机在外网也能用）
```
cloudflared tunnel --url http://127.0.0.1:7863
```
得到 `https://xxx.trycloudflare.com` 填进 App。

## 三、想 24×7 免费在线（不上线电脑）

用 Hugging Face Space（邮箱/GitHub 注册，免费 CPU）：仓库 `server/hf-space/README.md`
有完整步骤。App 填 HF 地址即可，你的本机服务不用开。

## 四、开机自启（可选）

计划任务需要管理员权限，一键注册（管理员 PowerShell）：
```
schtasks /create /tn AstrBotKokoroTTS /tr "D:\AstrBotLite\tools\kokoro-tts\kokoro.bat" /sc onlogon /rl limited
```
之后每次登录 Windows 自动启动 TTS 服务，窗口最小化即可。

## 五、常见问题

| 现象 | 原因/处理 |
|---|---|
| App 测试失败「Failed to connect」 | 服务没启动 → 双击 kokoro.bat；App 在别的设备 → 按第二节方法 A |
| 合成报 espeak 找不到 | 已内置 espeakng-loader 自动解决，如仍报错重启一次服务 |
| 首次合成慢 | 模型启动已预热，正常每句 2~6 秒（CPU） |
| 想换声线 | App TTS 设置里 voice_id 换成上表其它声线 |
| 关掉 bat 窗口服务就停 | 正常；要常驻看第四节 |

## 六、接口参考（写脚本/自动化用）

```bash
# 状态
curl http://127.0.0.1:7863/status
# 合成（返回 mp3）
curl -X POST http://127.0.0.1:7863/tts -H "Content-Type: application/json" \
  -d "{\"text\":\"日本語のテキスト\",\"voice_id\":\"jf_alpha\"}" -o out.mp3
```
