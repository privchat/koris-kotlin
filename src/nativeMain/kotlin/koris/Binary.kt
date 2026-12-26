package koris

import kotlin.io.encoding.Base64
import kotlinx.serialization.json.*

enum class ErrorCode(val code: Int) {
    Ok(0),
    Cancelled(1),
    Unknown(2),
    InvalidArgument(3),
    DeadlineExceeded(4),
    NotFound(5),
    AlreadyExists(6),
    PermissionDenied(7),
    ResourceExhausted(8),
    FailedPrecondition(9),
    Aborted(10),
    OutOfRange(11),
    Unimplemented(12),
    Internal(13),
    Unavailable(14),
    DataLoss(15),
    Unauthenticated(16);

    companion object {
        internal fun decode(code: Int) = entries.getOrNull(code)?.takeIf { it.code == code }
            ?: throw KorisException(3)
    }
}

internal enum class PushKind(val code: Int) {
    Batch(1),
    Refresh(2),
    Canceled(3),
    Failure(4);

    companion object {
        internal fun decode(code: Int) = entries.getOrNull(code - 1)?.takeIf { it.code == code }
            ?: throw KorisException(3)
    }
}

internal enum class BizType(val code: Int, val op: String) {
    Hello(0x01, "hello"),
    Bind(0x02, "bind"),
    KvRange(0x10, "kv.range"),
    KvPut(0x11, "kv.put"),
    KvDeleteRange(0x12, "kv.deleterange"),
    KvTxn(0x13, "kv.txn"),
    KvCompact(0x14, "kv.compaction"),
    WatchSubscribe(0x20, "watch.subscribe"),
    WatchCancel(0x21, "watch.cancel"),
    WatchPush(0x22, "watch.push"),
    Watch(0x23, "watch"),
    LeaseGrant(0x30, "lease.grant"),
    LeaseKeepAlive(0x31, "lease.keepalive"),
    LeaseRevoke(0x32, "lease.revoke"),
    LeaseTimeToLive(0x33, "lease.timetolive"),
    Leases(0x34, "lease.leases"),
    SessionGrant(0x40, "session.grant"),
    SessionResume(0x41, "session.resume"),
    SessionProbe(0x42, "session.probe"),
    PortableGrant(0x43, "session.portable.grant"),
    PortableResume(0x44, "session.portable.resume"),
    Authenticate(0x50, "auth.authenticate"),
    Enable(0x51, "auth.enable"),
    Disable(0x52, "auth.disable"),
    AuthStatus(0x53, "auth.status"),
    UserAdd(0x54, "auth.user.add"),
    UserGet(0x55, "auth.user.get"),
    UserList(0x56, "auth.user.list"),
    UserDelete(0x57, "auth.user.delete"),
    UserPassword(0x58, "auth.user.changepw"),
    UserGrant(0x59, "auth.user.grant"),
    UserRevoke(0x5a, "auth.user.revoke"),
    RoleAdd(0x5b, "auth.role.add"),
    RoleGet(0x5c, "auth.role.get"),
    RoleList(0x5d, "auth.role.list"),
    RoleDelete(0x5e, "auth.role.delete"),
    RoleGrant(0x5f, "auth.role.grant"),
    RoleRevoke(0x60, "auth.role.revoke"),
    Status(0x61, "maintenance.status"),
    Alarm(0x62, "maintenance.alarm"),
    Defrag(0x63, "maintenance.defragment"),
    Hash(0x64, "maintenance.hash"),
    HashKv(0x65, "maintenance.hashkv"),
    Transfer(0x66, "maintenance.transfer-leadership"),
    Downgrade(0x67, "maintenance.downgrade"),
    MemberAdd(0x70, "cluster.member.add"),
    MemberRemove(0x71, "cluster.member.remove"),
    MemberUpdate(0x72, "cluster.member.update"),
    MemberList(0x73, "cluster.member.list"),
    MemberPromote(0x74, "cluster.member.promote");

    companion object {
        private val index = entries.associateBy { it.op }
        fun named(op: String) = index[op] ?: throw KorisException(12)
    }
}

