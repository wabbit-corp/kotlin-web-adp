# Changelog

## Unreleased

- Add an initial ADP client with injected token-provider support, OData-capable Workforce Now reads, generic event submission/metadata helpers, and mock tests.
- Add full coverage for the public `ADP Payroll` sample-payload surface, including Payroll Output v1/v2 helpers, payroll-specific request headers, and wage-garnishment accessors.
- Add explicit `saveGender`, `saveEthnicity`, and `saveRace` helpers so the existing Skillmarket ADP integration can move onto the shared Kotlin client.
- Add compatibility support for client-credentials token requests that send `client_id` and `client_secret` in the form body instead of the Authorization header.
