# Debug an automation run

Open a dry run of a deployment, evaluate it and see what it would do, without writing anything.
`scripts/debug-run.sh` opens a fresh dry run, evaluates it, polls until it finishes, prints a one-row preview of each
route and the authored "would" lines, and fetches the raw protocol. It never calls perform, connectors or close; the
run stays open for inspection.

## Prerequisites

- Linux or macOS with Bash and Python 3.10 or later (standard library only).
- The base URL of a running `automation` service, including any gateway prefix.
- A bearer token for a caller allowed to run the deployment, and a recipe and deployment the service serves
  (`GET /automation/` lists them).

## Steps

1. Put the bearer in the environment. The script reads it only from `AUTOMATION_BEARER`, never from an argument:

    ```bash
    export AUTOMATION_BEARER="<token from your usual login>"
    ```

2. From the repository root, run the walkthrough with the recipe, the deployment and the keys to evaluate:

    ```bash
    scripts/debug-run.sh https://automation.example.test release_order native_debug 123 456 \
      --as-of 2026-01-15T00:00:00Z --output ./au-debug-capture
    ```

    Positional keys form a `keys` port. A JSON number, boolean or object keeps its type; any other text is a
    string (quote a numeric-looking text key: `'"001"'`). With no keys the port is `{"none": true}`.

3. For a single-key, composite-key or event port, pass the whole port object instead of positional keys:

    ```bash
    scripts/debug-run.sh https://automation.example.test release_order native_debug --port '{"key":123}'
    ```

Options:

| Option | Meaning |
|---|---|
| `--as-of <instant>` | UTC instant or `now`; without it the program's as-of policy applies. |
| `--timeout <seconds>` | Deadline for the whole walkthrough, polling included (default 300). Requests are not retried. |
| `--output <dir>` | A new directory (its parent must exist) for the raw responses: `open.json`, `evaluate.json`, `status.json`, `route-<n>.json`, `protocol.json`. Created with mode 0700, files 0600. |

The captured files contain run data. Sanitize them before sharing or adding them as a test fixture.

## Check it worked

The script prints the run id, `Status: evaluated (dry run)`, one line per route with its row count and a preview row,
the unrouted count and up to ten "would" lines. It exits non-zero on a refused request or a run that failed, was
abandoned or is waiting. To look further, use the run id with the read routes:

```bash
curl -fsS -H "Authorization: Bearer $AUTOMATION_BEARER" \
  https://automation.example.test/automation/runs/<run-id>/batch
```

The script never follows redirects or server-provided URLs with the bearer.

## Test the script itself

`just test-automation-debug` runs the script's HTTP contract tests against mocked responses (no services, network or
Docker). CI runs the same suite in the `automation-debug` job.

## See also

- [Automation overview](../overview/automation.md)
- [automation unit reference](../reference/units/automation.md)
