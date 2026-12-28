WITH s0 AS MATERIALIZED (
  SELECT p."block_id" AS k0
  FROM "p_babd19fe" p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         CAST(:invoice_tolerance AS DECIMAL(12,2)) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         (p.c0 IS NULL) AS c1,
         (SELECT count(*) FROM "p_1d47624d" r WHERE r."block_id" = p.k0) AS c2,
         (SELECT CASE WHEN count(*) FILTER (WHERE CAST(r."open_amount" AS DECIMAL(12,2)) IS NULL) > 0 THEN NULL ELSE CAST(COALESCE(sum(CAST(r."open_amount" AS DECIMAL(12,2))), 0) AS DECIMAL(38,2)) END FROM "p_1d47624d" r WHERE r."block_id" = p.k0) AS c3
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         ((p.c2 = CAST(0 AS BIGINT)) IS TRUE) AS c4,
         ((p.c2 > CAST(0 AS BIGINT)) IS TRUE) AND ((p.c3 IS NULL) IS TRUE) AS c5,
         ((p.c2 > CAST(0 AS BIGINT)) IS TRUE) AND ((p.c3 < p.c0) IS TRUE) AS c6,
         CASE WHEN p.c1 THEN 'missing_input' END AS c7,
         CASE WHEN p.c1 THEN concat_ws(', ', CASE WHEN p.c1 THEN 'tolerance' END) END AS c8
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         '{"bindings":[' || '{"name":"n","value":' || COALESCE(CAST(p.c2 AS TEXT), 'null') || '}' || ',' || '{"name":"owed","value":' || COALESCE(CAST(p.c3 AS TEXT), 'null') || '}' || '],"tables":[' || '{"table":"overdue_invoice","mode":"first","rows":[' || CASE WHEN p.c4 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"n","test":"0","actual":' || COALESCE(CAST(p.c2 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c5 AND (p.c4) THEN '{"row":2,"fired":false}' WHEN p.c5 THEN '{"row":2,"fired":true}' WHEN NOT ((p.c2 > CAST(0 AS BIGINT)) IS TRUE) THEN '{"row":2,"fired":false,"failed":{"column":"n","test":"> 0","actual":' || COALESCE(CAST(p.c2 AS TEXT), 'null') || '}}' ELSE '{"row":2,"fired":false,"failed":{"column":"owed","test":"null","actual":' || COALESCE(CAST(p.c3 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c6 AND (p.c4 OR p.c5) THEN '{"row":3,"fired":false}' WHEN p.c6 THEN '{"row":3,"fired":true}' WHEN NOT ((p.c2 > CAST(0 AS BIGINT)) IS TRUE) THEN '{"row":3,"fired":false,"failed":{"column":"n","test":"> 0","actual":' || COALESCE(CAST(p.c2 AS TEXT), 'null') || '}}' ELSE '{"row":3,"fired":false,"failed":{"column":"owed","test":"< tolerance","actual":' || COALESCE(CAST(p.c3 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c9,
         CASE WHEN p.c7 IS NULL THEN CASE WHEN p.c4 THEN 1 WHEN p.c5 THEN 2 WHEN p.c6 THEN 3 ELSE 4 END END AS c10
  FROM s3 p
)
SELECT p.k0 AS "block_id",
       CASE p.c10 WHEN 1 THEN CAST('release' AS TEXT) WHEN 2 THEN CAST('keep' AS TEXT) WHEN 3 THEN CAST('release' AS TEXT) WHEN 4 THEN CAST('keep' AS TEXT) END AS route,
       CASE p.c10 WHEN 1 THEN CAST('no overdue invoice' AS TEXT) WHEN 2 THEN CAST(COALESCE(CAST(p.c2 AS TEXT), '') || ' overdue invoices, one of them without an amount' AS TEXT) WHEN 3 THEN CAST('owed ' || COALESCE(CAST(p.c3 AS TEXT), '') || ' is under the tolerance' AS TEXT) WHEN 4 THEN CAST(COALESCE(CAST(p.c2 AS TEXT), '') || ' overdue invoices, ' || COALESCE(CAST(p.c3 AS TEXT), '') || ' owed' AS TEXT) END AS because,
       CASE p.c10 WHEN 4 THEN CAST(p.c3 AS DECIMAL(38,2)) END AS "amount_owed",
       p.c7 AS ttr_refused,
       p.c8 AS ttr_refused_names,
       p.c9 AS ttr_explain
FROM s4 p
ORDER BY p.k0
