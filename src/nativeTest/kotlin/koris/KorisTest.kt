package koris

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import kotlinx.cinterop.*

@OptIn(ExperimentalForeignApi::class)
private fun getEnv(key: String) = platform.posix.getenv(key)?.toKString()

class KorisTest {
    @Test fun invalidPins() {
        for (pins in listOf(emptyList(), listOf(""), listOf("A".repeat(44)), listOf("!".repeat(44)))) {
            assertFailsWith<IllegalArgumentException> { SpkiPins(pins) }
        }
    }

    @Test fun invalidNamespace() = runBlocking<Unit> {
        assertFailsWith<IllegalArgumentException> { withKoris("../prod") {} }
    }

    @Test fun interop() = runBlocking<Unit> {
        if (getEnv("KORIS_DISPOSABLE") != "1") return@runBlocking
        val port = getEnv("KORIS_PORT")?.toInt() ?: return@runBlocking
        getEnv("KORIS_MODE")?.let { mode ->
            if (mode == "traffic") {
                val seconds = getEnv("KORIS_TRAFFIC_SECONDS")?.toInt() ?: 0
                require(seconds in 0..60)
                withTimeout(60000L + seconds * 8000L) { maintenanceTraffic(seconds) }
                return@runBlocking
            }
            if (mode == "lost") {
                withKoris("fault", port) { client ->
                    val failure = runCatching { client.put("kotlin", "once") }.exceptionOrNull()
                    assertNotNull(failure)
                    assertFalse(failure is KorisException || failure is CancellationException)
                    assertEquals(WriteFailure.OutcomeUnknown, WriteFailure.classify(failure))
                }
                println("KORIS_LOST_OK")
                return@runBlocking
            }
            if (mode == "paths") {
                withKoris("paths", port) { client ->
                    for (key in requireNotNull(getEnv("VALID_KEYS")).split('|')) {
                        assertEquals("rust", client.get(key))
                        client.put(key, "kotlin")
                    }
                    for (key in requireNotNull(getEnv("INVALID_KEYS")).split('|')) {
                        assertFailsWith<IllegalArgumentException> { client.put(key, "invalid") }
                        assertFailsWith<IllegalArgumentException> { withKoris(key, port) {} }
                    }
                    assertEquals("", client.get("blank"))
                    assertNull(client.get("absent"))
                    client.put("empty", "")
                }
                withTimeout(20000) { watchPressure(port) }
                println("KORIS_PATHS_OK")
                return@runBlocking
            }
            if (mode == "soak") { soak(port); return@runBlocking }
            withTimeout(25000) { exercise(mode, port) }
            return@runBlocking
        }
        withTimeout(45000) {
            withKoris("test", port) { writer ->
                withKoris("test", port) read@{ reader ->
                    val source = reader.config("orders")
                    val files = mapOf("orders.conf" to "limit = 5")
                    if (getEnv("KORIS_RESTART") != null) {
                        assertEquals("v3", source.currentRelease())
                        assertEquals(files, source.readRelease("v1"))
                        verifyAuth(writer, port)
                        println("KORIS_RESTART_OK")
                        return@read
                    }
                    if (getEnv("KORIS_RUST_INTEROP") != null) {
                        assertEquals("Rust → Kotlin", reader.get("from-rust"))
                        writer.put("from-kotlin", "Kotlin → Rust")
                        writer.put("empty", "")
                        val page = reader.readSnapshot(1)
                        assertEquals("Rust → Kotlin", page.entries["from-rust"])
                        assertEquals("Kotlin → Rust", page.entries["from-kotlin"])
                        assertEquals("", page.entries["empty"])
                        assertEquals(3, page.entries.size)
                    }
                    assertNull(reader.get("flag"))
                    assertTrue(writer.compareAndSet("flag", null, ""))
                    assertEquals("", reader.get("flag"))
                    assertFalse(writer.compareAndSet("flag", null, "stale"))
                    withTimeout(4000) {
                        reader.watch("flag").onEach {
                            if (reader.get("flag") == "") writer.put("flag", "on")
                        }.take(2).collect()
                    }
                    assertTrue(writer.compareAndSet("flag", "on", "off"))
                    assertTrue(writer.delete("flag"))
                    assertFalse(writer.delete("flag"))
                    assertNull(reader.get("flag"))
                    assertEquals(12, assertFailsWith<KorisException> {
                        reader.call("bad", buildJsonObject {})
                    }.code)
                    assertTrue(writer.publish("orders", null, "v1", files))
                    assertEquals("v1", source.currentRelease())
                    assertEquals(files, source.readRelease("v1"))
                    val initial=reader.configSnapshot("orders")
                    assertEquals(files,initial.files)
                    val path=requireNotNull(getEnv("KORIS_CACHE_PATH"))
                    val cache=SnapshotCache(path,initial.clusterId,"history1","test","orders","dev",files.keys)
                    assertNull(cache.load())
                    val observed=mutableListOf<String>()
                    withTimeout(6000) {
                        reader.configUpdates("orders",cache) { require(it.files.keys==files.keys) }
                            .take(1).collect { observed.add(it.release) }
                    }
                    assertEquals(listOf("v1"),observed)
                    assertEquals(initial.copy(cached=true),cache.load())
                    val otherHistory=SnapshotCache(path,initial.clusterId,"history2","test","orders","dev",files.keys)
                    assertFails { otherHistory.load() }
                    assertFalse(writer.publish("orders", null, "v2", files))
                    assertFalse(writer.publish("orders", "v1", "v1", files))
                    val key = "/koris/v1/data/test/config/orders/current".encoded()
                    val snap = reader.call("kv.range", buildJsonObject { put("key", key) })
                    val rev = snap.getValue("header").jsonObject.getValue("revision").jsonPrimitive.long
                    assertTrue(writer.publish("orders", "v1", "v2", mapOf("orders.conf" to "limit = 9")))
                    assertEquals("v2", source.currentRelease())
                    val active=reader.configSnapshot("orders")
                    cache.store(active)
                    assertFails { cache.store(initial) }
                    assertFails { cache.store(active.copy(release="other")) }
                    assertEquals(active.copy(cached=true),cache.load())
                    assertFails { cache.resetHistory("history2", initial) { _, _ -> error("denied") } }
                    assertEquals(active.copy(cached=true), cache.load())
                    val reset = cache.resetHistory("history2", initial) { old, baseline ->
                        require(old.revision == active.revision && baseline == initial)
                    }
                    assertEquals(initial.copy(cached=true), reset.load())
                    assertFails { cache.store(active) }
                    println("KORIS_CACHE_OK")
                    fun watchBody(start: Long) = buildJsonObject {
                        putJsonObject("create_request") {
                            put("key", key)
                            put("start_revision", start.toString())
                        }
                    }
                    val batch = reader.call("watch", watchBody(rev + 1))
                    assertEquals(1, batch.getValue("events").jsonArray.size)
                    writer.call("kv.compaction", buildJsonObject { put("revision", (rev + 1).toString()) })
                    val compacted = reader.call("watch", watchBody(rev))
                    assertTrue(compacted.getValue("canceled").jsonPrimitive.boolean)
                    // First emission is the initial subscription. The expired cursor must
                    // cause a second subscription, which must receive a subsequent write.
                    withTimeout(8000) {
                        var signals = 0
                        reader.invalidations("/koris/v1/data/test/config/orders/current", rev - 1)
                            .take(3).collect {
                                when (++signals) {
                                    2 -> {
                                        assertEquals("v2", source.currentRelease())
                                        assertTrue(writer.publish("orders", "v2", "v3", mapOf("orders.conf" to "limit = 12")))
                                    }
                                    3 -> assertEquals("v3", source.currentRelease())
                                }
                            }
                    }
                    // More than the per-session limit, cancelling each collection early.
                    repeat(40) { reader.changes("orders").first() }
                    println("KORIS_RESYNC_OK")
                    assertEquals("v3", source.currentRelease())
                    suspend fun addresses() = reader.addresses("orders")
                    withKoris("other", port) { other ->
                        assertFails { other.config("orders").currentRelease() }
                    }
                    assertTrue(addresses().isEmpty())
                    coroutineScope {
                        val started = CompletableDeferred<Unit>()
                        val active = launch {
                            writer.withRegistration("orders", "scoped", "127.0.0.3", 3) {
                                started.complete(Unit)
                                awaitCancellation()
                            }
                        }
                        started.await()
                        delay(4000)
                        assertEquals(1, addresses().size)
                        active.cancelAndJoin()
                        assertTrue(addresses().isEmpty())
                    }
                    val lease = writer.register("orders", "one", "127.0.0.1", 3)
                    assertEquals(1, addresses().size)
                    assertTrue(writer.renew(lease) > 0)
                    writer.revoke(lease)
                    assertTrue(addresses().isEmpty())
                    writer.register("orders", "two", "127.0.0.2", 2)
                    assertEquals(1, addresses().size)
                    withTimeout(12000) { while (addresses().isNotEmpty()) delay(150) }
                    verifySessions(reader, port)
                    println("KORIS_LIVE_OK")
                }
            }
        }
    }
}


