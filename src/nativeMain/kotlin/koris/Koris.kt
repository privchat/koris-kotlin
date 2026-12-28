package koris

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import msgtrans.transport.ClientTransport
import msgtrans.transport.TcpClientTransport
import neton.openssl.TlsContext
import neton.tls.peerIdentityOf
import neton.tls.tlsConnect
import msgtrans.transport.Connection
import msgtrans.transport.Transport
import kotlin.io.encoding.Base64
import kotlinx.cinterop.*
import platform.posix.*

@OptIn(ExperimentalForeignApi::class)
private fun literal(ip: String): Boolean = ip.isNotBlank() && '\u0000' !in ip && memScoped {
    if (':' !in ip) {
        val octets = ip.split('.')
        return@memScoped octets.size == 4 && octets.all {
            val n = it.toIntOrNull()
            n != null && n in 0..255 && n.toString() == it
        }
    }
    if ('%' in ip) return@memScoped false
    val hints = alloc<addrinfo>()
    memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
    hints.ai_flags = AI_NUMERICHOST
    hints.ai_family = AF_INET6
    val out = alloc<CPointerVar<addrinfo>>()
    if (getaddrinfo(ip, null, hints.ptr, out.ptr) != 0) return@memScoped false
    freeaddrinfo(out.value)
    true
}

class Configuration internal constructor(
    private val current: suspend () -> String,
    private val read: suspend (String) -> Map<String, String>,
) {
    suspend fun currentRelease(): String = current()
    suspend fun readRelease(release: String): Map<String, String> = read(release)
}

internal fun String.encoded() = Base64.encode(encodeToByteArray())
internal fun segment(value: String): String {
    require(value.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}")))
    return value
}

/** Classify one failed write. No implicit replay, including after transport loss. */
enum class WriteFailure {
    RejectedBeforeRaft, Capacity, OutcomeUnknown, Other;

    companion object {
        fun classify(error: Throwable): WriteFailure =
            (error as? KorisException)?.writeFailure ?: OutcomeUnknown
    }
}

class KorisException internal constructor(val code: Int, diagnostic: String) : Exception("koris error $code") {
    constructor(code: Int) : this(code, "")
    val writeFailure = when (code) {
        8 -> when (diagnostic) {
            "proposal queue saturated", "request capacity exhausted" -> WriteFailure.RejectedBeforeRaft
            else -> WriteFailure.Capacity
        }
        4, 14 -> WriteFailure.OutcomeUnknown
        else -> WriteFailure.Other
    }
    val status = ErrorCode.decode(code)
}

/** One local connection per block. A failed write is never replayed implicitly. */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
suspend fun <T> withKoris(
    namespace: String,
    port: Int = 2379,
    token: String? = null,
    block: suspend (KorisClient) -> T,
): T = session(namespace, port, token, TcpClientTransport("127.0.0.1", port), block)

/** TLS-only access. Verify the host against the certificate SAN and the caller's PEM roots. */
suspend fun <T> withKorisTls(
    namespace: String,
    host: String,
    port: Int,
    trustRootsPem: ByteArray,
    token: String? = null,
    block: suspend (KorisClient) -> T,
): T = tlsSession(namespace, host, port, trustRootsPem, token, null, block)

suspend fun <T> withKorisTls(
    namespace: String, host: String, port: Int, trustRootsPem: ByteArray,
    pins: SpkiPins, token: String? = null, block: suspend (KorisClient) -> T,
): T = tlsSession(namespace, host, port, trustRootsPem, token, pins, block)

