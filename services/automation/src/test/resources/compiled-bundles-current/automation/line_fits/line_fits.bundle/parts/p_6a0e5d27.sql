SELECT "t"."line_id", "stock"."item" AS "low", "stock"."quantity" AS "high"
FROM (SELECT "line_id", "quantity", "item"
        FROM "order_line") AS "t"
    INNER JOIN "stock" ON "t"."item" = "stock"."item"
