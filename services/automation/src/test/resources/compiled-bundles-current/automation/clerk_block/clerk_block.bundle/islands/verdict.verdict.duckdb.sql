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
         CAST(:clerk AS TEXT) AS c4
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         (p.c4 IS NULL) AS c5,
         CAST(:decided_from AS DATE) AS c6
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         (p.c6 IS NULL) AS c7,
         ((p.c1 = 'active') IS TRUE) AS c8
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         (CASE WHEN p.c8 THEN 1 ELSE 0 END) AS c9
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         (p.c9 > 1) AS c10,
         (chr(1) || chr(2) || chr(3) || chr(4) || chr(5) || chr(6) || chr(7) || chr(8) || chr(11) || chr(12) || chr(14) || chr(15) || chr(16) || chr(17) || chr(18) || chr(19) || chr(20) || chr(21) || chr(22) || chr(23) || chr(24) || chr(25) || chr(26) || chr(27) || chr(28) || chr(29) || chr(30) || chr(31)) AS c11
  FROM s5 p
),
s7 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c2 OR p.c5 OR p.c7 THEN 'missing_input' WHEN p.c3 THEN 'two_rows' WHEN p.c10 THEN 'two_rows' END AS c12,
         CASE WHEN p.c2 OR p.c5 OR p.c7 THEN concat_ws(', ', CASE WHEN p.c2 THEN 'state' END, CASE WHEN p.c5 THEN 'clerk' END, CASE WHEN p.c7 THEN 'since' END) WHEN p.c3 THEN concat_ws(', ', CASE WHEN p.c3 THEN 'state' END) WHEN p.c10 THEN concat_ws(', ', CASE WHEN p.c10 THEN 'clerk_state' END) END AS c13,
         '{"bindings":[' || '' || '],"tables":[' || '{"table":"clerk_state","mode":"exclusive","rows":[' || CASE WHEN p.c8 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"state","test":"\"active\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c1, p.c11, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ']}' || ']}' AS c14
  FROM s6 p
),
s8 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c12 IS NULL THEN CASE WHEN p.c8 THEN 1 ELSE 2 END END AS c15
  FROM s7 p
)
SELECT p.k0 AS "block_id",
       CASE p.c15 WHEN 1 THEN CAST('active' AS TEXT) WHEN 2 THEN CAST('not_active' AS TEXT) END AS route,
       CASE p.c15 WHEN 1 THEN CAST(COALESCE(p.c4, '') || ' since ' || COALESCE(CAST(p.c6 AS TEXT), '') AS TEXT) WHEN 2 THEN CAST('not for ' || COALESCE(p.c4, '') AS TEXT) END AS because,
       p.c12 AS ttr_refused,
       p.c13 AS ttr_refused_names,
       p.c14 AS ttr_explain
FROM s8 p
ORDER BY p.k0
