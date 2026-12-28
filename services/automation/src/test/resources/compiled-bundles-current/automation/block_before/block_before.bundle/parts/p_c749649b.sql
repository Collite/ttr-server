SELECT "block_id", "order_number", "block_type", "state"
FROM (
  SELECT *
  FROM "order_block"
) AS "_ttrp_part"
