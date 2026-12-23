FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY fetch.py .
RUN python fetch.py
COPY server.py .
USER 10001:10001
CMD ["uvicorn","server:app","--host","0.0.0.0","--port","8000","--no-access-log"]
