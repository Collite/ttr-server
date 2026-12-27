SELECT "p_c749649b"."block_id", "p_c749649b"."order_number", "p_c749649b"."state", "p_517c7e1f"."route" AS "before"
FROM "p_c749649b"
    LEFT JOIN "p_517c7e1f" ON "p_c749649b"."block_id" = "p_517c7e1f"."block_id"
