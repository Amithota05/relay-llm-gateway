"""Internal-only CPU inference service. Both model revisions are pinned in fetch.py."""

import math
import os
from pathlib import Path
import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer
from fastapi import FastAPI, Response, HTTPException
from pydantic import BaseModel, Field

app = FastAPI(docs_url=None, redoc_url=None)
root = Path(os.getenv("MODELS", "models"))


class Model:
    def __init__(self, prefix, filename):
        options = ort.SessionOptions()
        options.intra_op_num_threads = 1
        options.inter_op_num_threads = 1
        self.session = ort.InferenceSession(
            str(root / (prefix + filename)), options, providers=["CPUExecutionProvider"]
        )
        self.tokenizer = Tokenizer.from_file(str(root / (prefix + "tokenizer.json")))
        self.tokenizer.no_truncation()
        self.tokenizer.no_padding()

    def run(self, text, pair=None):
        enc = self.tokenizer.encode(text, pair)
        if len(enc.ids) > 512:
            raise HTTPException(422, "Too long for semantic matching")
        inputs = {
            "input_ids": enc.ids,
            "attention_mask": enc.attention_mask,
            "token_type_ids": enc.type_ids,
        }
        return self.session.run(
            None,
            {
                x.name: np.array([inputs[x.name]], dtype=np.int64)
                for x in self.session.get_inputs()
            },
        )[0]


encoder = Model("", "model_quantized.onnx")
cross = Model("cross-", "model_quint8_avx2.onnx")


class Prompt(BaseModel):
    text: str = Field(min_length=1, max_length=4096)


class Pair(Prompt):
    other: str = Field(min_length=1, max_length=4096)


@app.get("/ready")
def ready():
    return {"ready": True}


@app.post("/embed")
def embed(body: Prompt):
    cls = encoder.run(body.text)[0, 0]
    return Response(
        (cls / np.linalg.norm(cls)).astype("<f4").tobytes(),
        media_type="application/octet-stream",
    )


@app.post("/verify")
def verify(body: Pair):
    logit = float(cross.run(body.text, body.other)[0, 0])
    return 1 / (1 + math.exp(-logit))
