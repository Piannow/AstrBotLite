# AstrBotLite 日语 TTS（Hugging Face Space 免费版）
# 接口与 App「TTS引擎 → Irodori」协议对齐：
#   GET  /                → 存活探活
#   GET  /status          → {"ok":true,"voices":[...]}
#   POST /tts             → {"text":"...","voice_id":"jf_alpha","style_caption":"..."} → mp3
# voice_id 留空默认 jf_alpha（日语女声）。日语声线：jf_alpha / jf_gongitsune / jf_nezumi / jm_kumo

import io
import os
import re
import html
import time

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, Response
from kokoro_onnx import Kokoro

MODEL_PATH = os.environ.get("KOKORO_MODEL", "kokoro-v1.0.onnx")
VOICES_PATH = os.environ.get("KOKORO_VOICES", "voices-v1.0.bin")

JP_VOICES = ["jf_alpha", "jf_gongitsune", "jf_nezumi", "jm_kumo"]
DEFAULT_VOICE = os.environ.get("DEFAULT_VOICE", "jf_alpha")
MAX_CHARS = 600  # 一句话太长 CPU 会慢，App 场景单条回复足够

app = FastAPI()
t0 = time.time()
print("[tts] loading kokoro int8...", flush=True)
kokoro = Kokoro(MODEL_PATH, VOICES_PATH)
print(f"[tts] loaded in {time.time()-t0:.1f}s", flush=True)

_tag_re = re.compile(r"\[[^\]]{0,60}\]")  # 去掉类似 [gentle, breathy] 的情感标签（kokoro 不认）


def clean_text(raw: str) -> str:
    t = html.unescape(raw or "").strip()
    t = _tag_re.sub("", t)
    return t[:MAX_CHARS]


@app.get("/")
def root():
    return {"ok": True, "engine": "kokoro-onnx int8", "voices": JP_VOICES}


@app.get("/status")
def status():
    return {"ok": True, "engine": "kokoro-onnx int8", "voices": JP_VOICES}


@app.post("/tts")
async def tts(req: Request):
    body = await req.json()
    text = clean_text(body.get("text") or "")
    if not text:
        return JSONResponse({"error": "text 为空"}, status_code=400)
    voice = (body.get("voice_id") or "").strip() or DEFAULT_VOICE
    if voice not in JP_VOICES:
        voice = DEFAULT_VOICE
    speed = 1.0
    try:
        speed = max(0.7, min(1.4, float(body.get("speed") or 1.0)))
    except (TypeError, ValueError):
        pass

    t0 = time.time()
    try:
        samples, sr = kokoro.create(text, voice=voice, speed=speed, lang="ja")
    except Exception as e:
        return JSONResponse({"error": f"合成失败: {e}"}, status_code=500)

    import soundfile as sf
    buf = io.BytesIO()
    sf.write(buf, samples, sr, format="WAV")
    wav = buf.getvalue()

    from pydub import AudioSegment
    seg = AudioSegment.from_file(io.BytesIO(wav), format="wav")
    out = io.BytesIO()
    seg.export(out, format="mp3", bitrate="64k")
    mp3 = out.getvalue()
    print(f"[tts] ok voice={voice} chars={len(text)} mp3={len(mp3)}B took={time.time()-t0:.1f}s", flush=True)
    return Response(content=mp3, media_type="audio/mpeg")
