FROM python:3.12.9-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

RUN addgroup --system simulator && adduser --system --ingroup simulator simulator
COPY --chown=simulator:simulator app.py .
USER simulator

EXPOSE 8000

# State is in memory; exactly one worker is required for consistent idempotency.
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8000", "--workers", "1"]
