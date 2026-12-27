SELECT "p_c749649b"."block_id", "p_c749649b"."order_number", "p_c749649b"."state", "p_f0ee3d43"."route" AS "before"
FROM "p_c749649b"
    LEFT JOIN "p_f0ee3d43" ON "p_c749649b"."block_id" = "p_f0ee3d43"."block_id"