private suspend fun <T> tlsSession(
    namespace: String, host: String, port: Int, trustRootsPem: ByteArray,
    token: String?, pins: SpkiPins?, block: suspend (KorisClient) -> T,
): T {
    require(host.isNotBlank() && trustRootsPem.isNotEmpty())
    val identity = peerIdentityOf(host)
    val tls = TlsContext(server = false, trustRootsPem = trustRootsPem)
    try {
        val transport = object : ClientTransport {
            override suspend fun open() = tlsConnect(neton.io.net.connect(host, port), tls, identity).also {
                try {
                    pins?.verify(it.peerCertificates().first())
                } catch (failure: Throwable) {
                    it.close()
                    throw failure
                }
            }
        }
        return session(namespace, port, token, transport, block)
    } finally {
        tls.close()
    }
}

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private suspend fun <T> session(
    namespace: String,
    port: Int,
    token: String?,
    transport: ClientTransport,
    block: suspend (KorisClient) -> T,
): T = coroutineScope {
    val root = "/koris/v1/data/${segment(namespace)}"
    require(port in 1..65535)
    val ready = CompletableDeferred<Link>()
    val stop = CompletableDeferred<Unit>()
    newSingleThreadContext("koris-io").use { dispatcher ->
        val worker = launch(dispatcher) {
            neton.io.net.runReactor {
                val link = Link(this, transport, token)
                ready.complete(link)
                try {
                    stop.await()
                } finally {
                    link.close()
                }
            }
        }
        worker.invokeOnCompletion { cause ->
            if (!ready.isCompleted) ready.completeExceptionally(cause ?: IllegalStateException("reactor stopped"))
        }
        try {
            block(KorisClient(ready.await(), root))
        } finally {
            stop.complete(Unit)
            withContext(NonCancellable) { worker.join() }
        }
    }
}

/** Connection creation belongs to the reactor. Only the next operation may reconnect. */
internal class Link(private val scope: CoroutineScope, private val transport: ClientTransport, private val token: String?) {
    private val lock = Mutex()
    private var current: Connection? = null
    private val memberState = MutableStateFlow(MemberState.Ready)
    private var monitored: Connection? = null

    private fun disconnected(socket: Connection) {
        if (socket === current) current = null
        if (socket === monitored) memberState.compareAndSet(MemberState.Ready, MemberState.Disconnected)
    }

    suspend fun monitor(client: KorisClient): KorisMember {
        val socket = open()
        val cluster = lock.withLock {
            check(current === socket && monitored == null) { "Expected a fresh connection" }
            monitored = socket
            checkNotNull(clusterId)
        }
        try {
            val status = client.call("maintenance.status", buildJsonObject { put("progress_notify", true) }, socket)
            if (status["progress_notify"]?.jsonPrimitive?.booleanOrNull != true) throw KorisException(12)
            val id = status.getValue("header").jsonObject.getValue("member_id").jsonPrimitive.content.toULong()
            require(id != 0uL)
            return KorisMember(client, cluster, id, memberState.asStateFlow())
        } catch (failure: Throwable) {
            memberState.compareAndSet(MemberState.Ready, MemberState.Disconnected)
            throw failure
        }
    }

    private fun checkAdmission() {
        if (memberState.value != MemberState.Ready) throw KorisException(14)
    }
    private var closed = false
    private var sequence = 0L
    private var clusterId: ULong? = null
    private val feeds = mutableMapOf<Long, Pair<Connection, Channel<JsonObject>>>()

