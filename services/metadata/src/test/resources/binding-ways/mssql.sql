SELECT *
FROM (SELECT [o_id] AS [id], [o_note] AS [note]
        FROM [dbo].[t_sale]) AS [t]
WHERE [id] > 10
