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

Use plain connections only on loopback. For remote hosts use `withKorisTls` with a trusted CA and a token. Keep the scope open for the lifetime of registrations and subscriptions. All data keys use the fixed prefix `/koris/v1/data` followed by the namespace. See [the contract](SPEC.md).

## Verification

Build the Koris server and korisctl side by side at the revision pinned in the [workflow](.github/workflows/contract.yml). On macOS ARM64 run

```sh
./gradlew checkSdkDependencies linkDebugTestMacosArm64 compileKotlinLinuxX64 compileKotlinLinuxArm64
python3 -Bu tools/koris-interop.py ../../privchat/koris/target/debug/koris build/bin/macosArm64/debugTest/test.kexe
```

The runner starts isolated instances and checks real traffic, restart recovery, TLS and three-node failover. Running the Kotlin test binary alone skips live cases without fixture settings.
