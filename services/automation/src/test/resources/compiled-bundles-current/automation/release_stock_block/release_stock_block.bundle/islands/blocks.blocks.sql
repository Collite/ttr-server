SELECT "block_id", "order_number", "state", "substitute_agreed"
FROM (SELECT "order_block"."block_id", "order_block"."order_number", "order_block"."block_type", "order_block"."state", "customer_order"."customer", "customer_order"."substitute_agreed"
        FROM "order_block"
            INNER JOIN "customer_order" ON "order_block"."order_number" = "customer_order"."order_number") AS "t"
WHERE "t"."block_type" = 'stock'
