# syntax=docker/dockerfile:1
# Export Worker Container
# Telegram message export service using Pyrogram

FROM python:3.11-slim AS wheels
WORKDIR /build
RUN apt-get update && apt-get install -y --no-install-recommends gcc \
    && rm -rf /var/lib/apt/lists/*
COPY requirements.txt .
RUN pip wheel --no-cache-dir --wheel-dir /wheels -r requirements.txt

FROM python:3.11-slim
LABEL project=telegram-cleaner
WORKDIR /app
COPY requirements.txt .
RUN --mount=type=bind,from=wheels,source=/wheels,target=/wheels \
    pip install --no-cache-dir --no-index --find-links=/wheels -r requirements.txt

# Copy application code
COPY . .
COPY --from=redis-scripts bot-api-slot.lua /app/redis/bot-api-slot.lua

# Create non-root user and necessary directories (including SQLite cache dir)
RUN groupadd -r -g 999 app && useradd -r -u 999 -g app app && \
    mkdir -p session logs /data/cache && chown -R app:app /app /data
USER app

# Set environment variables
ENV PYTHONUNBUFFERED=1
ENV LOG_LEVEL=INFO

# Health check
HEALTHCHECK --interval=15s --timeout=5s --retries=3 --start-period=10m \
    CMD python -c "import os,time; raise SystemExit(time.time() - os.stat('/tmp/tec-worker-heartbeat').st_mtime > 45)"

# Graceful shutdown
STOPSIGNAL SIGTERM

# Run worker
CMD ["sh", "-c", "umask 077 && exec python -u main.py"]
