# DocWH operator authentication

The Pipeline operator client uses this adapter to resolve bearer identities and realm roles. Pipeline
owns role checks, mart visibility and service-token handling.

Signed mode is the default. It requires an RSA signing key, an RS256 signature and a future expiry.
When the caller configures an issuer or audience, the token must match those values. An unavailable
verifier or signing key refuses the bearer. Fixture mode decodes local test bearers and checks their
expiry when supplied; it must be chosen explicitly with `verifySignature = false`. Keep fixture mode
confined to local tests. `CallerIdentity.toString()` redacts the bearer.

The adapter uses the Server catalog's Kotlinx JSON dependency and the JDK's HTTP and crypto APIs.
Run the module's synthetic RSA and loopback JWKS checks from the repository root.

```sh
./gradlew :shared:libs:kotlin:docwh-operator-auth:test :shared:libs:kotlin:docwh-operator-auth:ktlintCheck
```

No service uses the adapter yet.
