WITH s0 AS MATERIALIZED (
  SELECT p."block_id" AS k0
  FROM "p_44630203" p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         (SELECT count(*) FROM "p_44630203" r WHERE r."block_id" = p.k0) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c0 = 1 THEN (SELECT CAST(r."substitute_agreed" AS BOOLEAN) FROM "p_44630203" r WHERE r."block_id" = p.k0 LIMIT 1) END AS c1,
         (p.c0 = 0) AS c2,
         (p.c0 > 1) AS c3,
         (SELECT count(*) FROM "p_0f7ec45e" r WHERE r."block_id" = p.k0) AS c4,
         (SELECT CASE WHEN count(*) FILTER (WHERE CAST(r."short_quantity" AS BIGINT) IS NULL) > 0 THEN NULL ELSE CAST(COALESCE(sum(CAST(r."short_quantity" AS BIGINT)), 0) AS BIGINT) END FROM "p_0f7ec45e" r WHERE r."block_id" = p.k0) AS c5
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         ((p.c4 = CAST(0 AS BIGINT)) IS TRUE) AS c6,
         ((p.c4 > CAST(0 AS BIGINT)) IS TRUE) AND ((p.c1 = TRUE) IS TRUE) AS c7,
         ((p.c4 > CAST(0 AS BIGINT)) IS TRUE) AND ((p.c1 = FALSE) IS TRUE) AS c8,
         ((p.c4 > CAST(0 AS BIGINT)) IS TRUE) AND ((p.c1 IS NULL) IS TRUE) AS c9
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         (CASE WHEN p.c6 THEN 1 ELSE 0 END + CASE WHEN p.c7 THEN 1 ELSE 0 END + CASE WHEN p.c8 THEN 1 ELSE 0 END + CASE WHEN p.c9 THEN 1 ELSE 0 END) AS c10
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         (p.c10 = 0) AS c11,
         (p.c10 > 1) AS c12
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c2 THEN 'missing_input' WHEN p.c3 THEN 'two_rows' WHEN p.c11 THEN 'no_row' WHEN p.c12 THEN 'two_rows' END AS c13,
         CASE WHEN p.c2 THEN concat_ws(', ', CASE WHEN p.c2 THEN 'substitute_agreed' END) WHEN p.c3 THEN concat_ws(', ', CASE WHEN p.c3 THEN 'substitute_agreed' END) WHEN p.c11 THEN concat_ws(', ', CASE WHEN p.c11 THEN 'goods_not_in_stock' END) WHEN p.c12 THEN concat_ws(', ', CASE WHEN p.c12 THEN 'goods_not_in_stock' END) END AS c14,
         '{"bindings":[' || '{"name":"n","value":' || COALESCE(CAST(p.c4 AS TEXT), 'null') || '}' || ',' || '{"name":"short","value":' || COALESCE(CAST(p.c5 AS TEXT), 'null') || '}' || '],"tables":[' || '{"table":"goods_not_in_stock","mode":"exclusive","rows":[' || CASE WHEN p.c6 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"n","test":"0","actual":' || COALESCE(CAST(p.c4 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c7 THEN '{"row":2,"fired":true}' WHEN NOT ((p.c4 > CAST(0 AS BIGINT)) IS TRUE) THEN '{"row":2,"fired":false,"failed":{"column":"n","test":"> 0","actual":' || COALESCE(CAST(p.c4 AS TEXT), 'null') || '}}' ELSE '{"row":2,"fired":false,"failed":{"column":"substitute_agreed","test":"true","actual":' || COALESCE(CAST(p.c1 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c8 THEN '{"row":3,"fired":true}' WHEN NOT ((p.c4 > CAST(0 AS BIGINT)) IS TRUE) THEN '{"row":3,"fired":false,"failed":{"column":"n","test":"> 0","actual":' || COALESCE(CAST(p.c4 AS TEXT), 'null') || '}}' ELSE '{"row":3,"fired":false,"failed":{"column":"substitute_agreed","test":"false","actual":' || COALESCE(CAST(p.c1 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c9 THEN '{"row":4,"fired":true}' WHEN NOT ((p.c4 > CAST(0 AS BIGINT)) IS TRUE) THEN '{"row":4,"fired":false,"failed":{"column":"n","test":"> 0","actual":' || COALESCE(CAST(p.c4 AS TEXT), 'null') || '}}' ELSE '{"row":4,"fired":false,"failed":{"column":"substitute_agreed","test":"null","actual":' || COALESCE(CAST(p.c1 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c15
  FROM s5 p
),
s7 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c13 IS NULL THEN CASE WHEN p.c6 THEN 1 WHEN p.c7 THEN 2 WHEN p.c8 THEN 3 WHEN p.c9 THEN 4 ELSE 5 END END AS c16
  FROM s6 p
)
SELECT p.k0 AS "block_id",
       CASE p.c16 WHEN 1 THEN CAST('release' AS TEXT) WHEN 2 THEN CAST('release' AS TEXT) WHEN 3 THEN CAST('hand_over' AS TEXT) WHEN 4 THEN CAST('hand_over' AS TEXT) END AS route,
       CASE p.c16 WHEN 1 THEN CAST('every line is in stock' AS TEXT) WHEN 2 THEN CAST('the customer agreed to a substitute' AS TEXT) WHEN 3 THEN CAST(COALESCE(CAST(p.c4 AS TEXT), '') || ' order lines are not in stock, ' || COALESCE(CAST(p.c5 AS TEXT), '') || ' pieces short' AS TEXT) WHEN 4 THEN CAST('nobody has asked the customer about a substitute' AS TEXT) END AS because,
       CASE p.c16 WHEN 3 THEN CAST(p.c4 AS BIGINT) WHEN 4 THEN CAST(p.c4 AS BIGINT) END AS "lines_missing",
       CASE p.c16 WHEN 3 THEN CAST(p.c5 AS BIGINT) END AS "pieces_short",
       p.c13 AS ttr_refused,
       p.c14 AS ttr_refused_names,
       p.c15 AS ttr_explain
FROM s7 p
ORDER BY p.k0