private suspend fun verifyAuth(admin: KorisClient, port: Int) {
    val credentials = buildJsonObject {
        put("name", "root")
        put("password", requireNotNull(getEnv("KORIS_TEST_PASSWORD")))
    }
    admin.call("auth.role.add", buildJsonObject { put("name", "root") })
    admin.call("auth.user.add", credentials)
    admin.call("auth.user.grant", buildJsonObject { put("role", "root"); put("user", "root") })
    admin.call("auth.enable", buildJsonObject {})
    val denied = assertFailsWith<KorisException> { admin.config("orders").currentRelease() }
    assertEquals(3, denied.code) // The existing handler maps missing identity to USER_EMPTY.
    withKoris("test", port, "invalid-fixture-token") { client ->
        assertEquals(16, assertFailsWith<KorisException> { client.config("orders").currentRelease() }.code)
    }
    val token = admin.call("auth.authenticate", credentials).getValue("token").jsonPrimitive.content
    withKoris("test", port, token) { client ->
        assertEquals("v3", client.config("orders").currentRelease())
    }
}

private suspend fun exercise(mode: String, port: Int) {
    if (mode.startsWith("roll-")) {
        val roots = requireNotNull(getEnv("KORIS_CA")).encodeToByteArray()
        val pins = SpkiPins(requireNotNull(getEnv("KORIS_PINS")).split(','))
        suspend fun connect() = withKorisTls("rolling", "127.0.0.1", port, roots, pins) { client ->
            val status = client.call("maintenance.status", buildJsonObject {})
            val member = status.getValue("header").jsonObject.getValue("member_id").jsonPrimitive.content
            val leader = status["leader"]?.jsonPrimitive?.content ?: "0"
            println("KORIS_NODE $member $leader")
            if (mode == "roll-write") {
                val value = requireNotNull(getEnv("KORIS_STAGE"))
                assertTrue(member == leader && leader != "0")
                client.put("probe", value)
                assertEquals(value, client.get("probe"))
                println("KORIS_WRITE_OK")
            }
        }
        when (mode) {
            "roll-san" -> {
                val failure = assertFailsWith<neton.tls.TlsFailureException> { connect() }
                assertTrue(failure.duringHandshake)
                assertEquals(64, failure.verificationCode) // X509_V_ERR_IP_ADDRESS_MISMATCH
            }
            "roll-pin" -> {
                val failure = assertFailsWith<IllegalStateException> { connect() }
                assertEquals("Koris SPKI mismatch", failure.message)
            }
            else -> connect()
        }
        println("KORIS_ROLL_OK")
        return
    }
    if (mode == "tls" || mode == "rotation") {
        val host = requireNotNull(getEnv("KORIS_HOST"))
        val roots = requireNotNull(getEnv("KORIS_CA")).encodeToByteArray()
        val wrong = requireNotNull(getEnv("KORIS_WRONG_CA")).encodeToByteArray()
        suspend fun login(ca: ByteArray) = withKorisTls("test", host, port, ca) { client ->
            client.call("auth.authenticate", buildJsonObject {
                put("name", "root")
                put("password", requireNotNull(getEnv("KORIS_TEST_PASSWORD")))
            }).getValue("token").jsonPrimitive.content
        }
        val failure = assertFails { login(wrong) }
        assertFalse(failure is KorisException || failure is CancellationException)
        val token = login(roots)
        getEnv("KORIS_PINS")?.let { pins ->
            val denied = assertFailsWith<IllegalStateException> {
                val wrongPins = SpkiPins(listOf(requireNotNull(getEnv("KORIS_REJECT_PIN"))))
                withKorisTls("test", host, port, roots, wrongPins, token) { it.config("orders").currentRelease() }
            }
            assertEquals("Koris SPKI mismatch", denied.message)
            withKorisTls("test", host, port, roots, SpkiPins(pins.split(',')), token) {
                assertEquals(if (mode == "tls") "v3" else "v4", it.config("orders").currentRelease())
                println("KORIS_KOTLIN_PIN_OK")
            }
        }
        withKorisTls("test", host, port, roots, token) { client ->
            if (host != "127.0.0.1" && host != "::1") {
                val denied = assertFailsWith<KorisException> {
                    client.call("auth.disable", buildJsonObject {})
                }
                assertEquals(7, denied.code)
            }
            val source = client.config("orders")
            if (mode == "rotation") {
                assertEquals("v4", source.currentRelease())
                assertEquals("limit = 18", source.readRelease("v4")["orders.conf"])
                val stage = requireNotNull(getEnv("KORIS_STAGE"))
                assertTrue(client.get("rotation") != stage)
                withTimeout(5000) {
                    client.watch("rotation").onEach {
                        if (client.get("rotation") != stage) client.put("rotation", stage)
                    }.take(2).collect()
                }
                assertEquals(stage, client.get("rotation"))
                val lease = client.registerSession("rotation", "node", "127.0.0.1", 9)
                assertEquals(1, client.addresses("rotation").size)
                client.revoke(lease.leaseId)
                assertTrue(client.addresses("rotation").isEmpty())
                println("KORIS_ROTATION_OK")
                return@withKorisTls
            }
            assertEquals("v3", source.currentRelease())
            assertTrue(client.publish("orders", "v3", "v4", mapOf("orders.conf" to "limit = 18")))
            assertEquals("v4", source.currentRelease())
            val handle = client.registerPortableSession("portable", "tls", "127.0.0.1", 9)
            withKorisTls("other", host, port, roots, token) { other ->
                assertEquals(9, assertFailsWith<KorisException> { other.resumeSession(handle) }.code)
            }
            withKorisTls("test", host, port, roots, login(roots)) { other ->
                assertEquals(9, assertFailsWith<KorisException> { other.resumeSession(handle) }.code)
            }
            withKorisTls("test", host, port, roots, token) { successor ->
                val moved = successor.resumeSession(handle)
                assertEquals(handle.leaseId, moved.leaseId)
                delay(4100)
                assertEquals(1, successor.addresses("portable").size)
                successor.revoke(moved.leaseId)
                assertTrue(successor.addresses("portable").isEmpty())
                assertEquals(9, assertFailsWith<KorisException> { successor.resumeSession(moved) }.code)
            }
        }
        println("KORIS_TLS_OK")
        return
    }
    withKoris("cluster", port) { client ->
        val status = client.call("maintenance.status", buildJsonObject {})
        val id = status.getValue("header").jsonObject.getValue("member_id").jsonPrimitive.content
        val leader = status["leader"]?.jsonPrimitive?.content ?: "0"
        println("KORIS_NODE $id $leader")
        when (mode) {
            "status" -> return@withKoris
            "hold" -> {
                client.registerSession("failover", "old", "127.0.0.7", 6)
                assertEquals(1, client.addresses("failover").size)
                withKoris("cluster", port) { owner ->
                    val handle = owner.registerPortableSession("portable", "old", "127.0.0.9", 12)
                    println("KORIS_BOUND")
                    val peers = requireNotNull(getEnv("KORIS_PEERS")).split(",").map { it.toInt() }
                    val target = withTimeout(10000) {
                        var leaderPort: Int? = null
                        while (leaderPort == null) {
                            for (peer in peers) {
                                val elected = withKoris("cluster", peer) { probe ->
                                    val info = probe.call("maintenance.status", buildJsonObject {})
                                    info.getValue("header").jsonObject.getValue("member_id") == info["leader"]
                                }
                                if (elected) { leaderPort = peer; break }
                            }
                            if (leaderPort == null) delay(150)
                        }
                        leaderPort
                    }
                    withKoris("cluster", target) { one ->
                        withKoris("cluster", target) { two ->
                            val attempts = coroutineScope {
                                listOf(one, two).map { candidate ->
                                    async {
                                        try {
                                            candidate.resumeSession(handle)
                                        } catch (e: KorisException) {
                                            assertEquals(9, e.code)
                                            null
                                        }
                                    }
                                }.awaitAll()
                            }
                            assertEquals(handle.leaseId, attempts.filterNotNull().single().leaseId)
                            val winner = if (attempts.first() != null) one else two
                            assertEquals(1, winner.addresses("portable").size)
                            delay(5000)
                            val ttl = winner.call("lease.timetolive", buildJsonObject { put("ID", handle.leaseId.toString()) })
                            assertTrue(ttl.getValue("TTL").jsonPrimitive.long >= 8)
                            winner.revoke(handle.leaseId)
                            assertTrue(winner.addresses("portable").isEmpty())
                            println("KORIS_TRANSFER_OK")
                        }
                    }
                }
            }
            "create", "update" -> {
                if (mode == "update") {
                    client.registerSession("failover", "new", "127.0.0.8", 6)
                    delay(8500)
                    withTimeout(12000) {
                        while (client.addresses("failover").size != 1) delay(200)
                    }
                    val remaining = client.call("kv.range", buildJsonObject {
                        put("key", "/koris/v1/data/cluster/services/failover/new".encoded())
                    })
                    assertEquals(1, remaining.getValue("kvs").jsonArray.size)
                }
                assertEquals(id, leader)
                val next = if (mode == "create") "a" else "b"
                assertTrue(client.publish("catalog", if (mode == "create") null else "a",
                    next, mapOf("catalog.conf" to "value = \"$next\"")))
            }
            "read" -> {
                val result = client.call("kv.range", buildJsonObject {
                    put("key", "/koris/v1/data/cluster/config/catalog/current".encoded())
                    put("serializable", true)
                })
                assertEquals("b".encoded(), result.getValue("kvs").jsonArray.single()
                    .jsonObject.getValue("value").jsonPrimitive.content)
            }
            else -> error("unknown fixture mode")
        }
        println("KORIS_CLUSTER_OK")
    }
}

