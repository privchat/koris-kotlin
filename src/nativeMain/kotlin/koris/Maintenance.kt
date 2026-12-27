package koris

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.*

enum class MemberState { Ready, Draining, Disconnected }

/** One monitored connection generation. Re-enrol with a fresh client after restart. */
class KorisMember internal constructor(
    val client: KorisClient,
    val clusterId: ULong,
    val memberId: ULong,
    val state: StateFlow<MemberState>,
)

/** Enrol before routing business calls. A server without handoff enabled rejects the subscription. */
suspend fun KorisClient.monitorMaintenance(): KorisMember = connection.monitor(this)

/** Choose only a self-confirmed leader. Only status is queried. Never replay business calls. */
class KorisRoutes(members: Collection<KorisMember>) {
    private val nodes = members.toList()
    init {
        require(nodes.isNotEmpty() && nodes.all {
            it.clusterId == nodes.first().clusterId && it.client.root == nodes.first().client.root
        })
        require(nodes.map { it.memberId }.distinct().size == nodes.size)
    }

    /** Bound discovery only. No retry of a caller's operation, even on a timeout. */
    suspend fun awaitLeader(timeoutMillis: Long = 6000): KorisClient {
        require(timeoutMillis > 0)
        return withTimeoutOrNull(timeoutMillis) {
            var selected = leader()
            while (selected == null) {
                if (nodes.none { it.state.value == MemberState.Ready }) throw KorisException(14)
                delay(50)
                selected = leader()
            }
            selected
        } ?: throw KorisException(4)
    }

    suspend fun leader(): KorisClient? {
        for (member in nodes) {
            if (member.state.value != MemberState.Ready) continue
            val status = try {
                member.client.call("maintenance.status", buildJsonObject {})
            } catch (e: KorisException) {
                if (e.code != 14 && e.code != 4) throw e
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (member.state.value == MemberState.Ready) throw e
                continue
            }
            if (status["leader"]?.jsonPrimitive?.content?.toULongOrNull() == member.memberId &&
                member.state.value == MemberState.Ready) return member.client
        }
        return null
    }
}
