<!-- SPDX-License-Identifier: Apache-2.0 -->
# Changelog

## 0.3.0

- **The Tatrman Run node is removed.** It opened, evaluated, performed and closed runs through calls that the Automation
  Server no longer serves since its version 0.12.0. A workflow that still holds the node cannot run with this package:
  take the node out first.
- Tatrman Trigger and the credential are unchanged.

## 0.2.0

- Tatrman Trigger polls the Automation Server for closed runs. Existing workflows using its poll configuration keep their deployment and Since settings.
- The Trigger emits a run ID and protocol reference in `_tatrman`. It follows the Server’s list pagination and deduplicates runs across polls.
- D-142 removes webhook delivery. Update workflows that used webhook delivery to poll after a run closes.
