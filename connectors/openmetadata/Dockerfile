# SPDX-License-Identifier: Apache-2.0
# Build from the repository root, matching the Python release lane.
# Our own Python base (the ghcr.io/collite copy of Docker's official image, kept by mirror-base-images.yml), pinned
# by digest, and exactly the packages of uv.lock: the image carries what the connector imports and nothing else.
ARG PYTHON_IMAGE=ghcr.io/collite/python:3.13-slim@sha256:81eb707aff3b0d9649a3db71767687342218b8f70d5b9edffb1d307ef0029025

FROM ${PYTHON_IMAGE} AS build
ENV UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_PYTHON_DOWNLOADS=never \
    UV_PROJECT_ENVIRONMENT=/app/.venv
RUN pip install --no-cache-dir uv==0.14.0
WORKDIR /build
COPY connectors/openmetadata/pyproject.toml connectors/openmetadata/uv.lock connectors/openmetadata/README.md ./
# The locked dependencies first (a layer that changes only with the lock), then the connector itself, not editable.
RUN uv sync --frozen --no-dev --no-install-project
COPY connectors/openmetadata/src ./src
RUN uv sync --frozen --no-dev --no-editable

FROM ${PYTHON_IMAGE}
# The runtime installs nothing: pip, its bundled wheel and the libraries vendored in it (older msgpack and urllib3,
# each with a known hole) leave the image. The connector's own packages are in /app/.venv.
RUN python -m pip uninstall --yes --quiet pip \
    && rm -rf /usr/local/lib/python3.13/ensurepip
# Deployed jobs run as uid and gid 1000 and mount the token for that group.
RUN groupadd --gid 1000 openmetadata \
    && useradd --uid 1000 --gid 1000 --create-home --shell /usr/sbin/nologin openmetadata
COPY --from=build --chown=openmetadata:openmetadata /app/.venv /app/.venv
ENV PATH=/app/.venv/bin:${PATH} \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1
USER openmetadata
WORKDIR /home/openmetadata
# The SDK must equal the OpenMetadata server it talks to (OpenMetadata's own rule for its Python SDK).
RUN python -c "from importlib.metadata import version; assert version('openmetadata-ingestion') == '2.0.6.0'"
ENTRYPOINT ["ttr-connect-openmetadata"]
