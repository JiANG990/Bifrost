package io.nekohasekai.sfa.mcp

import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogEntry
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.CommandTarget
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * JSON-RPC 2.0 dispatcher implementing the MCP tool surface of the app.
 */
object McpTools {

    private const val PROTOCOL_VERSION = "2025-06-18"

    /** Modern wire revision: server/discover handshake + per-request `_meta` envelope. */
    private const val MODERN_VERSION = "2026-07-28"

    /** Versions we can actually speak, newest first. */
    private val SUPPORTED_VERSIONS =
        listOf(MODERN_VERSION, "2025-06-18", "2025-03-26", "2024-11-05")
    private const val SERVER_NAME = "Bifrost"
    private const val SERVER_VERSION = "1.0.0"

    fun health(): String = JSONObject()
        .put("ok", true)
        .put("server", SERVER_NAME)
        .put("core", Libbox.version())
        .put("connected", McpState.connected)
        .toString()

    fun handle(body: String): String {
        val request = try {
            JSONObject(body)
        } catch (e: Exception) {
            return McpServer.jsonRpcError(null, -32700, "parse error")
        }
        val id = if (request.has("id")) request.get("id") else null
        val method = request.optString("method")
        val params = request.optJSONObject("params") ?: JSONObject()
        return when (method) {
            "initialize" -> result(id, JSONObject()
                .put("protocolVersion", negotiateVersion(params.optString("protocolVersion")))
                .put("capabilities", JSONObject().put("tools", JSONObject()))
                .put("serverInfo", JSONObject().put("name", SERVER_NAME).put("version", SERVER_VERSION)))
            "notifications/initialized" -> "{}"
            "ping" -> result(id, JSONObject())
            // 2026-07-28 handshake: the modern client probes with this instead of initialize.
            "server/discover" -> result(id, discover())
            "tools/list" -> result(
                id,
                JSONObject()
                    .put("ttlMs", 0)
                    .put("cacheScope", "private")
                    .put("tools", toolList()),
            )
            "tools/call" -> callTool(id, params)
            else -> McpServer.jsonRpcError(id, -32601, "method not found: $method")
        }
    }

    /** Echo a version we speak; otherwise advertise our newest one. */
    private fun negotiateVersion(requested: String): String =
        if (requested in SUPPORTED_VERSIONS) requested else PROTOCOL_VERSION

    /** 2026-07-28 requires resultType on every result; legacy clients ignore the extra key. */
    private fun result(id: Any?, payload: JSONObject): String {
        if (!payload.has("resultType")) payload.put("resultType", "complete")
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("result", payload)
            .toString()
    }

    /** server/discover payload: which revisions we speak, and the tool surface we expose. */
    private fun discover(): JSONObject = JSONObject()
        .put("supportedVersions", JSONArray(SUPPORTED_VERSIONS))
        .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
        .put("ttlMs", 0)
        .put("cacheScope", "private")
        .put("instructions", "$SERVER_NAME VPN control surface")

