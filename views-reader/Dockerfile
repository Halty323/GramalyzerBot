# The views reader: exact view counts over Telegram's full API with the bot's own token (see reader.py).
FROM python:3.13-slim
RUN useradd --system --uid 10002 --home-dir /app reader && mkdir -p /app /data && chown reader /data
WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt
COPY reader.py login.py ./
USER reader
ENV PYTHONUNBUFFERED=1 READER_SESSION=/data/bot READER_PORT=8081
EXPOSE 8081
# the bot's MTProto session, so it stays signed in across restarts
VOLUME ["/data"]
HEALTHCHECK --interval=60s --timeout=5s --start-period=20s --retries=3 \
  CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8081/health', timeout=4)" || exit 1
CMD ["python", "reader.py"]
