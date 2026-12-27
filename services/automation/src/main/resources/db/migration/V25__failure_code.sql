-- SPDX-License-Identifier: Apache-2.0

-- The code of an "error" that came from outside the service. The caller of a run reads the code and the service's own
-- sentence for it; "error" is for the operator. NULL: the text is the service's own, and the caller reads it whole.
ALTER TABLE automation.effects ADD COLUMN failure_code text;

-- "sends" now has "told" too, by the number of each send whose end is known: null when it never left, else why its answer
-- is lost.
