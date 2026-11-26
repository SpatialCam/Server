# 임베딩 서비스 이미지. 가중치를 이미지에 포함한다(런타임 다운로드 없음, rag_design 10절).
# 모델 교체 = 같은 이름의 build arg 로 다시 빌드: EMBED_TEXT_MODEL=BAAI/bge-m3 docker compose build embedding
FROM python:3.12-slim

ARG TEXT_MODEL=intfloat/multilingual-e5-small
ARG CLIP_MODEL=Bingsu/clip-vit-base-patch32-ko
ARG TORCH_VERSION=2.14.1

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    HF_HOME=/models \
    HF_HUB_DISABLE_TELEMETRY=1 \
    EMBED_TEXT_MODEL=${TEXT_MODEL} \
    EMBED_CLIP_MODEL=${CLIP_MODEL}

WORKDIR /srv

# 1) 의존성 — CPU 전용 torch 휠(CUDA 휠은 수 GB 더 큼)
COPY requirements.txt .
RUN pip install "torch==${TORCH_VERSION}" --index-url https://download.pytorch.org/whl/cpu \
 && pip install -r requirements.txt

# 2) 가중치 — 모델 규칙(models.py)만 복사해서 받는다. 서비스 코드(main.py 등)를 고쳐도 이 층은 캐시된다.
COPY app/__init__.py app/config.py app/models.py app/download.py ./app/
RUN python -m app.download && chmod -R a+rX /models

# 3) 서비스 코드
COPY app ./app

# 런타임에는 허브에 접근하지 않는다: 구운 모델과 다른 EMBED_*_MODEL 을 주면 조용히 받지 않고 기동 시 로드 실패(/health 503).
ENV HF_HUB_OFFLINE=1 TRANSFORMERS_OFFLINE=1

RUN useradd --system --uid 10001 --no-create-home embed
USER embed

EXPOSE 8000
HEALTHCHECK --interval=10s --timeout=3s --start-period=120s --retries=3 \
  CMD python -c "import json,sys,urllib.request; sys.exit(0 if json.load(urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=2))['ready'] else 1)"

CMD ["uvicorn", "--factory", "app.main:create_app", "--host", "0.0.0.0", "--port", "8000", "--no-server-header"]
