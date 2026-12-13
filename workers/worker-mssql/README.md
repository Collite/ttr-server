# worker-mssql

The Microsoft SQL Server worker: it unparses a validated plan to MSSQL through translate, runs it over JDBC on a
named connection and streams Arrow IPC batches.

Documentation: [worker-mssql](../../docs/reference/units/worker-mssql.md)
