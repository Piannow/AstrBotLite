# AstrBotLite 日语 TTS 免费云端（Hugging Face Space · Docker SDK）
# 引擎：kokoro-onnx int8（Apache-2.0），纯 CPU 推理，2 核即可
# 接口与 App「TTS引擎 → Irodori」协议对齐：POST /tts {"text","voice_id"} → mp3 字节
FROM python:3.10-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends espeak-ng ffmpeg curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# 模型：int8 量化（86MB）+ 声线库（27MB），构建期下载、运行期只读
RUN curl -fL -o kokoro-v1.0.onnx \
      https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/kokoro-v1.0.int8.onnx \
    && curl -fL -o voices-v1.0.bin \
      https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/voices-v1.0.bin

COPY app.py .

ENV PORT=7860
EXPOSE 7860
CMD ["sh", "-c", "uvicorn app:app --host 0.0.0.0 --port ${PORT}"]