internal object Binary {
    // Frozen IDs from koris-protocol/src/fields.rs.
    private val fields = mapOf(
        1 to "key",
        2 to "value",
        3 to "range_end",
        4 to "revision",
        5 to "header",
        6 to "id",
        7 to "result",
        8 to "events",
        9 to "watch_id",
        10 to "lease",
        11 to "ID",
        12 to "TTL",
        13 to "error",
        14 to "code",
        15 to "message",
        16 to "action",
        17 to "alarm",
        18 to "alarms",
        19 to "authRevision",
        20 to "batches",
        21 to "blob",
        22 to "cancel_reason",
        23 to "cancel_request",
        24 to "canceled",
        25 to "checkpoints",
        26 to "clientURLs",
        27 to "cluster_id",
        28 to "coalesce_ms",
        29 to "compact_revision",
        30 to "compare",
        31 to "count",
        32 to "count_only",
        33 to "create_request",
        34 to "create_revision",
        35 to "created",
        36 to "dbSize",
        37 to "dbSizeInUse",
        38 to "dbSizeQuota",
        39 to "deleted",
        40 to "downgradeInfo",
        41 to "enabled",
        42 to "errors",
        43 to "failure",
        44 to "filters",
        45 to "fragment",
        46 to "grace_seconds",
        47 to "grantedTTL",
        48 to "hash",
        49 to "hash_revision",
        50 to "hashedPassword",
        51 to "ignore_lease",
        52 to "ignore_value",
        53 to "isLearner",
        54 to "keyPermission",
        55 to "keys",
        56 to "keys_only",
        57 to "kv",
        58 to "kvs",
        59 to "leader",
        60 to "leases",
        61 to "limit",
        62 to "linearizable",
        63 to "max_create_revision",
        64 to "max_mod_revision",
        65 to "member",
        66 to "memberID",
        67 to "member_id",
        68 to "members",
        69 to "min_create_revision",
        70 to "min_mod_revision",
        71 to "mod_revision",
        72 to "more",
        73 to "name",
        74 to "namespace",
        75 to "no_password",
        76 to "options",
        77 to "password",
        78 to "peerURLs",
        79 to "perm",
        80 to "permType",
        81 to "physical",
        82 to "prev_kv",
        83 to "prev_kvs",
        84 to "progress_notify",
        85 to "progress_request",
        86 to "raftAppliedIndex",
        87 to "raftIndex",
        88 to "raftTerm",
        89 to "raft_term",
        90 to "refresh",
        91 to "remaining_TTL",
        92 to "remaining_bytes",
        93 to "request_delete_range",
        94 to "request_put",
        95 to "request_range",
        96 to "request_txn",
        97 to "response_delete_range",
        98 to "response_put",
        99 to "response_range",
        100 to "response_txn",
        101 to "responses",
        102 to "resume",
        103 to "role",
        104 to "roles",
        105 to "serializable",
        106 to "sort_order",
        107 to "sort_target",
        108 to "start_revision",
        109 to "storageVersion",
        110 to "succeeded",
        111 to "success",
        112 to "target",
        113 to "targetID",
        114 to "targetVersion",
        115 to "token",
        116 to "type",
        117 to "user",
        118 to "users",
        119 to "ver",
        120 to "version",
    )
    private val fieldIds = fields.entries.associate { (id, name) -> name to id }
    const val LIMIT = 1048576
    val hello get() = byteArrayOf(0,1,0,1,0,0,0,0,0,0,0,15)

