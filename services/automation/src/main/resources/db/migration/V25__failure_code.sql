-- SPDX-License-Identifier: Apache-2.0

-- The code of an "error" that came from outside the service. The caller of a run reads the code and the service's own
-- sentence for it; "error" is for the operator. "(own text)": the text is the service's own, and the caller reads it whole.
-- NULL beside an error: nobody knows whose text it is, and the caller reads a general sentence.
ALTER TABLE automation.effects ADD COLUMN failure_code text;

-- A run that is open at the update has yet to write its result, and nobody knows whose text its errors have.
UPDATE automation.effects e SET failure_code = 'step-broken'
    FROM automation.runs r
    WHERE r.id = e.run_id AND r.sealed_at IS NULL AND e.error IS NOT NULL AND e.failure_code IS NULL;

-- "sends" now has "told" too, by the number of each send whose end is known: null when it never left, else why its answer
-- is lost.
