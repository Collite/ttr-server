-- SPDX-License-Identifier: Apache-2.0

-- What becomes known of a run after it was sealed, such as the answer of a write that its deadline had given up on.
ALTER TABLE automation.run_protocol DROP CONSTRAINT run_protocol_section_check;
ALTER TABLE automation.run_protocol ADD CONSTRAINT run_protocol_section_check
    CHECK (section IN ('automation', 'islands', 'decision', 'actions', 'writes', 'people', 'turns', 'signals',
                       'receipts', 'request', 'step', 'result', 'addendum'));
