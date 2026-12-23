from hashlib import sha256
from pathlib import Path
import os
import urllib.request
import time

bge = "Xenova/bge-small-en-v1.5/resolve/ea104dacec62c0de699686887e3f920caeb4f3e3/"
cross = "cross-encoder/quora-distilroberta-base/resolve/f62e7a4b20b97195c2868e53ec59126df5eac743/"
assets = [
    (
        bge,
        "tokenizer.json",
        "d241a60d5e8f04cc1b2b3e9ef7a4921b27bf526d9f6050ab90f9267a1f9e5c66",
    ),
    (
        bge,
        "onnx/model_quantized.onnx",
        "6c9c6101a956d62dfb5e7190c538226c0c5bb9cb27b651234b6df063ee7dbfe4",
    ),
    (
        cross,
        "tokenizer.json",
        "2bb1a22cfbe25b8e5a232b7fc4d7fc5073923b45724a5f813b00811bb6620f66",
    ),
    (
        cross,
        "onnx/model_quint8_avx2.onnx",
        "9bab6d0016bcfc2c24c9bc0f747a9a6ceb53f262738ea1df3144aa7a764c1ce5",
    ),
]
root = Path(os.getenv("MODELS", "models"))
root.mkdir(exist_ok=True)
for repo, filename, expected in assets:
    dest = root / (("cross-" if repo == cross else "") + Path(filename).name)
    if dest.exists() and sha256(dest.read_bytes()).hexdigest() == expected:
        continue
    for attempt in range(4):
        try:
            with urllib.request.urlopen(
                "https://huggingface.co/" + repo + filename, timeout=90
            ) as r:
                data = r.read()
            if sha256(data).hexdigest() != expected:
                raise ValueError("Model checksum mismatch")
            dest.write_bytes(data)
            break
        except Exception:
            if attempt == 3:
                raise
            time.sleep(2**attempt)
