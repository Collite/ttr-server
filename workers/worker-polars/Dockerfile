# Base images are ghcr.io/collite copies of the Docker official images (.github/workflows/mirror-base-images.yml).
FROM ghcr.io/collite/python:3.13-slim

ENV UV_PROJECT_ENVIRONMENT=/app/.venv
ENV PATH=/app/.venv/bin:$PATH

WORKDIR /app

RUN pip install --no-cache-dir uv==0.14.0

COPY workers/worker-polars/pyproject.toml workers/worker-polars/uv.lock workers/worker-polars/README.md /app/workers/worker-polars/
COPY shared /app/shared

WORKDIR /app/workers/worker-polars

# The source first: `uv sync` installs the worker itself, and without its source it installs an empty one.
COPY workers/worker-polars/src /app/workers/worker-polars/src

RUN uv sync --frozen --no-dev

COPY workers/worker-polars/conf /app/workers/worker-polars/conf

EXPOSE 7300 7301

# Not `uv run`: it compares file times, which change when an image is unpacked, and then builds the worker again with
# a build tool from PyPI at every start.
CMD ["python", "-m", "workers_polars.main"]
