WITH s0 AS MATERIALIZED (
  SELECT p."block_id" AS k0
  FROM "p_4f798033" p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         (SELECT count(*) FROM "p_4f798033" r WHERE r."block_id" = p.k0) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c0 = 1 THEN (SELECT CAST(r."state" AS TEXT) FROM "p_4f798033" r WHERE r."block_id" = p.k0 LIMIT 1) END AS c1,
         (p.c0 = 0) AS c2,
         (p.c0 > 1) AS c3,
         (SELECT count(*) FROM "p_4f798033" r WHERE r."block_id" = p.k0) AS c4
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c4 = 1 THEN (SELECT CAST(r."order_number" AS BIGINT) FROM "p_4f798033" r WHERE r."block_id" = p.k0 LIMIT 1) END AS c5,
         (p.c4 = 0) AS c6,
         (p.c4 > 1) AS c7
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         ((p.c5 > CAST(0 AS BIGINT)) IS TRUE) AS c8,
         ((p.c1 = 'active') IS TRUE) AS c9,
         ((p.c5 > CAST(90000 AS BIGINT)) IS TRUE) AS c10,
         (chr(1) || chr(2) || chr(3) || chr(4) || chr(5) || chr(6) || chr(7) || chr(8) || chr(11) || chr(12) || chr(14) || chr(15) || chr(16) || chr(17) || chr(18) || chr(19) || chr(20) || chr(21) || chr(22) || chr(23) || chr(24) || chr(25) || chr(26) || chr(27) || chr(28) || chr(29) || chr(30) || chr(31)) AS c11,
         CASE WHEN p.c2 OR p.c6 THEN 'missing_input' WHEN p.c3 OR p.c7 THEN 'two_rows' END AS c12,
         CASE WHEN p.c2 OR p.c6 THEN concat_ws(', ', CASE WHEN p.c2 THEN 'state' END, CASE WHEN p.c6 THEN 'order_number' END) WHEN p.c3 OR p.c7 THEN concat_ws(', ', CASE WHEN p.c3 THEN 'state' END, CASE WHEN p.c7 THEN 'order_number' END) END AS c13
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         '{"bindings":[' || '' || '],"tables":[' || '{"table":"block_notices","mode":"all","rows":[' || CASE WHEN p.c8 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"order_number","test":"> 0","actual":' || COALESCE(CAST(p.c5 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c9 THEN '{"row":2,"fired":true}' ELSE '{"row":2,"fired":false,"failed":{"column":"state","test":"\"active\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c1, p.c11, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ',' || CASE WHEN p.c10 THEN '{"row":3,"fired":true}' ELSE '{"row":3,"fired":false,"failed":{"column":"order_number","test":"> 90000","actual":' || COALESCE(CAST(p.c5 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c14
  FROM s4 p
)
SELECT p.k0 AS "block_id",
       CASE CASE WHEN p.c12 IS NOT NULL THEN NULL WHEN r.n = 0 THEN 4 ELSE r.n END WHEN 1 THEN CAST('desk' AS TEXT) WHEN 2 THEN CAST('warehouse' AS TEXT) WHEN 3 THEN CAST('export' AS TEXT) END AS route,
       CASE CASE WHEN p.c12 IS NOT NULL THEN NULL WHEN r.n = 0 THEN 4 ELSE r.n END WHEN 1 THEN CAST('order ' || COALESCE(CAST(p.c5 AS TEXT), '') || ' is held' AS TEXT) WHEN 2 THEN CAST('the block is active' AS TEXT) WHEN 3 THEN CAST('an export order' AS TEXT) END AS because,
       CASE CASE WHEN p.c12 IS NOT NULL THEN NULL WHEN r.n = 0 THEN 4 ELSE r.n END WHEN 2 THEN CAST(TRUE AS BOOLEAN) END AS "urgent",
       p.c12 AS ttr_refused,
       p.c13 AS ttr_refused_names,
       p.c14 AS ttr_explain
FROM s5 p JOIN (VALUES (0), (1), (2), (3)) AS r(n) ON CASE WHEN p.c12 IS NOT NULL THEN r.n = 0 ELSE CASE r.n WHEN 0 THEN NOT (p.c8 OR p.c9 OR p.c10) WHEN 1 THEN p.c8 WHEN 2 THEN p.c9 WHEN 3 THEN p.c10 END END
ORDER BY p.k0, r.n
