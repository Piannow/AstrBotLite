# Irodori-TTS 云端推理服务（AstrBotLite 专用）
#
# 部署到百度 AI Studio（免费算力）：
#   1. 新建 Notebook 项目（选 V100-32G / A100 任一免费 GPU 环境）
#   2. 上传本文件，或在第一个单元格执行:
#        !wget https://你的地址/irodori_server.py -O irodori_server.py
#   3. 第二个单元格启动:
#        !python irodori_server.py --port 7863
#   4. 第三个单元格开 cloudflared 隧道（得到 https://xxx.trycloudflare.com 公网地址）:
#        !wget -q https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64 -O cloudflared
#        !chmod +x cloudflared
#        !./cloudflared tunnel --url http://127.0.0.1:7863 &
#   5. App 设置 → TTS引擎 → 选 Irodori，填隧道地址，测试，保存
#
# 接口（与 App 端 TTSEngine.irodoriSynth 对齐）：
#   GET  /status → {"ok": true, "model": "...", "voices": [...]}
#   POST /tts    → body {"text": "日本語だよ", "voice_id": "", "style_caption": ""}
#                  返回 mp3 字节（服务端完成 wav→mp3 转码）
#
# 依赖：pip install flask pydub 以及 Irodori-TTS 推理环境
#       （apt 装了 ffmpeg 的话 pydub 才能转 mp3；AI Studio 镜像自带 ffmpeg）
#
# 模型加载：默认用 Aratako/Irodori-TTS-v5-Small 的 HuggingFace 权重。
# 若你在 Irodori-TTS-Desktop 训练了音色，把 LoRA checkpoint 目录上传到
# /home/aistudio/irodori_voices/<voice_id>/，App 里 voice_id 填目录名即可。

import argparse
import io
import os
import subprocess
import tempfile
import threading
import time

from flask import Flask, request, jsonify, send_file

app = Flask(__name__)

# ---------- Irodori 推理封装 ----------
# Irodori-TTS 的官方推理入口随版本演进，这里按「third_party/Irodori-TTS 的 infer 脚本」
# 的约定写：模型目录 + 文本 → wav。如果你本地用 Irodori-TTS-Desktop 跑通过推理，
# 直接把 Desktop backend 里 backend/.venv/Lib/site-packages 或 third_party/Irodori-TTS
# 上传到 AI Studio，并把 infer 函数改成对应 API 即可（接口三行，见 TODO 注释）。

TTS = None
TTS_LOCK = threading.Lock()  # 一次只跑一条推理，避免显存爆

MODEL_ID = os.environ.get("IRODORI_MODEL", "Aratako/Irodori-TTS-v5-Small")


def load_tts():
    """加载 Irodori-TTS 模型。首次调用约 1-3 分钟，之后常驻。"""
    global TTS
    if TTS is not None:
        return TTS
    # TODO: 按 Irodori-TTS 实际仓库的推理 API 改这三行
    # from irodori_tts import IrodoriTTS          # ← 仓库名以此为准
    # TTS = IrodoriTTS.from_pretrained(MODEL_ID)  # ← 大多数 HF 模型是这样加载
    # return TTS
    raise RuntimeError("load_tts() 未适配：请按 Irodori-TTS 仓库实际推理 API 补全（见 TODO）")


def list_voices():
    """列出 /home/aistudio/irodori_voices/ 下训练好的音色目录名"""
    base = "/home/aistudio/irodori_voices"
    if not os.path.isdir(base):
        return []
    return sorted(d for d in os.listdir(base) if os.path.isdir(os.path.join(base, d)))


def wav_to_mp3(wav_bytes: bytes) -> bytes:
    """wav → mp3（pydub 走 ffmpeg；AI Studio 镜像自带 ffmpeg）"""
    from pydub import AudioSegment
    seg = AudioSegment.from_file(io.BytesIO(wav_bytes), format="wav")
    out = io.BytesIO()
    seg.export(out, format="mp3", bitrate="64k")
    return out.getvalue()


@app.route("/status", methods=["GET"])
def status():
    return jsonify(ok=True, model=MODEL_ID, voices=list_voices())


@app.route("/tts", methods=["POST"])
def tts():
    body = request.get_json(silent=True) or {}
    text = (body.get("text") or "").strip()
    if not text:
        return jsonify(error="text 不能为空"), 400
    voice_id = (body.get("voice_id") or "").strip()
    style = (body.get("style_caption") or "").strip()

    t0 = time.time()
    try:
        with TTS_LOCK:
            engine = load_tts()
            # TODO: 按实际 API 传 voice_id / style_caption（训练音色 → LoRA adapter）
            wav = engine.synthesize(
                text,
                voice_id=voice_id or None,
                style_caption=style or None,
            )  # → bytes (wav)
        mp3 = wav_to_mp3(wav)
        print(f"[tts] ok text={len(text)}ch mp3={len(mp3)}B took={time.time()-t0:.1f}s")
        return send_file(io.BytesIO(mp3), mimetype="audio/mpeg")
    except Exception as e:
        print(f"[tts] fail: {e}")
        return jsonify(error=str(e)), 500


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=7863)
    p.add_argument("--host", default="127.0.0.1")
    args = p.parse_args()
    # 预热：启动即加载模型，App 首次请求不等加载
    try:
        load_tts()
        print("[irodori_server] 模型预热完成")
    except Exception as e:
        print(f"[irodori_server] 预热失败（请求时会再试）: {e}")
    app.run(host=args.host, port=args.port, threaded=True)