private suspend fun verifySessions(observer: KorisClient, port: Int) {
    suspend fun addresses() = observer.addresses("session")
    val first = withKoris("test", port) { client ->
        val session = client.registerSession("session", "a", "127.0.0.7", 4)
        assertEquals(6, assertFailsWith<KorisException> {
            client.registerSession("session", "b", "127.0.0.8", 4)
        }.code)
        assertEquals(9, assertFailsWith<KorisException> { observer.resumeSession(session) }.code)
        val key = "/koris/v1/data/test/config/session/current".encoded()
        val header = client.call("kv.range", buildJsonObject { put("key", key) }).getValue("header").jsonObject
        val start = header.getValue("revision").jsonPrimitive.long + 1
        client.connection.feed { _, id, events ->
            fun request(window: Int) = buildJsonObject {
                put("id", id)
                put("key", key)
                put("start_revision", start)
                put("coalesce_ms", window)
            }
            client.call("watch.subscribe", request(500))
            assertEquals(6, assertFailsWith<KorisException> { client.call("watch.subscribe", request(0)) }.code)
            delay(5200)
            assertEquals(1, addresses().size)
            repeat(3) { i ->
                assertTrue(client.publish("session", if (i == 0) null else "r$i", "r${i+1}", mapOf("a" to "b")))
            }
            val hint = withTimeout(3000) { events.receive() }
            assertTrue(hint.getValue("refresh").jsonPrimitive.boolean)
            assertEquals(3, hint.getValue("batches").jsonPrimitive.int)
            assertEquals("r3", client.config("session").currentRelease())
            client.call("watch.cancel", buildJsonObject { put("id", id) })
        }
        client.connection.feed(capacity = 8) { socket, id, events ->
            client.call("watch.subscribe", buildJsonObject {
                put("id", id)
                put("key", key)
                put("start_revision", start)
            }, socket)
            val releases = withTimeout(4000) {
                buildList {
                    while (size < 3) {
                        val batch = events.receive().getValue("events").jsonArray
                        for (item in batch) add(item.jsonObject.getValue("kv").jsonObject.getValue("value").jsonPrimitive.content)
                    }
                }
            }
            assertEquals(listOf("r1", "r2", "r3").map { it.encoded() }, releases)
            client.call("watch.cancel", buildJsonObject { put("id", id) }, socket)
        }
        client.connection.feed(capacity = 1) { socket, id, events ->
            client.call("watch.subscribe", buildJsonObject {
                put("id", id)
                put("key", key)
                put("start_revision", start)
            }, socket)
            repeat(3) { i ->
                assertTrue(client.publish("session", "r${i + 3}", "r${i + 4}", mapOf("a" to "b")))
                delay(100)
            }
            val files = mapOf("large.conf" to "x".repeat(192 * 1024))
            assertTrue(client.publish("large", null, "v1", files))
            delay(4600)
            assertEquals(1, addresses().size)
            events.receive()
            assertEquals(8, assertFailsWith<KorisException> { withTimeout(3000) { events.receive() } }.code)
            client.call("watch.cancel", buildJsonObject { put("id", id) }, socket)
        }
        session
    }
    delay(300)
    assertEquals(1, addresses().size)
    val second = withKoris("test", port) { client ->
        val resumed = client.resumeSession(first)
        assertEquals(first.leaseId, resumed.leaseId)
        assertNotEquals(first.proof, resumed.proof)
        resumed
    }
    delay(300)
    assertEquals(9, assertFailsWith<KorisException> { observer.resumeSession(first) }.code)
    withTimeout(10000) { while (addresses().isNotEmpty()) delay(100) }
    assertEquals(9, assertFailsWith<KorisException> { observer.resumeSession(second) }.code)
    repeat(2) {
        val active = observer.registerSession("session", "a", "127.0.0.7", 4)
        observer.revoke(active.leaseId)
        assertTrue(addresses().isEmpty())
    }
    println("KORIS_SESSION_PUSH_OK")
}

