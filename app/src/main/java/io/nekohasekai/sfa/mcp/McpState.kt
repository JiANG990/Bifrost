package io.nekohasekai.sfa.mcp

import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.ConnectionSortByDate
import io.nekohasekai.libbox.ConnectionStateActive
import io.nekohasekai.libbox.ConnectionStateAll
import io.nekohasekai.libbox.Connections
import io.nekohasekai.libbox.newConnections
import io.nekohasekai.libbox.LogEntry
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.sfa.compose.model.Connection
import io.nekohasekai.sfa.utils.CommandClient
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope

/**
 * Keeps the latest state pushed by the running box so MCP tools can answer
 * pull-style requests without opening a new core connection per call.
 */
object McpState : CommandClient.Handler {

    /** Plain-Kotlin copy of a proxy item; libbox objects die with the core. */
    data class ItemSnapshot(
        val tag: String,
        val type: String,
        val urlTestDelay: Int,
        val lastTestAt: Long = 0L,
    )

    /** Plain-Kotlin copy of an outbound group, safe to read after a core reload. */
    data class GroupSnapshot(
        val tag: String,
        val type: String,
        val selected: String,
        val items: List<ItemSnapshot>,
    )

    private const val MAX_LOGS = 3000

    /** Incremented whenever we attach to a fresh core run, so tools can tell runs apart. */
    @Volatile
    var runId: Long = 0L
        private set

    @Volatile
    var runStartedAt: Long = 0L
        private set

    private val itemTestTimes = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()

    /** Result of the most recent diagnose() call, used by the health verdict. */
    @Volatile
    var lastDiagnoseAt: Long = 0L
        private set

    @Volatile
    var lastDiagnoseOk: Boolean = false
        private set

    @Volatile
    var lastDiagnoseFailed: Int = 0
        private set

    fun recordDiagnose(ok: Boolean, failed: Int) {
        lastDiagnoseAt = System.currentTimeMillis()
        lastDiagnoseOk = ok
        lastDiagnoseFailed = failed
    }

    private val ansiRegex = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")

    fun stripAnsi(text: String): String = text.replace(ansiRegex, "")

    private fun testStamp(tag: String, type: String, delay: Int): Long {
        val key = "$tag|$type"
        val now = System.currentTimeMillis()
        val previous = itemTestTimes[key]
        val ts = if (previous != null && previous.first == delay) previous.second else now
        itemTestTimes[key] = delay to ts
        return ts
    }

    /** Config actually handed to the core, including the SSID/DNS injection. */
    @Volatile
    var runtimeConfig: String? = null
        private set

    @Volatile
    var runtimeConfigError: String? = null
        private set

    fun setRuntimeConfig(config: String, error: String?) {
        runtimeConfig = config
        runtimeConfigError = error
    }

    @Volatile
    var status: StatusMessage? = null
        private set

    @Volatile
    var clashMode: String = ""
        private set

    @Volatile
    var groups: List<GroupSnapshot> = emptyList()
        private set

    @Volatile
    var outbounds: List<ItemSnapshot> = emptyList()
        private set

    /**
     * Derived from [status] instead of a separate flag: the libbox command client can
     * reconnect underneath us without another connected() callback, and a stale flag
     * made /health report "connected": false while data was flowing.
     */
    val connected: Boolean get() = status != null

    /** One buffered log line. The seq is monotonic so clients can ask for what is new. */
    data class LogLine(
        val seq: Long,
        val level: Int,
        val message: String,
        val ts: Long,
        val runId: Long,
    )

    private val logs = ArrayDeque<LogLine>()
    private var logSeq = 0L
    private val logsLock = Any()

    private var connectionStore: Connections? = null
    private val connectionsLock = Any()

    private var client: CommandClient? = null

