<!-- SPDX-License-Identifier: Apache-2.0 -->
# Chrono

Chrono grounds a supplied time span through `grounding.v1/Ground`. The basic
image runs the recognizer from `b3f1e040`. It reads explicit calendar years,
dates, month and quarter expressions, and supported relative expressions in
the supplied span. It uses the request's `reference_datetime`, timezone and
question context and discovers date columns and period tables from metadata.

## Scan

Phrase scanning is an optional capability of `grounding.v1`. Basic chrono's
`GetStatus` omits `capabilities["scan"]`, and its `Scan` RPC returns
`UNIMPLEMENTED`. The resolver sends spans it has already identified to `Ground`.
For example, a DATE span of `2025` in `Zobraz tržby za rok 2025` grounds to the
calendar year. A Czech parse that leaves `minulý měsíc` as an ordinary noun
phrase can leave it as a resolver gap.

The open corpus and its checks are documented in the
[grounding eval](../../eval/grounding/README.md).