    private fun text(id: Any?, payload: Any): String {
        val body = JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))
            .put("isError", false)
        return result(id, body)
    }

    private fun failure(id: Any?, message: String): String {
        val payload = JSONObject().put("error", message)
        val body = JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))
            .put("isError", true)
        return result(id, body)
    }

    private fun callTool(id: Any?, params: JSONObject): String {
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        return try {
            text(id, execute(name, args))
        } catch (e: Exception) {
            failure(id, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun execute(name: String, args: JSONObject): Any = when (name) {
        "status" -> status()
        "outbounds" -> outbounds()
        "connections" -> connections(args)
        "logs" -> logs(args)
        "reload" -> reload()
        "current_network" -> currentNetwork()
        "rollback_profile" -> rollbackProfile(args)
        "diagnose" -> diagnose(args)
        "profiles" -> profiles()
        "get_profile" -> getProfile(args)
        "runtime_config" -> runtimeConfig(args)
        "update_profile" -> updateProfile(args)
        "device" -> device()
        "health" -> JSONObject(health())
        "dns_query" -> dnsQuery(args)
        "probe" -> probe(args)
        "ssid_mode" -> ssidMode(args)
        "update_state" -> updateState()
        "select_outbound" -> selectOutbound(args)
        "close_connection" -> closeConnection(args)
        "close_all_connections" -> closeAllConnections()
        "set_clash_mode" -> setClashMode(args)
        "url_test" -> urlTest(args)
        "service" -> service(args)
        "set_profile" -> setProfile(args)
        else -> throw IllegalArgumentException("unknown tool: $name")
    }

    // ---- read tools -------------------------------------------------------

    private fun status(): JSONObject {
        val status = McpState.status
        return JSONObject()
            .put("connected", McpState.connected)
            .put("coreVersion", Libbox.version())
            .put("clashMode", McpState.clashMode)
            .put("uplink", status?.uplink ?: 0L)
            .put("downlink", status?.downlink ?: 0L)
            .put("uplinkTotal", status?.uplinkTotal ?: 0L)
            .put("downlinkTotal", status?.downlinkTotal ?: 0L)
            .put("selectedProfile", runBlocking { Settings.selectedProfile })
    }

    private fun outbounds(): JSONObject {
        val groups = JSONArray()
        for (group in McpState.groups) {
            val items = JSONArray()
            for (item in group.items) {
                items.put(
                    JSONObject()
                        .put("tag", item.tag)
                        .put("type", item.type)
                        .put("urlTestDelay", item.urlTestDelay),
                )
            }
            groups.put(
                JSONObject()
                    .put("tag", group.tag)
                    .put("type", group.type)
                    .put("selected", group.selected)
                    .put("items", items),
            )
        }
        return JSONObject().put("groups", groups).put("count", groups.length())
    }

    private fun connections(args: JSONObject): JSONObject {
        val limit = args.optInt("limit", 50).coerceIn(1, 500)
        val search = args.optString("search").lowercase()
        val all = McpState.snapshotConnections()
            .asSequence()
            .filter { search.isEmpty() || it.displayDestination.lowercase().contains(search) || it.outbound.lowercase().contains(search) }
            .sortedByDescending { it.createdAt }
            .toList()
        val items = JSONArray()
        for (connection in all.take(limit)) {
            items.put(
                JSONObject()
                    .put("id", connection.id)
                    .put("network", connection.network)
                    .put("source", connection.source)
                    .put("destination", connection.destination)
                    .put("domain", connection.domain)
                    .put("rule", connection.rule)
                    .put("outbound", connection.outbound)
                    .put("outboundType", connection.outboundType)
                    .put("chain", JSONArray(connection.chain))
                    .put("upload", connection.upload)
                    .put("download", connection.download)
                    .put("createdAt", connection.createdAt),
            )
        }
        return JSONObject().put("total", all.size).put("count", items.length())
            .put("storeSize", McpState.rawConnectionCount()).put("items", items)
    }

    private fun logs(args: JSONObject): JSONObject {
        val limit = args.optInt("limit", 100).coerceIn(1, 1000)
        val since = args.optLong("since", 0L)
        val minLevel = when (args.optString("level").lowercase()) {
            "trace" -> 6
            "debug" -> 5
            "warn", "warning" -> 3
            "error" -> 2
            "fatal" -> 1
            else -> 4
        }
        val grep = args.optString("grep").trim()
        val items = JSONArray()
        var seen = 0
        val snapshot = McpState.snapshotLogs(3000, minLevel, since)
        for (entry in snapshot.asReversed()) {
            if (grep.isNotEmpty() && !entry.message.contains(grep, ignoreCase = true)) continue
            items.put(JSONObject().put("seq", entry.seq).put("level", entry.level).put("message", entry.message))
            seen++
            if (seen >= limit) break
        }
        val ordered = JSONArray()
        for (i in items.length() - 1 downTo 0) ordered.put(items.get(i))
        return JSONObject()
            .put("count", ordered.length())
            .put("cursor", McpState.lastLogSeq())
            .put("items", ordered)
    }

    private fun profiles(): JSONObject {
        val selected = runBlocking { Settings.selectedProfile }
        val list = runBlocking { ProfileManager.list() }
        val items = JSONArray()
        for (profile in list) {
            items.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("type", profile.typed.type.name)
                    .put("remoteURL", profile.typed.remoteURL)
                    .put("lastUpdated", profile.typed.lastUpdated.time)
                    .put("selected", profile.id == selected),
            )
        }
        return JSONObject().put("selected", selected).put("count", items.length()).put("items", items)
    }

    private fun runtimeConfig(args: JSONObject): JSONObject {
        val maxChars = args.optInt("maxChars", 20_000).coerceIn(1000, 200_000)
        val content = McpState.runtimeConfig ?: ""
        return JSONObject()
            .put("available", content.isNotEmpty())
            .put("error", McpState.runtimeConfigError ?: JSONObject.NULL)
            .put("size", content.length)
            .put("truncated", content.length > maxChars)
            .put("content", content.take(maxChars))
    }

    private fun getProfile(args: JSONObject): JSONObject {
        val id = args.optLong("id", -1L)
        require(id > 0) { "id is required" }
        val profile = runBlocking { ProfileManager.get(id) } ?: throw IllegalArgumentException("profile not found: $id")
        require(!profile.typed.path.contains("..") && File(profile.typed.path).isAbsolute) {
            "profile path is not allowed"
        }
        val file = File(profile.typed.path)
        val content = if (file.exists()) file.readText() else ""
        val maxChars = args.optInt("maxChars", 20_000).coerceIn(1000, 200_000)
        return JSONObject()
            .put("id", profile.id)
            .put("name", profile.name)
            .put("path", profile.typed.path)
            .put("size", content.length)
            .put("truncated", content.length > maxChars)
            .put("content", content.take(maxChars))
    }

    // ---- write tools ------------------------------------------------------

    /** Runs [block] on a fresh standalone client, always releasing the Go object. */
    private inline fun <T> withStandaloneClient(block: (io.nekohasekai.libbox.CommandClient) -> T): T {
        val client = CommandTarget.standaloneClient()
        return try {
            block(client)
        } finally {
            runCatching { client.disconnect() }
        }
    }

    private fun selectOutbound(args: JSONObject): JSONObject {
        val group = args.optString("group")
        val item = args.optString("item")
        require(group.isNotEmpty() && item.isNotEmpty()) { "group and item are required" }
        val known = McpState.groups.firstOrNull { it.tag == group }
            ?: throw IllegalArgumentException("unknown group: $group")
        if (known.items.none { it.tag == item }) throw IllegalArgumentException("unknown item: $item")
        withStandaloneClient { it.selectOutbound(group, item) }
        return JSONObject().put("ok", true).put("group", group).put("selected", item)
    }

    private fun closeConnection(args: JSONObject): JSONObject {
        val id = args.optString("id")
        require(id.isNotEmpty()) { "id is required" }
        withStandaloneClient { it.closeConnection(id) }
        return JSONObject().put("ok", true).put("closed", id)
    }

    private fun closeAllConnections(): JSONObject {
        withStandaloneClient { it.closeConnections() }
        return JSONObject().put("ok", true)
    }

    private fun setClashMode(args: JSONObject): JSONObject {
        val mode = args.optString("mode").lowercase()
        require(mode.isNotEmpty()) { "mode is required" }
        require(mode == "rule" || mode == "global" || mode == "direct") {
            "mode must be rule, global or direct"
        }
        withStandaloneClient { it.setClashMode(mode) }
        return JSONObject().put("ok", true).put("mode", mode)
    }

    private fun urlTest(args: JSONObject): JSONObject {
        val tag = args.optString("tag")
        require(tag.isNotEmpty()) { "tag is required" }
        val known = McpState.groups.any { g -> g.items.any { it.tag == tag } } ||
            McpState.outbounds.any { it.tag == tag }
        if (!known && McpState.groups.isNotEmpty()) throw IllegalArgumentException("unknown outbound: $tag")
        withStandaloneClient { it.urlTest(tag) }
        return JSONObject().put("ok", true).put("tag", tag)
    }

    private fun service(args: JSONObject): JSONObject {
        when (args.optString("action")) {
            "start" -> BoxService.start()
            "stop" -> BoxService.stop()
            "restart" -> {
                BoxService.stop()
                BoxService.start()
            }
            else -> throw IllegalArgumentException("action must be start, stop or restart")
        }
        return JSONObject().put("ok", true).put("action", args.optString("action"))
    }

    private fun setProfile(args: JSONObject): JSONObject {
        val id = args.optLong("id", -1L)
        require(id > 0) { "id is required" }
        val profile = runBlocking { ProfileManager.get(id) } ?: throw IllegalArgumentException("profile not found: $id")
        runBlocking { Settings.selectedProfile = profile.id }
        return JSONObject().put("ok", true).put("selected", profile.id).put("name", profile.name)
    }

    private fun updateProfile(args: JSONObject): JSONObject {
        val id = args.optLong("id", -1L)
        require(id > 0) { "id is required" }
        val content = args.optString("content")
        require(content.isNotBlank()) { "content is required" }
        val profile = runBlocking { ProfileManager.get(id) }
            ?: throw IllegalArgumentException("profile not found: $id")
        val path = profile.typed.path
        require(!path.contains("..") && File(path).isAbsolute) { "profile path is not allowed" }
        // Parse before writing so a malformed config never replaces a working one.
        org.json.JSONObject(content)
        val file = File(path)
        if (file.isFile) runCatching { file.copyTo(File("$path.bak"), overwrite = true) }
        file.writeText(content)
        var reloaded = false
        if (args.optBoolean("reload", true) && McpState.connected) {
            BoxService.launchReload()
            reloaded = true
        }
        return JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("path", path)
            .put("size", content.length)
            .put("reloaded", reloaded)
    }

    private fun reload(): JSONObject {
        BoxService.launchReload()
        return JSONObject().put("ok", true).put("reloaded", true)
    }

    private fun currentNetwork(): JSONObject {
        val app = io.nekohasekai.sfa.Application.application
        val cm = app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager
        val transports = JSONArray()
        var wifiNetwork: android.net.Network? = null
        var ethernetNetwork: android.net.Network? = null
        var cellularNetwork: android.net.Network? = null
        var primaryCaps: android.net.NetworkCapabilities? = null
        var vpnActive = false
        val seen = HashSet<String>()
        if (cm != null) {
            runCatching {
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                        vpnActive = true
                        continue
                    }
                    val type = when {
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                        else -> null
                    } ?: continue
                    if (seen.add(type)) transports.put(type)
                    when (type) {
                        "wifi" -> wifiNetwork = network
                        "ethernet" -> ethernetNetwork = network
                        "cellular" -> cellularNetwork = network
                    }
                }
            }
        }
        // allNetworks has no meaningful order: pick by priority instead of "first seen",
        // otherwise a phone on Wi-Fi with mobile data on reports cellular. A Wi-Fi entry
        // can also linger after the link drops, so require a real association.
        @Suppress("DEPRECATION")
        val wifiAssociated = runCatching {
            val wm = app.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE)
                as? android.net.wifi.WifiManager
            wm != null && wm.isWifiEnabled && (wm.connectionInfo?.networkId ?: -1) >= 0
        }.getOrDefault(false)
        val primary: android.net.Network? =
            (if (wifiAssociated) wifiNetwork else null) ?: ethernetNetwork ?: cellularNetwork
        if (cm != null && primary != null) primaryCaps = cm.getNetworkCapabilities(primary)
        val onWifi = primaryCaps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        val ssid = if (!onWifi) {
            null
        } else {
            runCatching {
                val wifi = app.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE)
                    as? android.net.wifi.WifiManager
                @Suppress("DEPRECATION")
                val raw = wifi?.connectionInfo?.ssid?.trim('"')
                raw
            }.getOrNull()?.takeUnless { it.isEmpty() || it == "<unknown ssid>" }
        }
        val dnsServers = JSONArray()
        val gateway = ArrayList<String>()
        val network = primary
        if (cm != null && network != null) {
            runCatching {
                val lp = cm.getLinkProperties(network) ?: return@runCatching
                lp.dnsServers.forEach { dnsServers.put(it.hostAddress ?: "") }
                for (route in lp.routes) {
                    if (!route.isDefaultRoute) continue
                    val gw = route.gateway ?: continue
                    val addr = gw.hostAddress ?: continue
                    // IPv4 first: a v6 link-local gateway is not useful to the caller.
                    if (gw is java.net.Inet4Address) gateway.add(0, addr) else gateway.add(addr)
                }
            }
        }
        return JSONObject()
            .put("transports", transports)
            .put("wifi", onWifi)
            .put("cellular", primaryCaps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true)
            .put("vpnActive", vpnActive)
            .put("ssid", ssid ?: JSONObject.NULL)
            .put("dnsServers", dnsServers)
            .put("gateway", JSONArray(gateway.distinct()))
            .put("ssidModeEnabled", Settings.ssidModeEnabled)
            .put("ssidModeDnsEnabled", Settings.ssidModeDnsEnabled)
    }

    private fun rollbackProfile(args: JSONObject): JSONObject {
        val id = args.optLong("id", -1L)
        require(id > 0) { "id is required" }
        val profile = runBlocking { ProfileManager.get(id) }
            ?: throw IllegalArgumentException("profile not found: $id")
        val path = profile.typed.path
        require(!path.contains("..") && File(path).isAbsolute) { "profile path is not allowed" }
        val backup = File("$path.bak")
        require(backup.isFile) { "no backup for profile $id" }
        val content = backup.readText()
        org.json.JSONObject(content)
        File(path).writeText(content)
        var reloaded = false
        if (args.optBoolean("reload", true)) {
            BoxService.launchReload()
            reloaded = true
        }
        return JSONObject().put("ok", true).put("id", id).put("size", content.length).put("reloaded", reloaded)
    }

    private fun diagnose(args: JSONObject): JSONObject {
        val hosts = args.optJSONArray("hosts")
        val names = if (hosts == null || hosts.length() == 0) {
            arrayOf("www.baidu.com", "www.google.com")
        } else {
            Array(hosts.length()) { hosts.getString(it) }
        }
        val results = JSONArray()
        for (name in names) {
            val started = System.currentTimeMillis()
            val addresses = JSONArray()
            var error: String? = null
            try {
                for (address in java.net.InetAddress.getAllByName(name)) {
                    address.hostAddress?.let { addresses.put(it) }
                }
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            results.put(
                JSONObject()
                    .put("name", name)
                    .put("ok", error == null)
                    .put("addresses", addresses)
                    .put("ms", System.currentTimeMillis() - started)
                    .put("error", error ?: JSONObject.NULL),
            )
        }
        val errors = JSONArray()
        for (entry in McpState.snapshotLogs(40, 3).asReversed()) {
            errors.put(JSONObject().put("seq", entry.seq).put("level", entry.level).put("message", entry.message))
        }
        var dnsFinal: Any = JSONObject.NULL
        var dnsServerTags = JSONArray()
        runCatching {
            val runtime = org.json.JSONObject(McpState.runtimeConfig ?: "{}")
            val dns = runtime.optJSONObject("dns")
            if (dns != null) {
                dnsFinal = dns.optString("final", "")
                val servers = dns.optJSONArray("servers") ?: JSONArray()
                for (i in 0 until servers.length()) {
                    servers.optJSONObject(i)?.optString("tag")?.let { dnsServerTags.put(it) }
                }
            }
        }
        return JSONObject()
            .put("status", status())
            .put("network", currentNetwork())
            .put("dnsFinal", dnsFinal)
            .put("dnsServerTags", dnsServerTags)
            .put("resolved", results)
            .put("recentWarnings", errors)
    }

    private fun device(): JSONObject {
        val app = io.nekohasekai.sfa.Application.application
        return JSONObject()
            .put("packageName", app.packageName)
            .put("versionName", io.nekohasekai.sfa.BuildConfig.VERSION_NAME)
            .put("versionCode", io.nekohasekai.sfa.BuildConfig.VERSION_CODE)
            .put("sdkInt", android.os.Build.VERSION.SDK_INT)
            .put("brand", android.os.Build.BRAND)
            .put("model", android.os.Build.MODEL)
            .put("coreVersion", Libbox.version())
            .put("connected", McpState.connected)
            .put("mcpPort", Settings.mcpServerPort)
            .put("mcpAllowLan", Settings.mcpServerAllowLan)
            .put("mcpAllowCidrs", Settings.mcpServerAllowedCidrs)
            .put("mcpTokenSet", Settings.mcpServerToken.isNotBlank())
    }

    private fun dnsQuery(args: JSONObject): JSONObject {
        val name = args.optString("name").trim()
        require(name.isNotEmpty()) { "name is required" }
        val started = System.currentTimeMillis()
        val addresses = ArrayList<String>()
        var error: String? = null
        try {
            for (address in java.net.InetAddress.getAllByName(name)) {
                address.hostAddress?.let { addresses.add(it) }
            }
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        }
        return JSONObject()
            .put("name", name)
            .put("ok", addresses.isNotEmpty())
            .put("addresses", JSONArray(addresses))
            .put("ms", System.currentTimeMillis() - started)
            .put("error", error ?: JSONObject.NULL)
    }

    private fun probe(args: JSONObject): JSONObject {
        val host = args.optString("host").trim()
        require(host.isNotEmpty()) { "host is required" }
        val port = args.optInt("port", 443).coerceIn(1, 65535)
        val timeout = args.optInt("timeoutMs", 3000).coerceIn(200, 15000)
        val started = System.currentTimeMillis()
        return try {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress(host, port), timeout)
            }
            JSONObject().put("ok", true).put("host", host).put("port", port)
                .put("ms", System.currentTimeMillis() - started)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("host", host).put("port", port)
                .put("ms", System.currentTimeMillis() - started)
                .put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun ssidMode(args: JSONObject): JSONObject {
        if (args.optString("action", "get").equals("set", ignoreCase = true)) {
            val list = args.optString("list")
            require(list.isNotBlank()) { "list is required when action=set" }
            Settings.ssidModeList = list
            if (args.has("enabled")) Settings.ssidModeEnabled = args.optBoolean("enabled")
            if (args.has("dns")) Settings.ssidModeDnsEnabled = args.optBoolean("dns")
            if (args.optBoolean("reload", true) && McpState.connected) BoxService.launchReload()
        }
        return JSONObject()
            .put("enabled", Settings.ssidModeEnabled)
            .put("dnsEnabled", Settings.ssidModeDnsEnabled)
            .put("list", Settings.ssidModeList)
    }

    private fun updateState(): JSONObject {
        val info = io.nekohasekai.sfa.update.UpdateState.updateInfo.value
        val apk = io.nekohasekai.sfa.update.UpdateState.cachedApkFile.value
        return JSONObject()
            .put("hasUpdate", io.nekohasekai.sfa.update.UpdateState.hasUpdate.value)
            .put("isChecking", io.nekohasekai.sfa.update.UpdateState.isChecking.value)
            .put("isDownloading", io.nekohasekai.sfa.update.UpdateState.isDownloading.value)
            .put("downloadError", io.nekohasekai.sfa.update.UpdateState.downloadError.value ?: JSONObject.NULL)
            .put(
                "latest",
                info?.let {
                    JSONObject().put("versionCode", it.versionCode).put("versionName", it.versionName)
                        .put("downloadUrl", it.downloadUrl).put("fileSize", it.fileSize)
                } ?: JSONObject.NULL,
            )
            .put(
                "cachedApk",
                apk?.let {
                    JSONObject().put("path", it.absolutePath).put("size", it.length())
                        .put("mtime", it.lastModified())
                } ?: JSONObject.NULL,
            )
            .put("installStatus", io.nekohasekai.sfa.update.UpdateState.installStatus.value.toString())
    }

    // ---- schema -----------------------------------------------------------

    private fun schema(vararg required: String): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject())
        .also { obj ->
            if (required.isNotEmpty()) obj.put("required", JSONArray(required.toList()))
        }

    private fun param(
        obj: JSONObject,
        name: String,
        type: String,
        description: String,
        default: Any? = null,
    ): JSONObject {
        val properties = obj.getJSONObject("properties")
        val property = JSONObject().put("type", type).put("description", description)
        if (default != null) property.put("default", default)
        properties.put(name, property)
        return obj
    }

    private fun tool(
        name: String,
        description: String,
        inputSchema: JSONObject,
    ): JSONObject = JSONObject()
        .put("name", name)
        .put("description", description)
        .put("inputSchema", inputSchema)

    private fun toolList(): JSONArray = JSONArray()
        .put(tool("status", "Running state of the VPN core: connected, core version, live traffic, clash mode, selected profile.", schema()))
        .put(tool("health", "Cheap liveness probe: ok flag, server name, core version and connected state.", schema()))
        .put(tool("outbounds", "All outbound groups (selectors, url-test) with their items and last measured delay.", schema()))
        .put(
            tool(
                "connections",
                "Active proxied connections, newest first, with rule, outbound and chain.",
                schema()
                    .let { param(it, "limit", "integer", "Maximum connections to return (1-500).", 50) }
                    .let { param(it, "search", "string", "Case-insensitive filter on destination/domain/outbound.") },
            ),
        )
        .put(
            tool(
                "logs",
                "Recent core log lines buffered in the app.",
                schema()
                    .let { param(it, "limit", "integer", "Maximum lines (1-500).", 100) }
                    .let { param(it, "level", "string", "Minimum level: debug, info, warn, error.", "info") }
                    .let { param(it, "grep", "string", "Only return lines containing this text (case-insensitive).") }
                    .let { param(it, "since", "integer", "Only return lines with a seq greater than this cursor.") },
            ),
        )
        .put(tool("profiles", "Configuration profiles with type, subscription URL and which one is selected.", schema()))
        .put(
            tool(
                "get_profile",
                "Read the raw JSON of one profile (truncated to maxChars).",
                schema("id")
                    .let { param(it, "id", "integer", "Profile id from the profiles tool.") }
                    .let { param(it, "maxChars", "integer", "Maximum characters to return.", 20000) },
            ),
        )
        .put(
            tool(
                "runtime_config",
                "The config actually handed to the core, including SSID and gateway DNS injection.",
                schema().let { param(it, "maxChars", "integer", "Maximum characters to return.", 20000) },
            ),
        )
        .put(
            tool(
                "update_profile",
                "Replace a profile's JSON, validate it, optionally reload the core.",
                schema("id", "content")
                    .let { param(it, "id", "integer", "Profile id from the profiles tool.") }
                    .let { param(it, "content", "string", "Full JSON config text.") }
                    .let { param(it, "reload", "boolean", "Reload the core after writing.", true) },
            ),
        )
        .put(tool("reload", "Reload the running core with the current profile.", schema()))
        .put(
            tool(
                "current_network",
                "The physical network right now: transports, SSID, VPN state, gateway and system DNS.",
                schema(),
            ),
        )
        .put(
            tool(
                "rollback_profile",
                "Restore the backup written before the last update_profile call.",
                schema("id")
                    .let { param(it, "id", "integer", "Profile id") }
                    .let { param(it, "reload", "boolean", "Reload the core after restoring.", true) },
            ),
        )
        .put(
            tool(
                "diagnose",
                "One-shot report: core status, current network, DNS final/tags, name resolution timings and recent warnings.",
                schema()
                    .let { param(it, "hosts", "array", "Names to resolve; defaults to www.baidu.com and www.google.com.") },
            ),
        )
        .put(tool("device", "App, device, core and MCP server facts.", schema()))
        .put(
            tool(
                "dns_query",
                "Resolve a name with the device resolver and report addresses and latency.",
                schema("name").let { param(it, "name", "string", "Hostname, e.g. www.google.com") },
            ),
        )
        .put(
            tool(
                "ssid_mode",
                "Read or replace the SSID routing mapping and the gateway DNS switch.",
                schema()
                    .let { param(it, "action", "string", "get or set.", "get") }
                    .let { param(it, "list", "string", "Mapping lines, one 'SSID=mode' per line (mode: direct|global).") }
                    .let { param(it, "enabled", "boolean", "Enable SSID mode.") }
                    .let { param(it, "dns", "boolean", "Point DNS at the gateway on those networks.") }
                    .let { param(it, "reload", "boolean", "Reload the core after writing.", true) },
            ),
        )
        .put(tool("update_state", "In-app update state: latest version, cached APK and install status.", schema()))
        .put(
            tool(
                "probe",
                "Open a TCP connection to host:port and report latency or the error.",
                schema("host")
                    .let { param(it, "host", "string", "Hostname or IP") }
                    .let { param(it, "port", "integer", "TCP port.", 443) }
                    .let { param(it, "timeoutMs", "integer", "Connect timeout in ms.", 3000) },
            ),
        )
        .put(
            tool(
                "select_outbound",
                "Select an item inside an outbound group.",
                schema("group", "item")
                    .let { param(it, "group", "string", "Group tag, e.g. 🚀 出国") }
                    .let { param(it, "item", "string", "Item tag inside the group") },
            ),
        )
        .put(
            tool(
                "close_connection",
                "Close one active connection by id.",
                schema("id").let { param(it, "id", "string", "Connection id from the connections tool.") },
            ),
        )
        .put(tool("close_all_connections", "Close every active connection.", schema()))
        .put(
            tool(
                "set_clash_mode",
                "Switch the clash mode (rule / global / direct).",
                schema("mode").let { param(it, "mode", "string", "Target clash mode") },
            ),
        )
        .put(
            tool(
                "url_test",
                "Trigger a latency test for an outbound group or item.",
                schema("tag").let { param(it, "tag", "string", "Group or outbound tag") },
            ),
        )
        .put(
            tool(
                "service",
                "Start, stop or restart the VPN core.",
                schema("action").let { param(it, "action", "string", "start, stop or restart") },
            ),
        )
        .put(
            tool(
                "set_profile",
                "Select a profile as the active configuration. Restart the service afterwards to apply.",
                schema("id").let { param(it, "id", "integer", "Profile id") },
            ),
        )
}
