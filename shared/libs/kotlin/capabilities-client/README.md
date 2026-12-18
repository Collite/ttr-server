# capabilities-client

Registers a service with a capabilities registry over HTTP (register, then heartbeat; it never blocks start-up) and reads the registry back through a cached client.

Documentation: [capabilities-client](../../../../docs/reference/libraries.md#capabilities-client)

### Registration recovery

Call `startupRegisterRecovering(capability, endpoint)` to opt in to recovery.
The default heartbeat interval is 30 seconds.

After startup registration, a heartbeat HTTP 404 resubmits the startup
capability. A successful response supplies the ID for subsequent heartbeats.
If resubmission fails, the next heartbeat uses the old ID. Another HTTP 404
triggers another resubmission.

Existing `startupRegister` callers keep their original retry behavior. After a
404, they continue sending heartbeats with the current ID. Keep the returned
handle and call `shutdown()` when stopping the client.

Run `./gradlew :shared:libs:kotlin:capabilities-client:test` from the repository root.
Tests use simulated registry responses. Deployment verification remains separate.
