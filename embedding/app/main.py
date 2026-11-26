"""임베딩 서비스 HTTP API (rag_design 10절).

    GET  /health               {ready, text:{model, dim}, clip:{model, dim}}
    POST /v1/embed/text        {texts, kind: query|passage} -> {model, dim, vectors}
    POST /v1/embed/clip-text   {texts}                      -> {model, dim, vectors}
    POST /v1/embed/image       multipart image + boxes?     -> {model, dim, frame, crops}

모델은 기동 직후 백그라운드에서 로드한다. 로드 중에는 /health 가 200 + ready=false, embed 는 503 →
서버는 "아직 기동 중"과 "죽었음(연결 거부·로드 실패 503)"을 구분할 수 있다.
검색어·문장은 사생활 정보라 로그에 남기지 않는다(rag_design 12절). uvicorn access log 는 경로만 찍는다.

실행: uvicorn --factory app.main:create_app --host 0.0.0.0 --port 8000  (설정은 환경 변수, config.py)
"""

from __future__ import annotations

import json
import logging
import threading
from contextlib import asynccontextmanager
from typing import Annotated, Callable, Literal

from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field, field_validator

from .config import Settings
from .service import Box, Embedder, InvalidInput, decode_image

log = logging.getLogger("uvicorn.error")  # uvicorn 이 핸들러를 붙이는 로거


class TextRequest(BaseModel):
    texts: list[str] = Field(min_length=1)
    kind: Literal["query", "passage"]

    @field_validator("texts")
    @classmethod
    def _no_blank(cls, texts: list[str]) -> list[str]:
        for i, t in enumerate(texts):
            if not t.strip():
                raise ValueError(f"texts[{i}] is blank")
        return texts


class ClipTextRequest(BaseModel):
    texts: list[str] = Field(min_length=1)

    _no_blank = field_validator("texts")(TextRequest._no_blank.__func__)


class VectorsResponse(BaseModel):
    model: str
    dim: int
    vectors: list[list[float]]


class ImageResponse(BaseModel):
    model: str
    dim: int
    frame: list[float]
    crops: list[list[float]]


def default_loader(settings: Settings) -> Embedder:
    from . import models

    if settings.threads:
        import torch

        torch.set_num_threads(settings.threads)
    return Embedder(models.load_text(settings.text_model, settings.device),
                    models.load_clip(settings.clip_model, settings.device))


def parse_boxes(raw: str | None, limit: int) -> list[Box]:
    if raw is None or raw.strip() == "":
        return []
    try:
        data = json.loads(raw)
    except json.JSONDecodeError as e:
        raise InvalidInput("boxes must be JSON [[x, y, w, h], ...]") from e
    if not isinstance(data, list) or not all(
        isinstance(b, list) and len(b) == 4
        and all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in b)
        for b in data
    ):
        raise InvalidInput("boxes must be JSON [[x, y, w, h], ...]")
    if len(data) > limit:
        raise InvalidInput(f"at most {limit} boxes per request")
    return [tuple(float(v) for v in b) for b in data]  # type: ignore[misc]


def create_app(settings: Settings | None = None,
               loader: Callable[[Settings], Embedder] = default_loader) -> FastAPI:
    settings = settings or Settings.from_env()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        def load():
            try:
                app.state.embedder = loader(settings)
                log.info("models ready: text=%s clip=%s", settings.text_model, settings.clip_model)
            except Exception as e:  # 로드 실패는 /health 503 으로 드러낸다(컨테이너 unhealthy)
                log.exception("model load failed")
                app.state.load_error = f"{type(e).__name__}: {e}"
            finally:
                app.state.loaded.set()

        threading.Thread(target=load, name="model-loader", daemon=True).start()
        yield

    app = FastAPI(title="SpatialCam embedding service", lifespan=lifespan)
    app.state.settings = settings
    app.state.embedder = None
    app.state.load_error = None
    app.state.loaded = threading.Event()

    def embedder() -> Embedder:
        if app.state.embedder is None:
            raise HTTPException(503, "models failed to load" if app.state.load_error else "models are loading")
        return app.state.embedder

    def check_batch(n: int) -> None:
        if n > settings.max_batch:
            raise InvalidInput(f"at most {settings.max_batch} texts per request")

    @app.exception_handler(InvalidInput)
    async def _invalid(_: Request, e: InvalidInput):
        return JSONResponse(status_code=422, content={"detail": str(e)})

    @app.get("/health")
    def health():
        e: Embedder | None = app.state.embedder
        body = {
            "ready": e is not None,
            "text": {"model": settings.text_model, "dim": e.text_backend.dim if e else None},
            "clip": {"model": settings.clip_model, "dim": e.clip_backend.dim if e else None},
        }
        if app.state.load_error:
            body["error"] = app.state.load_error
            return JSONResponse(status_code=503, content=body)
        return body

    @app.post("/v1/embed/text", response_model=VectorsResponse)
    def embed_text(req: TextRequest):
        check_batch(len(req.texts))
        e = embedder()
        vectors = e.embed_text(req.texts, req.kind)
        return VectorsResponse(model=settings.text_model, dim=e.text_backend.dim, vectors=vectors.tolist())

    @app.post("/v1/embed/clip-text", response_model=VectorsResponse)
    def embed_clip_text(req: ClipTextRequest):
        check_batch(len(req.texts))
        e = embedder()
        vectors = e.embed_clip_text(req.texts)
        return VectorsResponse(model=settings.clip_model, dim=e.clip_backend.dim, vectors=vectors.tolist())

    @app.post("/v1/embed/image", response_model=ImageResponse)
    def embed_image(image: Annotated[UploadFile, File()], boxes: Annotated[str | None, Form()] = None):
        data = image.file.read(settings.max_image_bytes + 1)
        if len(data) > settings.max_image_bytes:
            raise HTTPException(413, f"image larger than {settings.max_image_bytes} bytes")
        parsed = parse_boxes(boxes, settings.max_batch)
        e = embedder()
        frame, crops = e.embed_image(decode_image(data), parsed)
        return ImageResponse(model=settings.clip_model, dim=e.clip_backend.dim,
                             frame=frame.tolist(), crops=crops.tolist())

    return app
