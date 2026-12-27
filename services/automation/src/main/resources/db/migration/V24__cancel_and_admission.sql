-- SPDX-License-Identifier: Apache-2.0

-- Who asked for a run's cancel, and who was admitted to the run, by which grant and under which settings.
ALTER TABLE automation.run_protocol DROP CONSTRAINT run_protocol_section_check;
ALTER TABLE automation.run_protocol ADD CONSTRAINT run_protocol_section_check
    CHECK (section IN ('automation', 'islands', 'decision', 'actions', 'writes', 'people', 'turns', 'signals',
                       'receipts', 'request', 'step', 'result', 'addendum', 'cancel', 'admission'));
