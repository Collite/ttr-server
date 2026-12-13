module: polars
image: ghcr.io/collite/worker-polars     # Python image (Dockerfile), not Jib
ports: { http: 7300, grpc: 7301 }
needs:
  pg-database: null
  seaweed-bucket: null
  keycloak: null
  downstream: []
wave: 2    # worker (dispatch calls it)
externally-exposed: null
