WITH s0 AS MATERIALIZED (
  SELECT p."block_id" AS k0
  FROM "p_4f798033" p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         (SELECT count(*) FROM "wishes" r WHERE r."block_id" = p.k0) AS c0,
         (SELECT CASE WHEN count(*) FILTER (WHERE m.t) > 0 THEN TRUE WHEN count(*) FILTER (WHERE m.t IS NULL) > 0 THEN NULL ELSE FALSE END FROM (SELECT CAST((CAST(r."wish" AS TEXT) = 'cancel') AS BOOLEAN) AS t FROM "wishes" r WHERE r."block_id" = p.k0) m) AS c1
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         ((p.c1 = TRUE) IS TRUE) AS c2,
         CAST(NULL AS TEXT) AS c3,
         CAST(NULL AS TEXT) AS c4
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         '{"bindings":[' || '{"name":"n","value":' || COALESCE(CAST(p.c0 AS TEXT), 'null') || '}' || ',' || '{"name":"cancels","value":' || COALESCE(CAST(p.c1 AS TEXT), 'null') || '}' || '],"tables":[' || '{"table":"wished","mode":"first","rows":[' || CASE WHEN p.c2 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"cancels","test":"true","actual":' || COALESCE(CAST(p.c1 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c5,
         CASE WHEN p.c3 IS NULL THEN CASE WHEN p.c2 THEN 1 ELSE 2 END END AS c6
  FROM s2 p
)
SELECT p.k0 AS "block_id",
       CASE p.c6 WHEN 1 THEN CAST('keep' AS TEXT) WHEN 2 THEN CAST('hand_over' AS TEXT) END AS route,
       CASE p.c6 WHEN 1 THEN CAST('the customer cancels' AS TEXT) WHEN 2 THEN CAST(COALESCE(CAST(p.c0 AS TEXT), '') || ' wishes' AS TEXT) END AS because,
       p.c3 AS ttr_refused,
       p.c4 AS ttr_refused_names,
       p.c5 AS ttr_explain
FROM s3 p
ORDER BY p.k0