    suspend fun open(): Connection = lock.withLock {
        check(!closed)
        checkAdmission()
        current ?: withContext(scope.coroutineContext.minusKey(Job)) {
            withTimeoutOrNull(5000) {
                val socket = Transport.connect(scope, transport)
                socket.onRequest { payload, kind ->
                    if (kind == BizType.SessionProbe.code && payload.isEmpty()) byteArrayOf(0,0)
                    else byteArrayOf()
                }
                socket.launch {
                    try {
                        socket.events().collect { message ->
                            if (message.bizType == BizType.Status.code) {
                                val notice = Binary.reply(message.payload)
                                require(notice == buildJsonObject { putJsonArray("errors") { add("DRAINING") } })
                                lock.withLock {
                                    if (current === socket && monitored === socket) {
                                        memberState.compareAndSet(MemberState.Ready, MemberState.Draining)
                                    }
                                }
                                return@collect
                            }
                            if (message.bizType != BizType.WatchPush.code) return@collect
                            val event = Binary.push(message.payload)
                            val id = event.getValue("id").jsonPrimitive.longOrNull ?: return@collect
                            lock.withLock {
                                val (owner, events) = feeds[id] ?: return@withLock
                                if (owner === socket) {
                                    if (event["error"] != null) {
                                        events.close(KorisException(event.getValue("error").jsonObject.getValue("code").jsonPrimitive.int))
                                    } else if (events.trySend(event.getValue("result").jsonObject).isFailure) {
                                        events.close(KorisException(8))
                                    }
                                }
                            }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            lock.withLock {
                                disconnected(socket)
                                feeds.values.filter { it.first === socket }.forEach { it.second.close(KorisException(14)) }
                            }
                        }
                    }
                }
                try {
                    val id = Binary.welcome(socket.request(Binary.hello, bizType = BizType.Hello.code, timeoutMillis = 4000))
                    check(clusterId == null || clusterId == id) { "Koris cluster changed" }
                    clusterId = id
                    if (token != null) {
                        val payload = Binary.request(BizType.Bind, buildJsonObject { put("token",token) })
                        Binary.reply(socket.request(payload, bizType = BizType.Bind.code, timeoutMillis = 4000))
                    }
                } catch (failure: Throwable) {
                    withContext(NonCancellable) { socket.close() }
                    throw failure
                }
                current = socket
                socket
            } ?: throw KorisException(4)
        }
    }

    suspend fun request(op: BizType, bytes: ByteArray, socket: Connection): ByteArray {
        checkAdmission()
        try {
            return socket.request(bytes, bizType = op.code, timeoutMillis = 6000)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                lock.withLock { disconnected(socket) }
                socket.close()
            }
            throw failure
        }
    }

    suspend fun <T> feed(capacity: Int = Channel.CONFLATED, block: suspend (Connection, Long, Channel<JsonObject>) -> T): T {
        val socket = open()
        // Refresh hints conflate. History collectors must supply a bounded FIFO capacity.
        val events = Channel<JsonObject>(capacity)
        val id = lock.withLock {
            check(current === socket)
            if (feeds.size >= 16 || sequence == Long.MAX_VALUE) throw KorisException(8)
            (++sequence).also { feeds[it] = socket to events }
        }
        return try {
            block(socket, id, events)
        } finally {
            withContext(NonCancellable) { lock.withLock { feeds.remove(id) }; events.cancel() }
        }
    }

    suspend fun close() {
        val socket = lock.withLock {
            closed = true
            current.also { if (it != null) disconnected(it) }
        }
        socket?.close()
    }
}

/** Opaque, single-use resume capability. Never log or persist it. */
class KorisSession internal constructor(val leaseId: Long, internal val proof: String, internal val portableGrace: Int? = null)