    private class Writer {
        private var budget = 65536
        private var buf = ByteArray(64)
        private var end = 0
        private fun reserve(n: Int) {
            if (n !in 0..LIMIT-end) throw KorisException(8)
            if (end+n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, end+n).coerceAtMost(LIMIT))
        }
        fun finish() = buf.copyOf(end)
        fun byte(x: Int) { reserve(1); buf[end++] = x.toByte() }
        fun number(x: Long, width: Int) {
            for (i in width-1 downTo 0) byte((x ushr (8*i)).toInt())
        }
        fun bytes(data: ByteArray, width: Int) {
            require(data.size.toLong() < (1L shl (8*width)))
            number(data.size.toLong(), width)
            reserve(data.size)
            data.copyInto(buf,end)
            end += data.size
        }
        fun write(v: JsonElement, depth: Int = 0, field: String = "") {
            require(depth <= 24 && budget-- > 0)
            when (v) {
                JsonNull -> byte(0)
                is JsonObject -> {
                    require(v.size <= 256)
                    byte(7); number(v.size.toLong(),2)
                    for (k in v.keys.sorted()) {
                        require(k.isNotEmpty())
                        byte(fieldIds.getValue(k))
                        write(v.getValue(k),depth+1,k)
                    }
                }
                is JsonArray -> {
                    require(v.size <= 65535)
                    byte(6); number(v.size.toLong(),2)
                    v.forEach { write(it,depth+1) }
                }
                is JsonPrimitive -> when {
                    v.isString && field in binaryFields -> { byte(8); bytes(Base64.decode(v.content),4) }
                    v.isString -> { byte(5); bytes(v.content.encodeToByteArray(),4) }
                    v.booleanOrNull != null -> byte(if (v.boolean) 2 else 1)
                    else -> { byte(3); number(v.long,8) }
                }
            }
        }
    }
    private val binaryFields = setOf("key","value","range_end","rangeEnd")
    fun put(key: ByteArray, value: ByteArray, lease: Long? = null) = Writer().apply {
        require(key.isNotEmpty())
        byte(if (lease == null) 0 else 1)
        bytes(key, 2)
        bytes(value, 4)
        if (lease != null) number(lease, 8)
    }.finish()

    fun request(op: BizType, body: JsonObject): ByteArray {
        if (op == BizType.KvPut && body.keys.all { it == "key" || it == "value" || it == "lease" }) {
            val lease = body["lease"]?.jsonPrimitive?.long
            return put(
                Base64.decode(body.getValue("key").jsonPrimitive.content),
                Base64.decode(body["value"]?.jsonPrimitive?.content.orEmpty()),
                lease,
            )
        } else {
            return Writer().apply {
                if (op == BizType.KvPut) byte(2)
                write(body)
            }.finish()
        }
    }

    private class Reader(val data: ByteArray) {
        private var cursor = 0
        private var budget = 65536
        init { if (data.size > LIMIT) throw KorisException(8) }
        fun end() = require(cursor == data.size)
        fun byte(): Int {
            require(cursor < data.size)
            return data[cursor++].toInt() and 255
        }
        fun number(n: Int): Long {
            var x = 0L
            repeat(n) { x = (x shl 8) or byte().toLong() }
            return x
        }
        fun bytes(width: Int): ByteArray {
            val len = number(width)
            require(len <= data.size - cursor)
            val start = cursor
            cursor += len.toInt()
            return data.copyOfRange(start,cursor)
        }
        fun read(depth: Int = 0): JsonElement {
            require(depth <= 24 && budget-- > 0)
            return when (byte()) {
                0 -> JsonNull
                1 -> JsonPrimitive(false)
                2 -> JsonPrimitive(true)
                3 -> JsonPrimitive(number(8))
                4 -> JsonPrimitive(number(8).toULong())
                5 -> JsonPrimitive(bytes(4).decodeToString(throwOnInvalidSequence = true))
                6 -> buildJsonArray {
                    val count = number(2).toInt()
                    require(count <= data.size - cursor)
                    repeat(count) { add(read(depth+1)) }
                }
                7 -> buildJsonObject {
                    val count = number(2).toInt()
                    require(count <= 256)
                    repeat(count) {
                        val key = fields.getValue(byte())
                        require(key.isNotEmpty() && put(key,read(depth+1)) == null)
                    }
                }
                8 -> JsonPrimitive(Base64.encode(bytes(4)))
                else -> throw KorisException(3)
            }
        }
    }
    fun welcome(data: ByteArray): ULong = Reader(data).run {
        require(number(2) == 0L && number(2) == 1L && number(8) in 0L..15L)
        number(8).toULong().also { require(it != 0uL); end() }
    }
    fun record(data: ByteArray) = Reader(data).run { read().jsonObject.also { end() } }

    fun push(data: ByteArray) = Reader(data).run {
        val id = number(8).toULong()
        require(id != 0uL)
        val kind = PushKind.decode(byte())
        val message = buildJsonObject {
            put("id", JsonPrimitive(id))
            when (kind) {
                PushKind.Batch, PushKind.Canceled -> {
                    val batch = read().jsonObject
                    require((batch["canceled"]?.jsonPrimitive?.boolean == true) == (kind == PushKind.Canceled))
                    require("refresh" !in batch)
                    put("result",batch)
                }
                PushKind.Refresh -> {
                    val count = number(4)
                    require(count > 0)
                    putJsonObject("result") { put("refresh",true); put("batches",count) }
                }
                PushKind.Failure -> {
                    val code = ErrorCode.decode(number(2).toInt()).code
                    require(code != 0)
                    putJsonObject("error") { put("code",code) }
                }
            }
        }
        end()
        message
    }
    fun reply(data: ByteArray) = Reader(data).run {
        val status = ErrorCode.decode(number(2).toInt())
        if (status != ErrorCode.Ok) {
            // Validate UTF-8 but never surface untrusted remote diagnostic text.
            @Suppress("UNUSED_VARIABLE")
            val diagnostic = bytes(4).decodeToString(throwOnInvalidSequence = true)
            end()
            throw KorisException(status.code)
        }
        read().jsonObject.also { end() }
    }
}
