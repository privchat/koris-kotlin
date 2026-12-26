@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package koris

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import neton.openssl.OpenSsl
import platform.posix.*
import kotlin.io.encoding.Base64

data class ConfigSnapshot(
    val clusterId: ULong,
    val namespace: String,
    val service: String,
    val revision: Long,
    val release: String,
    val files: Map<String,String>,
    val cached: Boolean = false,
) {
    override fun toString() = "ConfigSnapshot(revision=$revision, cached=$cached, files=[redacted])"
}

/** Read the immutable document at the exact revision of its active pointer. */
suspend fun KorisClient.configSnapshot(service: String): ConfigSnapshot {
    val prefix = "$root/config/${segment(service)}"
    suspend fun readKey(key: String, revision: Long? = null) = call("kv.range",buildJsonObject {
        put("key",key.encoded())
        revision?.let { put("revision",it.toString()) }
    })
    fun value(response: JsonObject, revision: Long): String {
        val row = response.getValue("kvs").jsonArray.single().jsonObject
        require(row.getValue("mod_revision").jsonPrimitive.long in 1..revision)
        return Base64.decode(row.getValue("value").jsonPrimitive.content).decodeToString(throwOnInvalidSequence = true)
    }
    fun cluster(response: JsonObject) =
        response.getValue("header").jsonObject.getValue("cluster_id").jsonPrimitive.content.toULong()
    repeat(3) {
        try {
            val pointer = readKey("$prefix/current")
            val rev = pointer.getValue("header").jsonObject.getValue("revision").jsonPrimitive.long
            val release = segment(value(pointer,rev))
            val doc = readKey("$prefix/releases/$release",rev)
            check(cluster(doc) == cluster(pointer))
            val files = Json.decodeFromString<Map<String,String>>(value(doc,rev))
            require(files.isNotEmpty())
            return ConfigSnapshot(cluster(pointer),root.substringAfterLast('/'),service,rev,release,files)
        } catch (e: KorisException) {
            if (e.code != 11) throw e
        }
    }
    throw KorisException(11)
}

private val writers = Mutex()
private const val MAX_CACHE = 4 * 1024 * 1024

/** One private file per explicitly allowed release scope. Never cache credentials. */
class SnapshotCache(
    private val path: String,
    private val clusterId: ULong,
    private val historyId: String,
    private val namespace: String,
    private val service: String,
    private val scope: String,
    nonSecretFiles: Set<String>,
) {
    private val allowed = nonSecretFiles.toSet()
    private val identity = buildJsonArray {
        add(1); add(clusterId.toString()); add(historyId)
        add(segment(namespace)); add(segment(service)); add(scope)
    }
    init {
        require(path.startsWith("/") && '\u0000' !in path && !path.endsWith('/'))
        require(clusterId != 0uL && scope.isNotBlank() && historyId.isNotBlank() && allowed.isNotEmpty())
    }
    fun load(): ConfigSnapshot? {
        val fd = open(path, O_RDONLY or O_NOFOLLOW or O_NONBLOCK)
        if (fd < 0 && errno == ENOENT) return null
        check(fd >= 0)
        val data = try {
            val size = lseek(fd,0,SEEK_END)
            require(size in 33L..MAX_CACHE.toLong())
            check(lseek(fd,0,SEEK_SET) == 0L)
            ByteArray(size.toInt()).also { bytes ->
                bytes.usePinned { check(read(fd,it.addressOf(0),bytes.size.convert()).toInt() == bytes.size) }
            }
        } finally { close(fd) }
        val body = data.copyOfRange(32,data.size)
        require(OpenSsl.sha256(body).contentEquals(data.copyOfRange(0,32)))
        val obj = Json.parseToJsonElement(body.decodeToString(throwOnInvalidSequence = true)).jsonObject
        require(obj["source"] == identity)
        val files = obj.getValue("files").jsonObject.mapValues { it.value.jsonPrimitive.content }
        val revision = obj.getValue("revision").jsonPrimitive.long
        require(files.keys == allowed && revision > 0)
        return ConfigSnapshot(clusterId,namespace,service,revision,
            segment(obj.getValue("release").jsonPrimitive.content),files,true)
    }

    suspend fun store(snapshot: ConfigSnapshot) = commit(snapshot, null, null)

    /** Authorize, audit and validate the replacement baseline under the same writer lock. */
    suspend fun resetHistory(
        newHistoryId: String,
        baseline: ConfigSnapshot,
        authorizeAndAudit: (ConfigSnapshot, ConfigSnapshot) -> Unit,
    ): SnapshotCache {
        require(newHistoryId != historyId && !baseline.cached)
        val target = SnapshotCache(path, baseline.clusterId, newHistoryId, namespace, service, scope, allowed)
        target.commit(baseline, this, authorizeAndAudit)
        return target
    }

    private suspend fun commit(
        snapshot: ConfigSnapshot,
        previous: SnapshotCache?,
        authorizeAndAudit: ((ConfigSnapshot, ConfigSnapshot) -> Unit)?,
    ) = withContext(Dispatchers.Default) {
        val next = snapshot.copy(files=snapshot.files.toMap(),cached=false)
        require(next.clusterId == clusterId && next.namespace == namespace && next.service == service)
        require(next.files.keys == allowed && next.revision > 0)
        writers.withLock {
            val lock = open("$path.lock",O_RDWR or O_CREAT or O_NOFOLLOW,384)
            check(lock >= 0)
            try {
                check(lockf(lock,F_LOCK,0) == 0)
                if (previous != null) {
                    requireNotNull(authorizeAndAudit)(requireNotNull(previous.load()), next)
                } else load()?.let { old ->
                    require(next.revision >= old.revision)
                    if (next.revision == old.revision) {
                        require(old.copy(cached=false) == next)
                        return@withLock
                    }
                }
                val body = buildJsonObject {
                    put("source",identity)
                    put("revision",next.revision)
                    put("release",segment(next.release))
                    putJsonObject("files") { for (k in next.files.keys.sorted()) put(k,next.files.getValue(k)) }
                }.toString().encodeToByteArray()
                require(body.size <= MAX_CACHE-32)
                replace(OpenSsl.sha256(body)+body)
            } finally { close(lock) }
        }
    }

    private fun replace(data: ByteArray) = memScoped {
        val temp = "$path.XXXXXX".cstr.getPointer(this)
        val fd = mkstemp(temp)
        check(fd >= 0)
        var moved = false
        try {
            try {
                data.usePinned {
                    var off = 0
                    while (off < data.size) {
                        val n = write(fd,it.addressOf(off),(data.size-off).convert()).toInt()
                        check(n>0)
                        off += n
                    }
                }
                check(fsync(fd)==0)
            } finally { check(close(fd)==0) }
            check(rename(temp.toKString(),path)==0)
            moved = true
            val parent = open(path.substringBeforeLast('/').ifEmpty { "/" },O_RDONLY)
            check(parent>=0)
            try { check(fsync(parent)==0) } finally { close(parent) }
        } finally { if (!moved) unlink(temp.toKString()) }
    }
}

