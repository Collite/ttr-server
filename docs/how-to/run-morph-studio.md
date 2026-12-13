# Run morph-studio

morph-studio is the editorial service for the Czech morphology lexicon (see
[understanding: morphology](../overview/understanding.md#morphology)). This page runs it on a laptop, brings up the
whole enrichment loop with the nlp front, and lists what a per-world deployment needs. Every setting is on the
[morph-studio unit page](../reference/units/morph-studio.md#configuration).

**One instance serves one world.** `MORPH_WORLD` is required and has no default; the service refuses to boot without
it. A world's queue, overlay and export are its own.

## Run it on a laptop

The recipe uses SQLite under `dist/morph-studio/` (the service creates the schema itself on SQLite) and writes the
overlay and exports under the same directory. No nlp front is needed.

1. Build the frontend once, if you want the UI (the API runs without it):

    ```bash
    just fe-install
    just fe-build
    ```

2. Start the service for a world. The recipe's default argument is `dfp`; pass your world:

    ```bash
    just run-morph-studio hartland_us
    ```

3. Check it worked:

    ```bash
    curl -s localhost:7290/readyz
    curl -s localhost:7290/v1/status
    ```

    The UI is on <http://localhost:7290/> when step 1 ran.

To work on the frontend with hot reload, keep the service running and start `just fe-dev` (vite on port 7291,
proxying `/v1` to port 7290).

## Run the whole enrichment loop

`services/morph-studio/docker-compose.gate7.yml` wires the loop in four containers: Postgres, the alembic migration,
morph-studio and the nlp front. The front misses a word and posts it to the studio, the studio writes the world's
overlay into a shared volume, and asks the front to reload. The stack uses the test world and the gazetteer fixtures
committed in the repo.

1. Compile the core snapshot and build the images (from the repo root):

    ```bash
    just morph-compile
    just fe-build
    docker build -t nlp:dev          -f services/nlp/Dockerfile .
    docker build -t morph-studio:dev -f services/morph-studio/Dockerfile .
    ```

2. Start the stack:

    ```bash
    docker compose -f services/morph-studio/docker-compose.gate7.yml up -d
    ```

    The ports are shifted so they do not collide with a local front: the front's gRPC is on 7371, its HTTP on 7370,
    the studio on 7390.

3. Run the loop test against the served stack:

    ```bash
    GATE7_FRONT=localhost:7371 GATE7_STUDIO=http://localhost:7390 \
      just test-py services/morph-studio -m component
    ```

    It walks one word through miss, spool, ingest, guesser, auto-validation, provisional overlay, re-lookup and
    verification, then runs the named acceptance cases and the export gate. Green means the loop works.

4. Open the UI on <http://localhost:7390/>. Stop the stack with
   `docker compose -f services/morph-studio/docker-compose.gate7.yml down`.

The stack does not publish its Postgres. The migration tests create and drop databases, so they use the studio-only
stack, which publishes Postgres on port 55433:

```bash
docker compose -f services/morph-studio/docker-compose.dev.yml up -d
MORPH_STUDIO_PG_URL=postgresql+psycopg://morph:morph@localhost:55433/morph_studio \
  just test-py services/morph-studio -m component
```

## Deploy it for a world

The repo ships the image `ghcr.io/collite/morph-studio` and no Helm chart. A deployment needs four things.

1. **A Postgres database and the schema.** The service never creates tables outside SQLite. Run the migration as a
   job before the service starts, with the same URL the service reads:

    ```bash
    MORPH_STUDIO_DB_URL=postgresql+psycopg://… alembic upgrade head
    ```

2. **Two mounts on the nlp front, never one directory.**

    | Path on the front | What it is | Who writes it | Mode |
    |---|---|---|---|
    | `/etc/nlp/morph` | the released `morph/v*` core snapshot | the release lane | read-only |
    | `/etc/nlp/overlay` | the world's live overlay | that world's studio (`MORPH_STUDIO_OVERLAY_DIR`) | read-only for the front, read-write for the studio |

    The core is a versioned artifact with identical bytes on every deployment of a tag; the overlay changes whenever
    a reviewer acts.

3. **Start order: the studio before the front.** The front loads its morph sources fail-all: one unreadable path and
   nothing loads, and every `morph: true` pipeline answers `FAILED_PRECONDITION`. The studio writes its overlay at
   boot, empty if need be, so start the front after the studio is healthy (in compose:
   `depends_on: {morph-studio: {condition: service_healthy}}`; in Kubernetes an init container or one tolerated
   restart).

4. **The front's morph settings** point at both mounts and at the studio's ingest endpoint:

    ```yaml
    morph:
      sources: [".../cs.morph.snap", ".../core-*.morph.part", ".../hartland_us.morph.overlay"]
      world: "hartland_us"
      queue:
        sink: "url:http://morph-studio:7290/v1/ingest"
        spool_dir: "/var/lib/nlp/morph-queue"
      worlds:
        hartland_us: { spans: false, retention_days: 90 }
    ```

    or the environment variables `NLP_MORPH_SOURCES`, `NLP_MORPH_WORLD`, `NLP_MORPH_QUEUE_SINK` and
    `NLP_MORPH_QUEUE_SPOOL_DIR` (see the [nlp unit page](../reference/units/nlp.md#configuration)). `spool_dir` makes
    the `url:` sink safe: a studio that is down costs latency, never a lost miss. Set `MORPH_STUDIO_FRONT_TARGET` to
    the front's gRPC `host:port` so the studio can call `ReloadPacks` after the overlay changes.

Both containers must own the directories they write. The images create and chown
`/var/lib/morph-studio/{overlay,export}` (studio) and `/var/lib/nlp/morph-queue` (front); Docker initialises an empty
named volume from the image's contents at that path, ownership included, so mount volumes at exactly those paths.

## Check it worked

- `GET /v1/status` on the studio answers `ready: true` with the world, the mode, entry and queue counts, and whether
  the LLM leg and provisional publishing are on.
- On the front, `GetStatus.morph_state` lists the snapshot version, the worlds and the content hash, with no
  `LM-MORPH-001` diagnostic.
- A word the front misses appears in the studio's queue (`GET /v1/queue`).
