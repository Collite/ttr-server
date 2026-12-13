# worker-postgres

The PostgreSQL worker: it unparses a validated plan to PostgreSQL through translate, runs it over JDBC on a named
connection (optionally bound to a tenant for the database's row-level security) and streams Arrow IPC batches.

Documentation: [worker-postgres](../../docs/reference/units/worker-postgres.md)