/** Cancellation releases the underlying subscription. An authorization error ends collection. */
fun KorisClient.configUpdates(
    service: String,
    cache: SnapshotCache,
    validate: (ConfigSnapshot) -> Unit,
): Flow<ConfigSnapshot> = flow {
    var applied = withContext(Dispatchers.Default) { cache.load() }
    applied?.let {
        require(it.service == service && it.namespace == root.substringAfterLast('/'))
        validate(it)
        emit(it)
    }
    changes(service).map { configSnapshot(service) }.retryWhen { failure, attempt ->
        if (failure is CancellationException ||
            (failure is KorisException && failure.code !in setOf(4,8,11,14)) ||
            (failure !is KorisException && failure !is neton.io.core.IoException)) return@retryWhen false
        val wait = 100L shl attempt.coerceAtMost(5).toInt()
        delay(wait + kotlin.random.Random.nextLong(wait))
        true
    }.collect { next ->
        validate(next)
        val old = applied
        if (old != null) {
            require(next.revision >= old.revision)
            if (next.revision == old.revision) require(next == old.copy(cached=false))
        }
        cache.store(next)
        applied = next
        if (next != old) emit(next)
    }
}

/** A complete, point-in-time view of the namespace's text KV keys. */
class RevisionSnapshot internal constructor(
    val clusterId: ULong,
    val revision: Long,
    val entries: Map<String, String>,
)

suspend fun KorisClient.readSnapshot(pageSize: Int = 128): RevisionSnapshot {
    require(pageSize in 1..65535)
    repeat(3) {
        try {
            return readPages(pageSize)
        } catch (e: KorisException) {
            if (e.code != 11) throw e
        }
    }
    throw KorisException(11)
}

private suspend fun KorisClient.readPages(pageSize: Int): RevisionSnapshot {
    val prefix = "$root/kv/"
    var cursor = prefix
    var limit = pageSize
    var revision = 0L
    var cluster = 0uL
    var bytes = 0L
    val entries = mutableMapOf<String, String>()
    while (true) {
        val result = try {
            call("kv.range", buildJsonObject {
                put("key", cursor.encoded())
                // ASCII '0' is the successor of '/'.
                put("range_end", "${root}/kv0".encoded())
                put("limit", limit.toString())
                put("revision", revision.toString())
                put("sort_order", "ASCEND")
                put("sort_target", "KEY")
            })
        } catch (e: KorisException) {
            if (e.code != 8 || limit == 1) throw e
            limit /= 2
            continue
        }
        val header = result.getValue("header").jsonObject
        val id = header.getValue("cluster_id").jsonPrimitive.content.toULong()
        val seen = header.getValue("revision").jsonPrimitive.long
        if (revision == 0L) {
            revision = seen
            cluster = id
        }
        require(cluster != 0uL && cluster == id && revision > 0 && seen >= revision)
        val rows = result["kvs"]?.jsonArray.orEmpty()
        for (element in rows) {
            val row = element.jsonObject
            val key = Base64.decode(row.getValue("key").jsonPrimitive.content)
                .decodeToString(throwOnInvalidSequence = true)
            require(key.startsWith(prefix) && key >= cursor)
            require(row.getValue("mod_revision").jsonPrimitive.long in 1..revision)
            val value = Base64.decode(row["value"]?.jsonPrimitive?.content.orEmpty())
            bytes += key.length + value.size
            require(bytes <= MAX_CACHE && entries.size < 65536)
            entries[segment(key.removePrefix(prefix))] = value.decodeToString(throwOnInvalidSequence = true)
            cursor = key + '\u0000'
        }
        if (result["more"]?.jsonPrimitive?.boolean != true) return RevisionSnapshot(cluster, revision, entries)
        require(rows.isNotEmpty())
    }
}
