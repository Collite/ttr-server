# Real AU runner fixture

The six `*.bundle/` directories are copied byte-for-byte from **ttr-demo master c62246e**
(PR #92, 2026-10-22), compiled with **b29d759 / 0.17.3-au.2**. They remain ordinary
external manifest-v3 bundles. `HartlandRunnerSpec` checks every executable file hash.
