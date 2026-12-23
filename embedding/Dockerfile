# Ubuntu 24.04 provides Python 3.12. Use the same ABI to install and run wheels.
FROM ubuntu:24.04 AS runtime
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y --no-install-recommends \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
       ca-certificates python3 libgomp1 libstdc++6 \
    && ln -s /usr/bin/python3 /usr/local/bin/python \
    && python -c "import sys; assert sys.version_info[:2] == (3, 12)" \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app

# Keep pip, venv tooling and the model downloader outside the runtime image.
FROM runtime AS build
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends python3-venv \
    && python -m venv /tmp/build-env \
    && rm -rf /var/lib/apt/lists/*
COPY requirements.txt .
RUN /tmp/build-env/bin/python -m pip install --no-cache-dir --only-binary=:all: \
    --target /opt/packages -r requirements.txt
COPY fetch.py .
RUN python fetch.py

FROM runtime AS embedding
ENV PYTHONPATH=/opt/packages
COPY --from=build /opt/packages /opt/packages
COPY --from=build /app/models /app/models
COPY server.py .
USER 10001:10001
RUN python -c "import uvicorn; from server import ready; assert ready()['ready']"
CMD ["python", "-m", "uvicorn", "server:app", "--host", "0.0.0.0", "--port", "8000", "--no-access-log"]