    @OptIn(DelicateCoroutinesApi::class)
    @Synchronized
    fun start() {
        // A reload tears the core connection down without telling us, so a non-null
        // client does not mean we are still attached: reconnect when disconnected.
        if (client != null) {
            if (connected) return
            runCatching { client?.disconnect() }
            client = null
        }
        val now = System.currentTimeMillis()
        runId++
        runStartedAt = now
        val created = CommandClient(
            GlobalScope,
            listOf(
                CommandClient.ConnectionType.Status,
                CommandClient.ConnectionType.Groups,
                CommandClient.ConnectionType.Outbounds,
                CommandClient.ConnectionType.Log,
                CommandClient.ConnectionType.ClashMode,
                CommandClient.ConnectionType.Connections,
            ),
            this,
            localOnly = true,
        )
        client = created
        created.connect()
    }

    /**
     * Drop the current command client and attach a fresh one. A service reload replaces
     * the core process without always emitting a disconnected() callback, so the old
     * client keeps "looking" connected while its event stream is dead — subscriptions
     * to logs and connections silently stop. Callers that restart the core must go
     * through here instead of start().
     */
    @Synchronized
    fun restart() {
        runCatching { client?.disconnect() }
        client = null
        start()
    }

    @Synchronized
    fun stop() {
        runCatching { client?.disconnect() }
        client = null
        status = null
        clashMode = ""
        groups = emptyList()
        outbounds = emptyList()
        synchronized(logsLock) { logs.clear() }
        synchronized(connectionsLock) { connectionStore = null }
    }

    override fun clearLogs() {
        synchronized(logsLock) { logs.clear() }
    }

    fun snapshotLogs(limit: Int, minLevel: Int, since: Long = 0L): List<LogLine> = synchronized(logsLock) {
        logs.asSequence()
            .filter { it.seq > since && it.level <= minLevel }
            .toList()
            .takeLast(limit)
    }

    fun lastLogSeq(): Long = synchronized(logsLock) { logSeq }

    fun rawConnectionCount(): Int = synchronized(connectionsLock) {
        connectionStore?.let {
            runCatching {
                it.query(ConnectionStateAll.toInt(), ConnectionSortByDate.toInt(), "", 0).items.size
            }.getOrElse { -2 }
        } ?: -1
    }

    fun snapshotConnections(): List<Connection> = synchronized(connectionsLock) {
        val store = connectionStore ?: return emptyList()
        store.query(ConnectionStateActive.toInt(), ConnectionSortByDate.toInt(), "", 0).items
            .filter { it.outboundType != "dns" }
            .map { Connection.from(it) }
            .filter { it.isActive }
    }

    override fun onDisconnected() {
        // The cached libbox objects are already invalid; reading them yields garbage
        // values (negative counters) instead of a clean "not connected".
        status = null
    }

    override fun onConnectionError(message: String) {
        status = null
    }

    override fun updateStatus(status: StatusMessage) {
        this.status = status
    }

    override fun updateGroups(newGroups: MutableList<io.nekohasekai.libbox.OutboundGroup>) {
        groups = newGroups.map { group ->
            val items = group.items.map { item ->
                ItemSnapshot(item.tag, item.type, item.urlTestDelay, testStamp(item.tag, item.type, item.urlTestDelay))
            }
            GroupSnapshot(group.tag, group.type, group.selected, items)
        }
    }

    override fun updateOutbounds(outbounds: List<io.nekohasekai.libbox.OutboundGroupItem>) {
        this.outbounds = outbounds.map {
            ItemSnapshot(it.tag, it.type, it.urlTestDelay, testStamp(it.tag, it.type, it.urlTestDelay))
        }
    }

    override fun initializeClashMode(modeList: List<String>, currentMode: String) {
        clashMode = currentMode
    }

    override fun updateClashMode(newMode: String) {
        clashMode = newMode
    }

    override fun appendLogs(message: List<LogEntry>) {
        synchronized(logsLock) {
            val now = System.currentTimeMillis()
            for (entry in message) {
                logs.addLast(LogLine(++logSeq, entry.level, stripAnsi(entry.message), now, runId))
                while (logs.size > MAX_LOGS) logs.removeFirst()
            }
        }
    }

    override fun writeConnectionEvents(events: ConnectionEvents) {
        synchronized(connectionsLock) {
            val store = connectionStore ?: checkNotNull(newConnections()).also { connectionStore = it }
            store.applyEvents(events)
        }
    }
}
