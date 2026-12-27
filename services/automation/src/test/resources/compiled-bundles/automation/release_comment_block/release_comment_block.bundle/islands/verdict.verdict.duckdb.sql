WITH s0 AS MATERIALIZED (
  SELECT p."block_id" AS k0
  FROM "p_1897a3c3" p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         (SELECT count(*) FROM "p_1897a3c3" r WHERE r."block_id" = p.k0) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c0 = 1 THEN (SELECT CAST(r."state" AS TEXT) FROM "p_1897a3c3" r WHERE r."block_id" = p.k0 LIMIT 1) END AS c1,
         (p.c0 = 0) AS c2,
         (p.c0 > 1) AS c3
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         CAST(p.c1 AS TEXT) AS c4
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         ((p.c4 = 'active') IS TRUE) AS c5,
         ((p.c4 = 'removed' OR p.c4 = 'expired') IS TRUE) AS c6,
         ((p.c4 IS NULL) IS TRUE) AS c7
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         (CASE WHEN p.c5 THEN 1 ELSE 0 END + CASE WHEN p.c6 THEN 1 ELSE 0 END + CASE WHEN p.c7 THEN 1 ELSE 0 END) AS c8
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         (p.c8 > 1) AS c9,
         (chr(1) || chr(2) || chr(3) || chr(4) || chr(5) || chr(6) || chr(7) || chr(8) || chr(11) || chr(12) || chr(14) || chr(15) || chr(16) || chr(17) || chr(18) || chr(19) || chr(20) || chr(21) || chr(22) || chr(23) || chr(24) || chr(25) || chr(26) || chr(27) || chr(28) || chr(29) || chr(30) || chr(31)) AS c10,
         CASE WHEN p.c5 THEN 1 WHEN p.c6 THEN 2 WHEN p.c7 THEN 3 ELSE 4 END AS c11
  FROM s5 p
),
s7 AS MATERIALIZED (
  SELECT p.*,
         CASE p.c11 WHEN 1 THEN CAST('active' AS TEXT) WHEN 2 THEN CAST('not_active' AS TEXT) WHEN 3 THEN CAST('hand_over' AS TEXT) WHEN 4 THEN CAST('hand_over' AS TEXT) END AS c12,
         CASE p.c11 WHEN 1 THEN CAST('the block is active' AS TEXT) WHEN 2 THEN CAST('the block is already ' || COALESCE(p.c4, '') AS TEXT) WHEN 3 THEN CAST('the block has no state' AS TEXT) WHEN 4 THEN CAST('the block is in the state ' || COALESCE(p.c4, '') || ', which no rule covers' AS TEXT) END AS c13,
         (SELECT count(*) FROM "typing" r WHERE r."block_id" = p.k0) AS c14,
         (SELECT CASE WHEN count(*) FILTER (WHERE NOT m.t) > 0 THEN FALSE WHEN count(*) FILTER (WHERE m.t IS NULL) > 0 THEN NULL ELSE TRUE END FROM (SELECT CAST((COALESCE(CAST(r."remark_type" AS TEXT), 'unknown') IN ('release_now', 'no_request')) AS BOOLEAN) AS t FROM "typing" r WHERE r."block_id" = p.k0) m) AS c15,
         (SELECT CASE WHEN count(*) FILTER (WHERE m.t) > 0 THEN TRUE WHEN count(*) FILTER (WHERE m.t IS NULL) > 0 THEN NULL ELSE FALSE END FROM (SELECT CAST((COALESCE(CAST(r."remark_type" AS TEXT), 'unknown') = 'hold') AS BOOLEAN) AS t FROM "typing" r WHERE r."block_id" = p.k0) m) AS c16,
         (SELECT CASE WHEN count(*) FILTER (WHERE m.t) > 0 THEN TRUE WHEN count(*) FILTER (WHERE m.t IS NULL) > 0 THEN NULL ELSE FALSE END FROM (SELECT CAST((COALESCE(CAST(r."remark_type" AS TEXT), 'unknown') = 'unknown') AS BOOLEAN) AS t FROM "typing" r WHERE r."block_id" = p.k0) m) AS c17
  FROM s6 p
),
s8 AS MATERIALIZED (
  SELECT p.*,
         ((p.c12 = 'not_active') IS TRUE) AS c18,
         ((p.c12 = 'hand_over') IS TRUE) AS c19,
         ((p.c15 = TRUE) IS TRUE) AS c20,
         ((p.c16 = TRUE) IS TRUE) AS c21,
         ((p.c12 = 'active') IS TRUE) AND ((p.c17 = TRUE) IS TRUE) AS c22,
         CASE WHEN p.c2 THEN 'missing_input' WHEN p.c3 THEN 'two_rows' WHEN p.c9 THEN 'two_rows' END AS c23,
         CASE WHEN p.c2 THEN concat_ws(', ', CASE WHEN p.c2 THEN 'state' END) WHEN p.c3 THEN concat_ws(', ', CASE WHEN p.c3 THEN 'state' END) WHEN p.c9 THEN concat_ws(', ', CASE WHEN p.c9 THEN 'block' END) END AS c24
  FROM s7 p
),
s9 AS MATERIALIZED (
  SELECT p.*,
         '{"bindings":[' || '{"name":"block","value":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c12, p.c10, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}' || ',' || '{"name":"n","value":' || COALESCE(CAST(p.c14 AS TEXT), 'null') || '}' || ',' || '{"name":"harmless","value":' || COALESCE(CAST(p.c15 AS TEXT), 'null') || '}' || ',' || '{"name":"asks_wait","value":' || COALESCE(CAST(p.c16 AS TEXT), 'null') || '}' || ',' || '{"name":"untyped","value":' || COALESCE(CAST(p.c17 AS TEXT), 'null') || '}' || '],"tables":[' || '{"table":"block","mode":"exclusive","rows":[' || CASE WHEN p.c5 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"state","test":"\"active\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c4, p.c10, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ',' || CASE WHEN p.c6 THEN '{"row":2,"fired":true}' ELSE '{"row":2,"fired":false,"failed":{"column":"state","test":"\"removed\", \"expired\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c4, p.c10, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ',' || CASE WHEN p.c7 THEN '{"row":3,"fired":true}' ELSE '{"row":3,"fired":false,"failed":{"column":"state","test":"null","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c4, p.c10, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ']}' || ',' || '{"table":"comment_block","mode":"first","rows":[' || CASE WHEN p.c18 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"block","test":"\"not_active\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c12, p.c10, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ',' || CASE WHEN p.c19 AND (p.c18) THEN '{"row":2,"fired":false}' WHEN p.c19 THEN '{"row":2,"fired":true}' ELSE '{"row":2,"fired":false,"failed":{"column":"block","test":"\"hand_over\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c12, p.c10, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ',' || CASE WHEN p.c20 AND (p.c18 OR p.c19) THEN '{"row":3,"fired":false}' WHEN p.c20 THEN '{"row":3,"fired":true}' ELSE '{"row":3,"fired":false,"failed":{"column":"harmless","test":"true","actual":' || COALESCE(CAST(p.c15 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c21 AND (p.c18 OR p.c19 OR p.c20) THEN '{"row":4,"fired":false}' WHEN p.c21 THEN '{"row":4,"fired":true}' ELSE '{"row":4,"fired":false,"failed":{"column":"asks_wait","test":"true","actual":' || COALESCE(CAST(p.c16 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c22 AND (p.c18 OR p.c19 OR p.c20 OR p.c21) THEN '{"row":5,"fired":false}' WHEN p.c22 THEN '{"row":5,"fired":true}' WHEN NOT ((p.c12 = 'active') IS TRUE) THEN '{"row":5,"fired":false,"failed":{"column":"block","test":"\"active\"","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c12, p.c10, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' ELSE '{"row":5,"fired":false,"failed":{"column":"untyped","test":"true","actual":' || COALESCE(CAST(p.c17 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c25,
         CASE WHEN p.c23 IS NULL THEN CASE WHEN p.c18 THEN 1 WHEN p.c19 THEN 2 WHEN p.c20 THEN 3 WHEN p.c21 THEN 4 WHEN p.c22 THEN 5 ELSE 6 END END AS c26
  FROM s8 p
)
SELECT p.k0 AS "block_id",
       CASE p.c26 WHEN 1 THEN CAST('not_active' AS TEXT) WHEN 2 THEN CAST('hand_over' AS TEXT) WHEN 3 THEN CAST('release' AS TEXT) WHEN 4 THEN CAST('keep' AS TEXT) WHEN 5 THEN CAST('hand_over' AS TEXT) WHEN 6 THEN CAST('hand_over' AS TEXT) END AS route,
       CASE p.c26 WHEN 1 THEN CAST(COALESCE(p.c13, '') AS TEXT) WHEN 2 THEN CAST(COALESCE(p.c13, '') AS TEXT) WHEN 3 THEN CAST(COALESCE(CAST(p.c14 AS TEXT), '') || ' remarks, none asks for a change' AS TEXT) WHEN 4 THEN CAST('the customer asks to wait' AS TEXT) WHEN 5 THEN CAST('a remark could not be read' AS TEXT) WHEN 6 THEN CAST('the customer asks for a change of the order' AS TEXT) END AS because,
       CASE p.c26 WHEN 5 THEN CAST(p.c14 AS BIGINT) WHEN 6 THEN CAST(p.c14 AS BIGINT) END AS "remarks_read",
       p.c23 AS ttr_refused,
       p.c24 AS ttr_refused_names,
       p.c25 AS ttr_explain
FROM s9 p
ORDER BY p.k0
