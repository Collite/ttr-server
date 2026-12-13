<!-- SPDX-License-Identifier: Apache-2.0 -->
# Superset over a Tatrman Server: the compose convenience

A local Superset 6.1.0 that reads through a Tatrman Server's Flight SQL edge, as the signed-in viewer, with two example
databases (`hartland_us`, `hartland_cz`). For trying the pairing out; not a production topology.

```bash
cp .env.example .env && docker compose up -d --build   # then http://localhost:8088
```

Documentation: [connect Superset](../../docs/how-to/connect-superset.md#try-it-locally-with-compose)
