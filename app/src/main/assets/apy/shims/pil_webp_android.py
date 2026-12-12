"""让 Android 上的 Pillow 支持 WebP（1.7.428）。

Chaquopy 的 Pillow Android 构建不含 _webp 扩展（9.2.0 与 11.0.0 的 .so 清单都已核对），
而禁漫等站点的图片是 .webp → Image.open 抛 PIL.UnidentifiedImageError，插件下载全失败。

做法：只拦截 RIFF/WEBP 魔数，用 Android 自带的 BitmapFactory 解码，
再用 Bitmap.compress 转成 PNG 文件，最后交给 Pillow 打开。
其它格式（JPEG/PNG/GIF…）完全走原 Image.open，不改变行为。

注意：全程走临时文件而不是 Java byte[]，避免依赖 Chaquopy 的数组转换细节。
"""

import io
import os
import tempfile

_PATCHED = False


def _webp_bytes_to_png(data):
    """用 Android BitmapFactory 把 WebP 解成 PNG 字节。"""
    from android.graphics import Bitmap, BitmapFactory
    from java.io import FileOutputStream

    src_fd, src = tempfile.mkstemp(suffix=".webp")
    dst_fd, dst = tempfile.mkstemp(suffix=".png")
    try:
        with os.fdopen(src_fd, "wb") as f:
            f.write(data)
        os.close(dst_fd)
        bmp = BitmapFactory.decodeFile(src)
        if bmp is None:
            raise ValueError("BitmapFactory 无法解码该 WebP")
        out = FileOutputStream(dst)
        try:
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        finally:
            out.close()
            bmp.recycle()
        with io.open(dst, "rb") as f:
            return f.read()
    finally:
        for p in (src, dst):
            try:
                os.unlink(p)
            except Exception:
                pass


def patch():
    global _PATCHED
    if _PATCHED:
        return
    try:
        from PIL import Image
    except Exception:
        return

    orig_open = Image.open

    def _open(fp, *args, **kwargs):
        data = None
        try:
            if isinstance(fp, (bytes, bytearray)):
                raw = bytes(fp)
                if raw[:4] == b"RIFF" and raw[8:12] == b"WEBP":
                    data = raw
            elif hasattr(fp, "read") and hasattr(fp, "seek") and hasattr(fp, "tell"):
                pos = fp.tell()
                head = fp.read(12)
                if isinstance(head, bytes) and head[:4] == b"RIFF" and head[8:12] == b"WEBP":
                    data = head + fp.read()
                else:
                    fp.seek(pos)
        except Exception:
            data = None

        if data is not None:
            try:
                return orig_open(io.BytesIO(_webp_bytes_to_png(data)), *args, **kwargs)
            except Exception:
                pass
        return orig_open(fp, *args, **kwargs)

    Image.open = _open
    _PATCHED = True


patch()
