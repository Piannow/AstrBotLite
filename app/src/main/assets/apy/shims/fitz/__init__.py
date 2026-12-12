"""pymupdf(fitz) 兼容垫片（1.7.426）——只实现 jm_cosmos 用到的子集。

背景：pymupdf 是原生 MuPDF，PyPI 只有 macOS / manylinux / Windows wheel，
Chaquopy 无法安装，插件因此报「pymupdf 库未安装，无法创建PDF」。

插件实际调用序列（core/packer.py `_pack_pdf`）：
    doc = fitz.open()                      # 新建空文档
    img = fitz.open(图片路径)              # 以图片打开
    pdfbytes = img.convert_to_pdf()        # 单页 PDF 字节
    imgpdf = fitz.open("pdf", pdfbytes)    # 再从字节打开
    doc.insert_pdf(imgpdf)                 # 追加页
    doc.save(路径[, encryption/owner_pw/user_pw/permissions])

实现方式：文档内部只记「页面对应的图片路径」，保存时用 Pillow 逐张转 PDF，
再用纯 Python 的 pypdf 合并并按需 AES-256 加密（加密依赖已内置的 cryptography）。
`convert_to_pdf()` 返回的字节是本进程内的图片句柄令牌，供紧随其后的
`fitz.open("pdf", 字节)` 认回来——不跨进程，也不需要真的解析 PDF。
"""

import io

_TOKEN = b"ASTRLITE-FITZ-IMG:"
_REGISTRY = {}

# 常量值只需唯一且稳定（插件只把它们透传回 save）
PDF_ENCRYPT_NONE = 0
PDF_ENCRYPT_RC4_40 = 1
PDF_ENCRYPT_RC4_128 = 2
PDF_ENCRYPT_AES_128 = 3
PDF_ENCRYPT_AES_256 = 4
PDF_PERM_PRINT = 4
PDF_PERM_ACCESSIBILITY = 16


class Document:
    def __init__(self, images=None):
        self._images = list(images or ())

    @property
    def page_count(self):
        return len(self._images)

    def insert_pdf(self, other):
        self._images.extend(getattr(other, "_images", ()))

    def close(self):
        self._images = []

    def save(self, path, **kwargs):
        _save(self._images, str(path), kwargs)


class _ImageDoc(Document):
    def __init__(self, path):
        super().__init__([str(path)])

    def convert_to_pdf(self):
        key = "%d-%d" % (len(_REGISTRY), id(self))
        _REGISTRY[key] = self._images[0]
        return _TOKEN + key.encode("ascii")


class _PdfDoc(Document):
    def __init__(self, data):
        images = []
        raw = bytes(data) if isinstance(data, (bytes, bytearray)) else b""
        if raw.startswith(_TOKEN):
            path = _REGISTRY.pop(raw[len(_TOKEN):].decode("ascii", "ignore"), None)
            if path:
                images = [path]
        # 非本垫片产出的真 PDF 字节：没有页面可追加，保持静默（插件会跳过）
        super().__init__(images)


def open(*args, **kwargs):
    if not args:
        return Document()
    if len(args) >= 2 and args[0] == "pdf":
        return _PdfDoc(args[1])
    first = args[0]
    if isinstance(first, (bytes, bytearray)):
        return _PdfDoc(first)
    return _ImageDoc(first)


def _image_to_pdf(images):
    """把一组图片压成单个 PDF 的字节（不做加密）。"""
    from PIL import Image

    pages = []
    for path in images:
        try:
            im = Image.open(path)
            if im.mode not in ("RGB", "L"):
                im = im.convert("RGB")
            pages.append(im.copy())
            im.close()
        except Exception:
            continue
    if not pages:
        raise ValueError("无法创建PDF页面")
    buf = io.BytesIO()
    pages[0].save(buf, "PDF", save_all=True, append_images=pages[1:])
    return buf.getvalue()


def _save(images, out_path, kwargs):
    if not images:
        raise ValueError("无法创建PDF页面")
    password = str(kwargs.get("user_pw") or kwargs.get("owner_pw") or "")

    try:
        from pypdf import PdfReader, PdfWriter
    except Exception:
        # 无 pypdf：仍然出 PDF，但加密需求无法满足——明确报错而不是静默产出明文
        if password:
            raise RuntimeError("加密 PDF 需要 pypdf（当前环境缺失）")
        # 注意：本模块把 open() 覆盖成了 fitz.open，这里必须用 io.open 才是真文件写
        with io.open(out_path, "wb") as f:
            f.write(_image_to_pdf(images))
        return

    writer = PdfWriter()
    for path in images:
        try:
            single = _image_to_pdf([path])
        except Exception:
            continue
        writer.append(PdfReader(io.BytesIO(single)))
    if writer.get_num_pages() == 0:
        raise ValueError("无法创建PDF页面")

    if password:
        owner = str(kwargs.get("owner_pw") or password)
        user = str(kwargs.get("user_pw") or password)
        writer.encrypt(user_password=user, owner_password=owner, algorithm="AES-256")

    with io.open(out_path, "wb") as f:
        writer.write(f)
