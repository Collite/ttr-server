# SPDX-License-Identifier: Apache-2.0
"""Main entry point for the nlp service (RG-P1.S1).

Runs the **gRPC server (the service contract)** and the **FastAPI REST mirror
(dev/health only)** on one asyncio loop. Logging root config lives in
`nlp_service/__init__.py` so it also fires when uvicorn imports the ASGI app
directly.
"""

from __future__ import annotations

import asyncio
import logging

import uvicorn

from nlp_service.api.grpc_server import serve_grpc
from nlp_service.api.routes import app as app
from nlp_service.api.routes import create_app
from nlp_service.config import load_config
from nlp_service.morph_state import MorphSnapshot
from nlp_service.packs_state import PackState

logger = logging.getLogger("nlp-service")

async def _run() -> None:
    config = load_config()

    packs = PackState(config)
    morph = MorphSnapshot(config)
    uvicorn_config = uvicorn.Config(
        create_app(config=config, snapshots=(packs, morph)),
        host=config.service.host,
        port=config.service.port,
        log_level=config.log_level.lower(),
    )
    rest_server = uvicorn.Server(uvicorn_config)
    grpc_server = await serve_grpc(config, packs=packs, morph=morph)

    logger.info(
        "nlp up | gRPC :%d (contract) · REST :%d (dev/health mirror)",
        config.service.grpc_port,
        config.service.port,
    )
    try:
        await rest_server.serve()  # blocks until shutdown signal
    finally:
        await grpc_server.stop(grace=5)


if __name__ == "__main__":
    asyncio.run(_run())