private suspend fun soak(port: Int) = coroutineScope {
    val workers = (getEnv("KORIS_WORKERS") ?: "1").toInt()
    require(workers in 1..32)
    val counts = (1..workers).map { n -> async { soakClient(port, "soak$n") } }.awaitAll()
    if (getEnv("K07_VERIFY_RELEASE") == "1") {
        withKoris("probe", port) { observer ->
            if (getEnv("KORIS_PROFILE") == "watch") {
                val expired = withKoris("probe", port) {
                    it.registerSession("grace", "owner", "127.0.0.1", 3)
                }
                withTimeout(15000) { while (observer.addresses("grace").isNotEmpty()) delay(100) }
                assertEquals(9, assertFailsWith<KorisException> { observer.resumeSession(expired) }.code)
            }
            withTimeout(15000) {
                while (observer.call("lease.leases", buildJsonObject {})["leases"]?.jsonArray?.isNotEmpty() == true) delay(100)
            }
        }
    }
    println("KORIS_SOAK_OK workers=$workers batches=${counts.sum()}")
}

private suspend fun soakClient(port: Int, namespace: String): Int {
    val seconds = requireNotNull(getEnv("KORIS_SECONDS")).toInt()
    val target = getEnv("KORIS_ROUNDS")?.toInt()?.also { require(it > 0) }
    val profile = getEnv("KORIS_PROFILE") ?: "watch"
    require(profile in setOf("put", "session", "watch"))
    val start = kotlin.time.TimeSource.Monotonic.markNow()
    val key = "/koris/v1/data/$namespace/stream".encoded()
    var batches = 0
    var rounds = 0
    var handle: KorisSession? = null
    suspend fun writes(client: KorisClient) {
        repeat(100) {
            client.call("kv.put", buildJsonObject {
                put("key", key)
                put("value", batches.toString().encoded())
            })
            batches++
            delay(95)
        }
    }
    fun active() = target?.let { rounds < it } ?: (start.elapsedNow().inWholeSeconds < seconds)
    if (profile == "put") {
        withKoris(namespace, port) { client ->
            do {
                writes(client)
                rounds++
            } while (active())
        }
        return batches
    }
    do {
        withKoris(namespace, port) { client ->
            val previous = handle
            handle = if (previous == null) client.registerPortableSession("orders", "a", "127.0.0.1", 8)
                else client.resumeSession(previous)
            if (previous != null) {
                assertEquals(previous.leaseId, handle.leaseId)
                withKoris(namespace, port) { stale ->
                    assertEquals(9, assertFailsWith<KorisException> { stale.resumeSession(previous) }.code)
                }
            }
            if (profile == "session") writes(client) else repeat(10) {
                client.connection.feed { socket, id, events ->
                    val rev = client.call("kv.range", buildJsonObject { put("key", key) }, socket)
                        .getValue("header").jsonObject.getValue("revision").jsonPrimitive.long
                    client.call("watch.subscribe", buildJsonObject {
                        put("id", id)
                        put("key", key)
                        put("start_revision", rev + 1)
                        put("coalesce_ms", 10)
                    }, socket)
                    repeat(10) {
                        client.call("kv.put", buildJsonObject {
                            put("key", key)
                            put("value", batches.toString().encoded())
                        }, socket)
                        assertTrue(withTimeout(3000) { events.receive() }.getValue("refresh").jsonPrimitive.boolean)
                        batches++
                        delay(80)
                    }
                    client.call("watch.cancel", buildJsonObject { put("id", id) }, socket)
                    assertEquals(1, client.addresses("orders").size)
                }
            }
            rounds++
            if (rounds % 30 == 0) println("KORIS_PROGRESS $namespace rounds=$rounds batches=$batches")
        }
    } while (active())
    withKoris(namespace, port) { client ->
        client.revoke(handle!!.leaseId)
        assertTrue(client.addresses("orders").isEmpty())
        assertEquals(9, assertFailsWith<KorisException> { client.resumeSession(handle) }.code)
    }
    println("KORIS_WORKER_OK $namespace rounds=$rounds batches=$batches elapsed=${start.elapsedNow()}")
    return batches
}

