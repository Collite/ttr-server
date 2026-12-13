# worker-docproc

A stateless Python worker for deterministic document processing: it takes work items from a queue, runs one processor
kind on a document's units and loads the results back as annotations through an external document-warehouse API.

Documentation: [worker-docproc](../../docs/reference/units/worker-docproc.md)
