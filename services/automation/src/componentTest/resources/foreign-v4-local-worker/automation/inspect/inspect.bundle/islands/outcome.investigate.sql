SELECT *
FROM (SELECT "_ttrp_mat_readings_rows"."reading_id", "_ttrp_mat_readings_rows"."sampled", "_ttrp_mat_readings_rows"."expected", "_ttrp_mat_score_results"."ratio", CASE WHEN "_ttrp_mat_score_results"."ratio" > 0.65 THEN 'investigate' ELSE 'accept' END AS "route"
        FROM "_ttrp_mat_readings_rows"
            LEFT JOIN "_ttrp_mat_score_results" ON "_ttrp_mat_readings_rows"."reading_id" = "_ttrp_mat_score_results"."reading_id") AS "t"
WHERE "t"."route" = 'investigate'
