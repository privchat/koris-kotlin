# koris-kotlin

A standalone Kotlin/Native client for Koris. Supports macOS ARM64 and Linux x64/ARM64. The SDK owns its msgtrans session and exposes coroutine-based operations without a Neton Framework dependency.

For local development, add `includeBuild("../koris-kotlin")` to the consuming project's settings and `implementation("org.privchat:koris-kotlin:0.1.0-SNAPSHOT")` to its Native dependencies. This coordinate is local and unpublished.

```kotlin
import koris.withKoris

suspend fun activePolicy(port: Int): String? =
    withKoris("staging", port) { client ->
        client.get("active-policy")
    }
```

Use plain connections only on loopback. For remote hosts use `withKorisTls` with a trusted CA and a token. Keep the scope open for the lifetime of registrations and subscriptions. Use Koris Binary 1 on both ends. The KV path is `/koris/v1/data/{namespace}/kv/{key}`. Verify the field and operation tables with `python3 tools/check-protocol.py ../koris-protocol`. See [the contract](SPEC.md).

## Verification

Build the Koris server and korisctl side by side at the revision pinned in the [workflow](.github/workflows/contract.yml). On macOS ARM64 run

```sh
./gradlew checkSdkDependencies linkDebugTestMacosArm64 compileKotlinLinuxX64 compileKotlinLinuxArm64
python3 -Bu tools/koris-interop.py ../../privchat/koris/target/debug/koris build/bin/macosArm64/debugTest/test.kexe
```

The runner starts isolated instances and checks real traffic, restart recovery, TLS and three-node failover. Running the Kotlin test binary alone skips live cases without fixture settings.

For the full binary contract, run `python3 tools/check-protocol.py /path/to/koris-protocol`.
Build `cargo build --locked --example interop` in koris-client and set
`KORIS_RUST_INTEROP` to the absolute path of its target/debug/examples/interop
before running the fixture. This additionally checks bidirectional KV reads and
authenticated TLS access to a release published by Kotlin.

Use `readSnapshot(pageSize = 128)` for a consistent KV view. For configuration,
use `configSnapshot(service)` or collect `configUpdates(service, cache, validate)`.
Only cache explicitly approved non-secret files in a private directory.

### Optional SPKI pinning

Keep CA and host verification enabled. Add leaf SPKI SHA-256 pins (standard Base64) during rotation.

```kotlin
val pins = SpkiPins(listOf(currentPin, nextPin))
withKorisTls("staging", host, 2379, rootsPem, pins, token) { client ->
    client.get("active-policy")
}
```

Distribute both roots and pins before changing certificates. After verifying every endpoint on fresh connections, remove the old root and pin. Restore both before rolling back.

### Planned maintenance

For nodes started with `--handoff-on-term`, enrol open clients from the same cluster and namespace once, before starting work.

```kotlin
val routes = KorisRoutes(clients.map { it.monitorMaintenance() })
val leader = routes.awaitLeader(timeoutMillis = 6000)
leader.put("policy", value)
```

Use each member's `state` to observe withdrawal. Select a surviving leader for new work. Discovery has a deadline and never resends a write. If the connection failed after sending a write, reconcile its key or revision first. Open a fresh client and rebuild the route set after the member rejoins. Watch subscriptions and leases require their own recovery.