class KorisClient internal constructor(
    internal val connection: Link,
    internal val root: String,
) {
    internal suspend fun call(op: String, body: JsonObject, socket: Connection? = null): JsonObject {
        val kind = BizType.named(op)
        return Binary.reply(connection.request(kind, Binary.request(kind, body), socket ?: connection.open()))
    }

    private suspend fun values(key: String, prefix: Boolean = false): List<String> {
        val response = call("kv.range", buildJsonObject {
            put("key", key.encoded())
            if (prefix) {
                require(key.endsWith('/'))
                put("range_end", (key.dropLast(1) + "0").encoded())
            }
        })
        check(response["more"]?.jsonPrimitive?.boolean != true)
        return response["kvs"]?.jsonArray.orEmpty().map {
            Base64.decode(it.jsonObject["value"]?.jsonPrimitive?.content.orEmpty()).decodeToString(throwOnInvalidSequence = true)
        }
    }

    /** UTF-8 values under this namespace. A missing key is distinct from an empty value. */
    suspend fun get(key: String): String? = values("$root/kv/${segment(key)}").singleOrNull()

    suspend fun put(key: String, value: String) {
        val data = Binary.put("$root/kv/${segment(key)}".encodeToByteArray(), value.encodeToByteArray())
        Binary.reply(connection.request(BizType.KvPut, data, connection.open()))
    }

    suspend fun delete(key: String): Boolean {
        val result = call("kv.deleterange", buildJsonObject { put("key", "$root/kv/${segment(key)}".encoded()) })
        return result["deleted"]?.jsonPrimitive?.long == 1L
    }

    /** Null expects a missing key. The comparison and write commit in one transaction. */
    suspend fun compareAndSet(key: String, expected: String?, value: String): Boolean {
        val path = "$root/kv/${segment(key)}"
        return transaction(listOf(compare(path, expected)), listOf(write(path, value)))
    }

    /** Initial and coalesced invalidations. Re-read with get after every notification. */
    fun watch(key: String): Flow<Unit> = invalidations("$root/kv/${segment(key)}")

    suspend fun addresses(service: String): List<String> {
        val prefix = "$root/services/${segment(service)}/"
        return values(prefix, true).onEach { require(literal(it)) }.distinct()
    }

    /** The caller renews before TTL and revokes on shutdown. An abandoned lease expires. */
    suspend fun register(service: String, instance: String, ip: String, ttlSeconds: Int): Long {
        require(literal(ip) && ttlSeconds > 0)
        val key = "$root/services/${segment(service)}/${segment(instance)}"
        val lease = call("lease.grant", buildJsonObject { put("TTL", ttlSeconds.toString()) })
            .getValue("ID").jsonPrimitive.long
        call("kv.put", buildJsonObject {
            put("key", key.encoded())
            put("value", ip.encoded())
            put("lease", lease.toString())
        })
        return lease
    }

    /** Keep this instance registered for the lifetime of block. Renewal loss cancels the work. */
    suspend fun <T> withRegistration(
        service: String,
        instance: String,
        ip: String,
        ttlSeconds: Int = 15,
        block: suspend () -> T,
    ): T = coroutineScope {
        require(ttlSeconds >= 2)
        val lease = register(service, instance, ip, ttlSeconds)
        val keeper = launch {
            var ttl = ttlSeconds.toLong()
            while (isActive) {
                delay(ttl * 1000L / 3)
                ttl = renew(lease)
                check(ttl > 0) { "koris lease expired" }
            }
        }
        var failure: Throwable? = null
        try {
            block()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            withContext(NonCancellable) {
                keeper.cancelAndJoin()
                try {
                    revoke(lease)
                } catch (error: Exception) {
                    failure?.addSuppressed(error) ?: throw error
                }
            }
        }
    }

    suspend fun renew(lease: Long): Long = call("lease.keepalive", buildJsonObject { put("ID", lease.toString()) })["TTL"]?.jsonPrimitive?.long ?: 0L

    suspend fun revoke(lease: Long) {
        call("lease.revoke", buildJsonObject { put("ID", lease.toString()) })
    }

    fun config(service: String): Configuration {
        val prefix = "$root/config/${segment(service)}"
        return Configuration(
            current = { segment(values("$prefix/current").single()) },
            read = { release -> Json.decodeFromString(values("$prefix/releases/${segment(release)}").single()) },
        )
    }

    /** Open one session lease on this connection. A disconnect leaves a short claim window. */
    suspend fun registerSession(service: String, instance: String, ip: String, graceSeconds: Int = 15): KorisSession {
        return bind(service, instance, ip, graceSeconds, false)
    }

    /** Opt in to Raft-backed transfer. Requires access to /koris/v1/sessions/{namespace}/. */
    suspend fun registerPortableSession(service: String, instance: String, ip: String, graceSeconds: Int = 15): KorisSession =
        bind(service, instance, ip, graceSeconds, true)

    private suspend fun bind(service: String, instance: String, ip: String, graceSeconds: Int, portable: Boolean): KorisSession {
        require(graceSeconds in 3..120 && literal(ip))
        val key = "$root/services/${segment(service)}/${segment(instance)}"
        val socket = connection.open()
        val lease = sessionLease(call(if (portable) "session.portable.grant" else "session.grant", buildJsonObject {
            put("grace_seconds", graceSeconds)
            if (portable) put("namespace", root.substringAfterLast('/'))
        }, socket), portable)
        try {
            call("kv.put", buildJsonObject {
                put("key", key.encoded())
                put("value", ip.encoded())
                put("lease", lease.leaseId.toString())
            }, socket)
        } catch (failure: Throwable) {
            withContext(NonCancellable) { socket.close() }
            throw failure
        }
        return lease
    }

    private fun sessionLease(result: JsonObject, portable: Boolean) =
        KorisSession(result.getValue("ID").jsonPrimitive.long, result.getValue("resume").jsonPrimitive.content,
            if (portable) result.getValue("TTL").jsonPrimitive.int else null)

    /** Claim locally or transfer a portable lease to another node. Discard the old handle on success. */
    suspend fun resumeSession(previous: KorisSession): KorisSession =
        sessionLease(call(if (previous.portableGrace != null) "session.portable.resume" else "session.resume", buildJsonObject {
            previous.portableGrace?.let {
                put("namespace", root.substringAfterLast('/'))
                put("grace_seconds", it)
            }
            put("ID", previous.leaseId.toString())
            put("resume", previous.proof)
        }), previous.portableGrace != null)

    /** A fresh snapshot is required initially, on changes and after any history gap. */
    fun changes(service: String): Flow<Unit> = invalidations("$root/config/${segment(service)}/current")

    internal fun invalidations(path: String, initialRevision: Long? = null): Flow<Unit> = flow {
        // A saved cursor is usable once. Cancellation always requires a fresh range.
        var cursor = initialRevision
        val key = path.encoded()
        while (currentCoroutineContext().isActive) {
            val revision = cursor ?: call("kv.range", buildJsonObject { put("key", key) })
                .getValue("header").jsonObject.getValue("revision").jsonPrimitive.long
            cursor = null
            connection.feed { socket, id, events ->
                try {
                    val ack = call("watch.subscribe", buildJsonObject {
                        put("id", id)
                        put("key", key)
                        put("start_revision", revision + 1)
                        put("coalesce_ms", 25)
                    }, socket)
                    check(ack.getValue("id").jsonPrimitive.long == id)
                    emit(Unit)
                    for (event in events) {
                        if (event["canceled"]?.jsonPrimitive?.boolean == true) break
                        emit(Unit)
                    }
                } finally {
                    withContext(NonCancellable) {
                        try {
                            call("watch.cancel", buildJsonObject { put("id", id) }, socket)
                        } catch (_: Exception) {
                            // Disconnect also discards all server-side watches.
                        }
                    }
                }
            }
        }
    }

    /** Compare current and create a previously unused release in one transaction. */
    suspend fun publish(service: String, expected: String?, release: String, files: Map<String, String>): Boolean {
        require(files.isNotEmpty())
        val prefix = "$root/config/${segment(service)}"
        val doc = "$prefix/releases/${segment(release)}"
        val pointer = "$prefix/current"
        return transaction(
            listOf(compare(doc, null), compare(pointer, expected?.let(::segment))),
            listOf(write(doc, Json.encodeToString(files)), write(pointer, release)),
        )
    }

    private fun compare(key: String, value: String?) = buildJsonObject {
        put("key", key.encoded())
        put("result", "EQUAL")
        if (value == null) {
            put("target", "VERSION")
            put("version", "0")
        } else {
            put("target", "VALUE")
            put("value", value.encoded())
        }
    }
    private fun write(key: String, value: String) = buildJsonObject {
        putJsonObject("request_put") {
            put("key", key.encoded())
            put("value", value.encoded())
        }
    }

    private suspend fun transaction(comparisons: List<JsonObject>, writes: List<JsonObject>): Boolean {
        val result = call("kv.txn", buildJsonObject {
            put("compare", JsonArray(comparisons))
            put("success", JsonArray(writes))
        })
        return result["succeeded"]?.jsonPrimitive?.boolean ?: false
    }
}
