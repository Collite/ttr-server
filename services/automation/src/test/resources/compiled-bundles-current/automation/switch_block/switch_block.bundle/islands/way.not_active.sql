SELECT "block_id", "order_number", "state", "route", 'the block is gone' AS "verdict_reason"
FROM (SELECT "block_id", "order_number", "state", CASE WHEN "state" = 'active' THEN 'active' ELSE 'not_active' END AS "route"
        FROM "order_block") AS "t"
WHERE "route" = 'not_active'
