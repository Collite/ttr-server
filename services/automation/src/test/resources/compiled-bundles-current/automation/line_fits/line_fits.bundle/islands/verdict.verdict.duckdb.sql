WITH s0 AS MATERIALIZED (
  SELECT p."line_id" AS k0
  FROM "p_928e114d" p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         (SELECT count(*) FROM "p_928e114d" r WHERE r."line_id" = p.k0) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c0 = 1 THEN (SELECT CAST(r."quantity" AS BIGINT) FROM "p_928e114d" r WHERE r."line_id" = p.k0 LIMIT 1) END AS c1,
         (p.c0 = 0) AS c2,
         (p.c0 > 1) AS c3,
         (SELECT count(*) FROM "p_6a0e5d27" r WHERE r."line_id" = p.k0) AS c4
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c4 = 1 THEN (SELECT CAST(r."low" AS BIGINT) FROM "p_6a0e5d27" r WHERE r."line_id" = p.k0 LIMIT 1) END AS c5,
         (p.c4 = 0) AS c6,
         (p.c4 > 1) AS c7,
         (SELECT count(*) FROM "p_6a0e5d27" r WHERE r."line_id" = p.k0) AS c8
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c8 = 1 THEN (SELECT CAST(r."high" AS BIGINT) FROM "p_6a0e5d27" r WHERE r."line_id" = p.k0 LIMIT 1) END AS c9,
         (p.c8 = 0) AS c10,
         (p.c8 > 1) AS c11,
         ((p.c1 < p.c5) IS TRUE) AS c12
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         ((p.c1 > p.c9) IS TRUE) AS c13
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         (CASE WHEN p.c12 THEN 1 ELSE 0 END + CASE WHEN p.c13 THEN 1 ELSE 0 END) AS c14
  FROM s5 p
),
s7 AS MATERIALIZED (
  SELECT p.*,
         (p.c14 = 0) AS c15,
         (p.c14 > 1) AS c16
  FROM s6 p
),
s8 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c2 OR p.c6 OR p.c10 THEN 'missing_input' WHEN p.c3 OR p.c7 OR p.c11 THEN 'two_rows' WHEN p.c15 THEN 'no_row' WHEN p.c16 THEN 'two_rows' END AS c17,
         CASE WHEN p.c2 OR p.c6 OR p.c10 THEN concat_ws(', ', CASE WHEN p.c2 THEN 'quantity' END, CASE WHEN p.c6 THEN 'low' END, CASE WHEN p.c10 THEN 'high' END) WHEN p.c3 OR p.c7 OR p.c11 THEN concat_ws(', ', CASE WHEN p.c3 THEN 'quantity' END, CASE WHEN p.c7 THEN 'low' END, CASE WHEN p.c11 THEN 'high' END) WHEN p.c15 THEN concat_ws(', ', CASE WHEN p.c15 THEN 'line_band' END) WHEN p.c16 THEN concat_ws(', ', CASE WHEN p.c16 THEN 'line_band' END) END AS c18,
         '{"bindings":[' || '' || '],"tables":[' || '{"table":"line_band","mode":"exclusive","rows":[' || CASE WHEN p.c12 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"quantity","test":"< low","actual":' || COALESCE(CAST(p.c1 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c13 THEN '{"row":2,"fired":true}' ELSE '{"row":2,"fired":false,"failed":{"column":"quantity","test":"> high","actual":' || COALESCE(CAST(p.c1 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c19
  FROM s7 p
),
s9 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c17 IS NULL THEN CASE WHEN p.c12 THEN 1 WHEN p.c13 THEN 2 ELSE 3 END END AS c20
  FROM s8 p
)
SELECT p.k0 AS "line_id",
       CASE p.c20 WHEN 1 THEN CAST('short' AS TEXT) WHEN 2 THEN CAST('over' AS TEXT) END AS route,
       CASE p.c20 WHEN 1 THEN CAST(COALESCE(CAST(p.c1 AS TEXT), '') || ' is under ' || COALESCE(CAST(p.c5 AS TEXT), '') || ' :true' AS TEXT) WHEN 2 THEN CAST(COALESCE(CAST(p.c1 AS TEXT), '') || ' is over ' || COALESCE(CAST(p.c9 AS TEXT), '') AS TEXT) END AS because,
       CASE p.c20 WHEN 2 THEN CAST(CAST(p.c1 - p.c9 AS BIGINT) AS BIGINT) END AS "too_many",
       p.c17 AS ttr_refused,
       p.c18 AS ttr_refused_names,
       p.c19 AS ttr_explain
FROM s9 p
ORDER BY p.k0
