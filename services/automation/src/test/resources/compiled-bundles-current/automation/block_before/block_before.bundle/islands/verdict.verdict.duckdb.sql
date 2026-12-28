WITH s0 AS MATERIALIZED (
  SELECT p."block_id" AS k0
  FROM (
  SELECT "p_c749649b"."block_id", "p_c749649b"."order_number", "p_c749649b"."state", "p_517c7e1f"."route" AS "before"
  FROM "p_c749649b"
      LEFT JOIN "p_517c7e1f" ON "p_c749649b"."block_id" = "p_517c7e1f"."block_id"
) p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         (SELECT count(*) FROM (
  SELECT "p_c749649b"."block_id", "p_c749649b"."order_number", "p_c749649b"."state", "p_517c7e1f"."route" AS "before"
  FROM "p_c749649b"
      LEFT JOIN "p_517c7e1f" ON "p_c749649b"."block_id" = "p_517c7e1f"."block_id"
) r WHERE r."block_id" = p.k0) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c0 = 1 THEN (SELECT CAST(r."state" AS TEXT) FROM (
  SELECT "p_c749649b"."block_id", "p_c749649b"."order_number", "p_c749649b"."state", "p_517c7e1f"."route" AS "before"
  FROM "p_c749649b"
      LEFT JOIN "p_517c7e1f" ON "p_c749649b"."block_id" = "p_517c7e1f"."block_id"
) r WHERE r."block_id" = p.k0 LIMIT 1) END AS c1,
         (p.c0 = 0) AS c2,
         (p.c0 > 1) AS c3
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         ((p.c1 = 'active') IS TRUE) AS c4,
         ((p.c1 = 'removed' OR p.c1 = 'expired') IS TRUE) AS c5,
         ((p.c1 IS NULL) IS TRUE) AS c6
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         (CASE WHEN p.c4 THEN 1 ELSE 0 END + CASE WHEN p.c5 THEN 1 ELSE 0 END + CASE WHEN p.c6 THEN 1 ELSE 0 END) AS c7
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         (p.c7 > 1) AS c8,
         (chr(1) || chr(2) || chr(3) || chr(4) || chr(5) || chr(6) || chr(7) || chr(8) || chr(11) || chr(12) || chr(14) || chr(15) || chr(16) || chr(17) || chr(18) || chr(19) || chr(20) || chr(21) || chr(22) || chr(23) || chr(24) || chr(25) || chr(26) || chr(27) || chr(28) || chr(29) || chr(30) || chr(31)) AS c9
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c2 THEN 'missing_input' WHEN p.c3 THEN 'two_rows' WHEN p.c8 THEN 'two_rows' END AS c10,
         CASE WHEN p.c2 THEN concat_ws(', ', CASE WHEN p.c2 THEN 'state' END) WHEN p.c3 THEN concat_ws(', ', CASE WHEN p.c3 THEN 'state' END) WHEN p.c8 THEN concat_ws(', ', CASE WHEN p.c8 THEN 'block_state' END) END AS c11,
         '{"bindings":[' || '' || '],"tables":[' || '{"table":"block_state","mode":"exclusive","rows":[' || CASE WHEN p.c4 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"state","test":"\"active\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c1, p.c9, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ',' || CASE WHEN p.c5 THEN '{"row":2,"fired":true}' ELSE '{"row":2,"fired":false,"failed":{"column":"state","test":"\"removed\", \"expired\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c1, p.c9, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ',' || CASE WHEN p.c6 THEN '{"row":3,"fired":true}' ELSE '{"row":3,"fired":false,"failed":{"column":"state","test":"null","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c1, p.c9, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ']}' || ']}' AS c12
  FROM s5 p
),
s7 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c10 IS NULL THEN CASE WHEN p.c4 THEN 1 WHEN p.c5 THEN 2 WHEN p.c6 THEN 3 ELSE 4 END END AS c13
  FROM s6 p
)
SELECT p.k0 AS "block_id",
       CASE p.c13 WHEN 1 THEN CAST('active' AS TEXT) WHEN 2 THEN CAST('not_active' AS TEXT) WHEN 3 THEN CAST('hand_over' AS TEXT) WHEN 4 THEN CAST('hand_over' AS TEXT) END AS route,
       CASE p.c13 WHEN 1 THEN CAST('the block is active' AS TEXT) WHEN 2 THEN CAST('the block is already ' || COALESCE(p.c1, '') AS TEXT) WHEN 3 THEN CAST('the block has no state' AS TEXT) WHEN 4 THEN CAST('the block is in the state ' || COALESCE(p.c1, '') || ', which no rule covers' AS TEXT) END AS because,
       p.c10 AS ttr_refused,
       p.c11 AS ttr_refused_names,
       p.c12 AS ttr_explain
FROM s7 p
ORDER BY p.k0
