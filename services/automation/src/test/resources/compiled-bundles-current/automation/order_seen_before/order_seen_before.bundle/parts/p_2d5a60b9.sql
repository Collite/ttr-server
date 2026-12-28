SELECT "block_id", "order_number", "state"
FROM (
  SELECT "block_id", "order_number", "state"
  FROM "order_block"
) AS "_ttrp_part"
