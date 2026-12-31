SELECT *
FROM (SELECT "o_id" AS "id", "o_note" AS "note"
        FROM "t_sale") AS "t"
WHERE "id" > 10