/** No victim address or stop schedule is passed to these clients. */
private suspend fun maintenanceTraffic(seconds: Int) {
    val ports = requireNotNull(getEnv("KORIS_PEERS")).split(',').map { it.toInt() }
    val ca = requireNotNull(getEnv("KORIS_CA")).encodeToByteArray()
    val pins = SpkiPins(requireNotNull(getEnv("KORIS_PINS")).split(','))
    val run = requireNotNull(getEnv("KORIS_STAGE"))
    suspend fun connect(index: Int, members: List<KorisMember>) {
        if (index < ports.size) {
            withKorisTls("traffic", "127.0.0.1", ports[index], ca, pins) {
                connect(index + 1, members + it.monitorMaintenance())
            }
            return
        }
        assertFailsWith<IllegalArgumentException> { KorisRoutes(members + members.first()) }
        val first = members.first()
        val other = KorisMember(first.client, first.clusterId xor 1uL, first.memberId, first.state)
        assertFailsWith<IllegalArgumentException> { KorisRoutes(members.drop(1) + other) }
        val routes = KorisRoutes(members)
        val initial = requireNotNull(routes.leader())
        val old = members.single { it.client === initial }
        val before = IntArray(4)
        val after = IntArray(4)
        val unknown = mutableListOf<String>()
        var readFailures = 0
        val acknowledged = mutableListOf<String>()
        val start = kotlin.time.TimeSource.Monotonic.markNow()
        var last = 0L
        var gap = 0L
        var resumedAt = Long.MAX_VALUE
        coroutineScope {
            val writers = List(4) { worker ->
                launch {
                    var seq = 0
                    var target = initial
                    while (isActive && (after[worker] < 40 ||
                            start.elapsedNow().inWholeMilliseconds - resumedAt < seconds * 1000L)) {
                        delay(if (seconds > 0) 100L else 20L)
                        if (target === initial && old.state.value != MemberState.Ready) {
                            target = routes.awaitLeader(15000)
                        }
                        val node = target
                        val key = "$run-$worker-${seq++}"
                        var committed = false
                        try {
                            node.put(key, key)
                            committed = true
                            acknowledged.add(key)
                            if (node === initial && old.state.value != MemberState.Ready) {
                                target = routes.awaitLeader(15000)
                            }
                            assertEquals(key, target.get(key))
                            val now = start.elapsedNow().inWholeMilliseconds
                            if (last > 0) gap = maxOf(gap, now - last)
                            last = now
                            if (node === initial) {
                                before[worker]++
                            } else {
                                resumedAt = minOf(resumedAt, now)
                                after[worker]++
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (node !== initial || (e is KorisException && e.code !in listOf(4, 14))) throw e
                            if (committed) readFailures++ else unknown.add(key)
                            target = routes.awaitLeader(15000)
                        }
                    }
                }
            }
            while (before.any { it < 40 } || start.elapsedNow().inWholeSeconds < seconds) delay(5)
            println("TRAFFIC_READY")
            val exit = old.state.first { it != MemberState.Ready }
            println("TRAFFIC_EXIT $exit")
            assertEquals(14, assertFailsWith<KorisException> { initial.get("removed") }.code)
            writers.joinAll()
        }
        val isolated = KorisRoutes(listOf(old))
        assertNull(isolated.leader())
        assertEquals(14, assertFailsWith<KorisException> { isolated.awaitLeader() }.code)
        val next = requireNotNull(routes.leader())
        assertTrue(next !== initial)
        for (key in acknowledged) assertEquals(key, next.get(key))
        var found = 0
        for (key in unknown) next.get(key)?.let { assertEquals(key, it); found++ }
        println("TRAFFIC_OK pre=${before.sum()} post=${after.sum()} unknown=${unknown.size} found=$found " +
            "readFailed=$readFailures verified=${acknowledged.size} gapMs=$gap trafficMs=$last")
    }
    connect(0, emptyList())
}


// sdk-contract.py configures one global Watch slot. Hold it beyond one
// lease lifetime and verify the refused session can later subscribe in place.
private suspend fun watchPressure(port: Int) {
    val key = "/koris/v1/data/continuity/kv/state".encoded()
    fun request(id: Long) = buildJsonObject {
        put("id", id)
        put("key", key)
        put("start_revision", 1)
        put("coalesce_ms", 10)
    }
    withKoris("continuity", port) { owner ->
        withKoris("continuity", port) { live ->
            val handle = live.registerPortableSession("orders", "a", "127.0.0.1", 8)
            owner.connection.feed { socket, id, _ ->
                owner.call("watch.subscribe", request(id), socket)
                live.connection.feed { conn, refused, _ ->
                    val err = assertFailsWith<KorisException> {
                        live.call("watch.subscribe", request(refused), conn)
                    }
                    assertEquals(WriteFailure.Capacity, err.writeFailure)
                }
                delay(9000)
                assertEquals(1, owner.addresses("orders").size)
                owner.call("watch.cancel", buildJsonObject { put("id", id) }, socket)
            }
            live.connection.feed { conn, id, events ->
                live.call("watch.subscribe", request(id), conn)
                owner.put("state", "ready")
                assertTrue(withTimeout(3000) { events.receive() }.getValue("refresh").jsonPrimitive.boolean)
                assertEquals("ready", live.get("state"))
                live.call("watch.cancel", buildJsonObject { put("id", id) }, conn)
            }
            live.revoke(handle.leaseId)
            assertTrue(owner.addresses("orders").isEmpty())
        }
    }
    println("KORIS_WATCH_PRESSURE_OK")
}
