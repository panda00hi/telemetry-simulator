# FieldLab development guidelines

- This is an independent project. Do not add dependencies on the PHM repository or its databases.
- Java 21 and Spring Boot monolith; controllers call managers, constructor injection via Lombok. Transfer models use records; no DDD scaffolding or FQCN in method bodies.
- Static HTML/CSS/JavaScript UI, no required frontend build toolchain.
- HTTP routes use /api/v1, GET for reads, POST + JSON for writes; no path variables.
- Keep target project differences in HTTP mapping and explicit packet encoding. Never infer timestamp units by magnitude.
- PHM raw protocol uses microsecond business times, channel-major matrices, continuous DAQ intervals and explicit PLC timestamps. Do not generate algorithm health states from raw simulated values.
- Secrets must not enter localStorage, exported profiles, logs or Git. Default bind is loopback only.
- Preserve user edits. Run meaningful protocol, scheduling and network tests for changes to the sending path.
- README is usage/navigation, docs contains current contracts, reviews contains handoff and verification evidence.
- Final handoff includes scope, changes, compatibility, docs, actual validation and remaining limitations.
