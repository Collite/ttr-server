SELECT "run", "block_id", "order_number", "route"
FROM (
  SELECT *
  FROM "earlier_verdict"
) AS "_ttrp_part"
