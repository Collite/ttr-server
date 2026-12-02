# Strict HTTPS test certificates

These are synthetic loopback fixtures. `probe-ca.pem` signs the server
certificate in `server.p12`, which has a single DNS SAN of `localhost`.
`other-ca.pem` is an unrelated CA. The CA subjects use reserved `.example.test`
names. The certificates are valid from 2020-01-01 to 2120-01-01 so the tests can use the
system clock. Both CA private keys were discarded after generating the fixtures.

`server.p12` contains the synthetic server key and certificate chain. Its public
test password is `loopback-test-only`.
