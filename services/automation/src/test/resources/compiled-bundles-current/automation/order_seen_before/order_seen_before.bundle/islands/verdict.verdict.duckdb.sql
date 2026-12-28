WITH s0 AS MATERIALIZED (
  SELECT p."block_id" AS k0
  FROM "p_4f798033" p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         (SELECT count(*) FROM (
  SELECT "p_2d5a60b9"."block_id", "p_517c7e1f"."route"
  FROM "p_2d5a60b9"
      INNER JOIN "p_517c7e1f" ON "p_2d5a60b9"."order_number" = "p_517c7e1f"."order_number"
) r WHERE r."block_id" = p.k0) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         ((p.c0 = CAST(0 AS BIGINT)) IS TRUE) AS c1
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         (CASE WHEN p.c1 THEN 1 ELSE 0 END) AS c2
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         (p.c2 > 1) AS c3
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c3 THEN 'two_rows' END AS c4,
         CASE WHEN p.c3 THEN concat_ws(', ', CASE WHEN p.c3 THEN 'order_before' END) END AS c5,
         '{"bindings":[' || '{"name":"n","value":' || COALESCE(CAST(p.c0 AS TEXT), 'null') || '}' || '],"tables":[' || '{"table":"order_before","mode":"exclusive","rows":[' || CASE WHEN p.c1 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"n","test":"0","actual":' || COALESCE(CAST(p.c0 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c6
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c4 IS NULL THEN CASE WHEN p.c1 THEN 1 ELSE 2 END END AS c7
  FROM s5 p
)
SELECT p.k0 AS "block_id",
       CASE p.c7 WHEN 1 THEN CAST('first' AS TEXT) WHEN 2 THEN CAST('follow' AS TEXT) END AS route,
       CASE p.c7 WHEN 1 THEN CAST('nothing of the order was decided' AS TEXT) WHEN 2 THEN CAST(COALESCE(CAST(p.c0 AS TEXT), '') || ' of the order were decided' AS TEXT) END AS because,
       p.c4 AS ttr_refused,
       p.c5 AS ttr_refused_names,
       p.c6 AS ttr_explain
FROM s6 p
ORDER BY p.k0
