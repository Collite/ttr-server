SELECT "t"."block_id", "order_remark"."remark"
FROM (SELECT "block_id", "order_number", "state"
        FROM "order_block") AS "t"
    INNER JOIN "order_remark" ON "t"."order_number" = "order_remark"."order_number"
