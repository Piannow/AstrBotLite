# AstrBotLite 日语 TTS · Hugging Face Space 部署指南

目标：**24×7 完全免费**的云端日语 TTS，只用 GitHub + 邮箱就能注册，零信用卡。

架构：
```
App（TTS引擎=Irodori，填 Space 地址）
        │  POST /tts {"text","voice_id"} → mp3
        ▼
Hugging Face Space（免费 CPU 2核16G，kokoro-onnx int8 纯 CPU 推理）
        ▲
GitHub Actions 每天 ping 两次（防 48h 休眠）
```

引擎换成 kokoro 的原因：Irodori 是扩散模型，CPU 上一句话要几分钟；kokoro CPU 秒级出声，
Apache-2.0 可商用，v1.0 自带 4 个日语声线。

## 一、创建 Space（约 5 分钟）

1. 打开 https://huggingface.co/join → **用邮箱注册**（或点 Continue with GitHub）
2. 右上角头像 → New Space
   - Space name：`astrbot-tts`
   - SDK：选 **Docker**（Blank 模板）
   - Visibility：**Public**（免费 CPU 只给 Public；代码里没有密钥，公开无风险）
   - CPU basic（免费 2 核 16GB）
3. 上传本目录三个文件（Dockerfile / requirements.txt / app.py）到 Space 仓库
   - 网页上直接拖拽上传即可，不需要 git
4. 等 Space 构建完成（第一次约 3-5 分钟，状态从 Building → Running）

## 二、验证

浏览器打开 `https://你的用户名-astrbot-tts.hf.space/`，看到：

```json
{"ok":true,"engine":"kokoro-onnx int8","voices":["jf_alpha","jf_gongitsune","jf_nezumi","jm_kumo"]}
```

命令行试一句（可选）：

```bash
curl -X POST https://你的用户名-astrbot-tts.hf.space/tts ^
  -H "Content-Type: application/json" ^
  -d "{\"text\":\"こんにちは、テストです。\"}" -o test.mp3
```

## 三、App 配置

App → 设置 → **TTS引擎** →
- 选 **Irodori-TTS 云端（纯日语）**（就是"自部署 HTTP 服务"这个选项，协议一致）
- 服务地址：`https://你的用户名-astrbot-tts.hf.space`
- 音色 voice_id：`jf_alpha`（女声，清亮）/ `jf_gongitsune`（女声，活泼）/ `jf_nezumi`（女声，元气）/ `jm_kumo`（男声）
- 点「测试」→ 成功后保存

## 四、防休眠（GitHub Actions，已内置）

免费 CPU Space **48 小时没人访问会休眠**，首次唤醒要多等十几秒。
仓库里的 `.github/workflows/keep-hf-space.yml` 每天自动 ping 两次解决它：

1. GitHub 仓库 → Settings → Secrets and variables → Actions → New repository secret
   - Name：`SPACE_URL`
   - Value：`https://你的用户名-astrbot-tts.hf.space`
2. 完成。之后每天 09:17 / 21:37（北京时间）自动访问一次你的 Space

手动验证：仓库 Actions 页 → keep-hf-space-alive → Run workflow

## 五、以后想换自己训练的音色

kokoro 支持声音克隆微调（需要 GPU，可在 Colab 免费 T4 上做），
训出的 `voices.bin` 换进 Space（新加一个 Dockerfile RUN 下载你自己的 bin），
App 端什么都不用改。

## 限制与注意

- 免费 CPU 速度：一句话 2~6 秒合成（比 GPU 慢但对机器人回复够用）
- 免费 Space 是公共网络，接口无鉴权——知道地址的人都能用。介意的话可在
  app.py 加一个简单 token 校验（App 端把 token 拼在 URL 后即可，需要改一行）
- HF 免费额度按月重置，CPU basic 不限量；别升级付费硬件就不会扣费
- 邮箱注册时有的邮箱域名会被拒（如纯临时邮箱），用常用邮箱即可
