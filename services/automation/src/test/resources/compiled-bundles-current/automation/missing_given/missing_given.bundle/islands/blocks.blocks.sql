SELECT "order_block"."block_id", "customer_order"."substitute_agreed"
FROM "order_block"
    INNER JOIN "customer_order" ON "order_block"."order_number" = "customer_order"."order_number"
