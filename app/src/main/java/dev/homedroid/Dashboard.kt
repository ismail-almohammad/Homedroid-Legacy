package dev.homedroid

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.security.MessageDigest

/**
 * The web dashboard: a single-page UI (assets/dashboard.html) plus a JSON API to manage
 * modules, apps and deployments. Runs inside [ServerService], beside the supervisor, so
 * restarting services doesn't take it down.
 *
 * Auth: log in with the dashboard password (shown in the app) for a session cookie, or send
 * it as "Authorization: Bearer <password>" from scripts.
 */
class Dashboard(private val ctx: Context) {
    private val cfg = Config(ctx)
    private val paths = Paths(ctx)
    private val apps = Apps(ctx, paths)
    private val deploys = Deploys(ctx, paths)
    private val deployApi = DeployApi(ctx, paths)
    private val alpine = Alpine(ctx, paths)
    private val files = FileBrowser(ctx, paths)
    private val ssh = SshAdmin(paths, alpine)
    private val auth = AuthSecurity(cfg.dashboardAuth, persist = { cfg.dashboardAuth = it })
    private val lowRam = Compat.isLowRamDevice(ctx)
    // Room for live views and downloads forwarded to other phones, which hold a thread each.
    private val http = Http(cfg.dashboardPort, threads = LegacyProfileCore.httpMaxThreads(32, lowRam), handler = ::handle)
    @Volatile private var port80Http: Http? = null
    private val cluster = Cluster(ctx) { r, peer -> route(r, peer) }
    private val network = NetworkTools(ctx, paths)
    private val ai = Ai(ctx)
    private val solver = Solver(ctx, cfg)
    private val wol = WakeOnLan(ctx, cfg)
    private val mail = Mail(cfg, apps, alpine)
    private val repeater = WifiRepeater.get(ctx)
    private val routines = Routines(ctx, ai)
    private val databases = Databases(paths, files, apps, deploys, alpine)
    private val mcp = Mcp(ctx, cfg, files, ai) { route(it) }
    private val firewall: Firewall = Firewall(ctx) { domains.apply() }
    private val domains: Domains = Domains(ctx, paths, deploys, apps) { firewall.rules }
    private val ddns = Ddns(ctx)
    private val uiPrefs = UiPrefs(java.io.File(paths.root, "ui-prefs.json"))
    private val directShare = DirectShare(lanNetworks = ::shareNetworks)
    private val lanDrop = LanDrop(lanNetworks = ::shareNetworks)
    private val calendar = CalendarStore(java.io.File(paths.root, "calendar-events.json"), lanNetworks = ::shareNetworks)

    private val appPkgInfo by lazy { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }
    private val appEtag by lazy { "\"${appPkgInfo.lastUpdateTime}\"" }
    private val appVersionName by lazy { appPkgInfo.versionName ?: "" }
    private val ociArch by lazy { runCatching { Oci.archFor(paths.libDir) }.getOrDefault("arm") }
    private val faviconSvg by lazy { ctx.assets.open("favicon.svg").use { it.readBytes() } }
    private val assetCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    fun start() {
        http.start()
        // Opportunistic zero-port HTTP listener on TCP 80 (works automatically when rooted with
        // CAP_NET_BIND_SERVICE or on kernels >= 4.11 with ip_unprivileged_port_start <= 80;
        // fails fast and silently on stock unrooted Android 7.0 Kernel 3.18).
        port80Http = runCatching {
            Http(80, threads = 6, handler = ::handle).also { it.start() }
        }.getOrNull()
        port80Bound = port80Http != null
        phoneInstance = this
        // Pre-warm gzipped dashboard, drop & calendar assets in background so first visit is instant.
        Thread({
            runCatching { pageGzip }
            runCatching { dropPageGzip }
            runCatching { dropScriptGzip }
            runCatching { calendarPageGzip }
            runCatching { calendarScriptGzip }
        }, "dashboard-warm").apply { isDaemon = true; start() }
        ai.start()
        solver.start()
        routines.start()
        domains.start()
        ddns.start()
        repeater.resume()
        if (!lowRam || cluster.state.peers().isNotEmpty()) {
            try {
                cluster.start()
            } catch (e: java.io.IOException) {
                Jobs.line("cluster port could not open: ${e.message}")
            }
        }
    }

    fun stop() {
        if (phoneInstance === this) phoneInstance = null
        port80Bound = false
        runCatching { port80Http?.stop() }
        port80Http = null
        routines.stop()
        repeater.suspend()
        ddns.stop()
        ai.stop()
        solver.stop()
        network.stop()
        databases.close()
        cluster.stop()
        DesktopLink.closeIfInitialized()
        lanDrop.close()
        http.stop()
    }

    private fun shareNetworks(): List<Cidr> = runCatching {
        val connectivity = ctx.getSystemService(ConnectivityManager::class.java)
        connectivity.allNetworks.flatMap { network ->
            val capabilities = connectivity.getNetworkCapabilities(network)
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true &&
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) != true) return@flatMap emptyList()
            connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull { link ->
                FirewallCore.parseCidr("${link.address.hostAddress}/${link.prefixLength}")?.takeIf { it.prefix > 0 }
            }
        }
    }.getOrDefault(emptyList())

    private fun handle(r: Request): Response {
        // Loopback (the phone itself) is never blocked; see FirewallCore.allows.
        if (!firewall.allows(r)) return Response.error(403, "This address is blocked by the dashboard firewall")
        if (r.path == DirectShare.API || r.path.startsWith("${DirectShare.API}/")) {
            return directShare.handle(r) { authorized(r) }
        }
        if (r.path == LanDrop.API || r.path.startsWith("${LanDrop.API}/")) {
            return lanDrop.handle(r)
        }
        if (r.path == CalendarStore.API || r.path.startsWith("${CalendarStore.API}/")) {
            return calendar.handle(r)
        }
        if (r.method == "GET") when (r.path) {
            "/share", "/share/" -> return Response(200, sharePage, "text/html; charset=utf-8", DirectShare.PAGE_HEADERS)
            "/share/app.js" -> return Response(200, shareScript, "text/javascript; charset=utf-8", DirectShare.PAGE_HEADERS)
            "/drop", "/drop/" -> {
                if (!LanDropCore.isLocalRequest(r.remote, r.headers, shareNetworks())) {
                    return Response.error(403, "Austausch ist nur im lokalen Netzwerk verfügbar")
                }
                return cachedLocalAppAsset(r, "text/html; charset=utf-8", dropPage, dropPageGzip, LanDrop.PAGE_HEADERS)
            }
            "/drop/app.js" -> {
                if (!LanDropCore.isLocalRequest(r.remote, r.headers, shareNetworks())) {
                    return Response.error(403, "Austausch ist nur im lokalen Netzwerk verfügbar")
                }
                return cachedLocalAppAsset(r, "text/javascript; charset=utf-8", dropScript, dropScriptGzip, LanDrop.PAGE_HEADERS)
            }
            "/calendar", "/calendar/" -> {
                if (!LanDropCore.isLocalRequest(r.remote, r.headers, shareNetworks())) {
                    return Response.error(403, "Der Kalender ist nur im lokalen Netzwerk erreichbar")
                }
                return cachedLocalAppAsset(r, "text/html; charset=utf-8", calendarPage, calendarPageGzip, CalendarStore.PAGE_HEADERS)
            }
            "/calendar/app.js" -> {
                if (!LanDropCore.isLocalRequest(r.remote, r.headers, shareNetworks())) {
                    return Response.error(403, "Der Kalender ist nur im lokalen Netzwerk erreichbar")
                }
                return cachedLocalAppAsset(r, "text/javascript; charset=utf-8", calendarScript, calendarScriptGzip, CalendarStore.PAGE_HEADERS)
            }
        }
        if (r.method == "GET" && (r.path == "/" || r.path == "/index.html")) return page(r)
        if (r.method == "GET" && r.path == "/manifest.webmanifest") {
            val hdrs = mapOf("ETag" to appEtag, "Cache-Control" to "public, max-age=604800")
            if (r.headers["if-none-match"] == appEtag) return Response(304, ByteArray(0), "application/manifest+json; charset=utf-8", hdrs)
            return Response(200, MANIFEST_BYTES, "application/manifest+json; charset=utf-8", hdrs)
        }
        if (r.method == "GET" && r.path == "/favicon.svg") {
            val hdrs = mapOf("ETag" to appEtag, "Cache-Control" to "public, max-age=604800, immutable")
            if (r.headers["if-none-match"] == appEtag) return Response(304, ByteArray(0), "image/svg+xml", hdrs)
            return Response(200, faviconSvg, "image/svg+xml", hdrs)
        }
        if (r.method == "GET" && r.path.startsWith("/vendor/")) return vendor(r)
        if (r.method == "GET" && r.path.startsWith("/guides/")) return pngAsset(r, "guides", r.path.removePrefix("/guides/"))
        if (r.method == "GET" && r.path.startsWith("/module-icons/")) {
            return pngAsset(r, "module-icons", r.path.removePrefix("/module-icons/"))
        }
        if (r.path.startsWith("/desktop/v1/")) return DesktopLink.get(ctx).handle(r)
        // MCP clients use their own token, not a dashboard session.
        if (r.path == "/mcp" || r.path.startsWith("/mcp/")) return mcp.handle(r)
        // Deploy hooks for CI: authenticated by their own token or signature, not a session.
        if (r.path.startsWith("/hooks/")) return deployApi.hook(r)
        if (!r.path.startsWith("/api/")) return Response.error(404, "not found")
        val terminal = r.path == "/api/terminal" || r.path.startsWith("/api/nodes/") && r.path.endsWith("/terminal")
        if (!AuthSecurity.browserAllowed(r.method, r.headers, terminal)) {
            return Response.error(403, "Use the dashboard from its own address")
        }
        if (r.path == "/api/login" && r.method == "POST") return login(r)
        authorized(r)?.let { return it }
        val seg = r.path.removePrefix("/api/").split('/')
        if (seg[0] == "nodes" && seg.size >= 3) return cluster.proxy(r, seg[1], seg.drop(2)) { sessionValid(r) }
        if (seg[0] == "cluster") return clusterRoute(r, seg.drop(1))
        return route(r)
    }

    /** Still logged in: rechecked while a forwarded terminal is open. */
    private fun sessionValid(r: Request) = synchronized(auth) {
        auth.session(r.cookie(COOKIE)) || AuthSecurity.bearer(r.headers)?.let(::passwordMatches) == true
    }

    private fun clusterRoute(r: Request, seg: List<String>): Response {
        val body = if (r.method == "POST") r.json() else JSONObject()
        return when {
            r.method == "GET" && seg.isEmpty() -> Response.json(cluster.json())
            r.method != "POST" -> Response.error(404, "No such cluster endpoint")
            seg == listOf("discover") -> { cluster.ensureStarted(); cluster.discovery.discover(); Response.ok() }
            seg == listOf("pair") -> {
                cluster.ensureStarted()
                val target = body.optString("address").trim()
                // "host", "host:port" or "[v6]:port"
                val m = Regex("""^\[?([0-9A-Za-z.:%-]+?)]?(?::(\d{1,5}))?$""").matchEntire(target)
                    ?: return Response.error(400, "Enter the other phone's address, like 192.168.1.20")
                cluster.pair(m.groupValues[1], m.groupValues[2].toIntOrNull() ?: ClusterState.PORT)
            }
            seg == listOf("pair", "cancel") -> { cluster.cancelPairing(); Response.ok() }
            seg.size == 3 && seg[0] == "requests" && seg[2] in setOf("approve", "reject") ->
                if (if (seg[2] == "approve") cluster.approve(seg[1]) else cluster.reject(seg[1])) Response.ok()
                else Response.error(404, "That request expired; ask again from the other phone")
            seg.size == 3 && seg[0] == "members" && seg[2] == "remove" ->
                if (cluster.remove(seg[1])) Response.ok() else Response.error(404, "No such phone in the cluster")
            seg == listOf("leave") -> { cluster.leave(); Response.ok() }
            seg == listOf("name") -> {
                val name = Peer.cleanName(body.optString("name"))
                if (name.isEmpty()) return Response.error(400, "Enter a name")
                cluster.state.rename(name)
                Response.ok()
            }
            else -> Response.error(404, "No such cluster endpoint")
        }
    }

    /**
     * The single-page UI, gzipped once and revalidated by ETag: it only changes when the app
     * is updated, so browsers usually get a 304 instead of the page.
     */
    private fun page(r: Request): Response {
        val etag = appEtag
        val headers = SECURITY_HEADERS + mapOf("ETag" to etag, "Cache-Control" to "no-cache", "Vary" to "Accept-Encoding")
        if (r.headers["if-none-match"] == etag) return Response(304, ByteArray(0), "text/html; charset=utf-8", headers)
        val gzip = r.headers["accept-encoding"].orEmpty().contains("gzip")
        return Response(
            200,
            if (gzip) pageGzip else ctx.assets.open("dashboard.html").use { it.readBytes() },
            "text/html; charset=utf-8",
            if (gzip) headers + ("Content-Encoding" to "gzip") else headers,
        )
    }

    /** Third-party files (xterm.js), gzipped once; the page asks for them with a version, so cache them long. */
    private val vendorCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    private fun vendor(r: Request): Response {
        val name = r.path.removePrefix("/vendor/")
        if (name !in VENDOR) return Response.error(404, "not found")
        val type = when { name.endsWith(".woff2") -> "font/woff2"; name.endsWith(".css") -> "text/css"; else -> "text/javascript" }
        val precompressed = name.endsWith(".woff2")
        val baseHeaders = mapOf("ETag" to appEtag, "Cache-Control" to "public, max-age=2592000, immutable")
        if (r.headers["if-none-match"] == appEtag) return Response(304, ByteArray(0), type, baseHeaders)
        if (precompressed) {
            val bytes = vendorCache.getOrPut(name) { ctx.assets.open("vendor/$name").use { it.readBytes() } }
            return Response(200, bytes, type, baseHeaders)
        }
        val headers = baseHeaders + ("Vary" to "Accept-Encoding")
        return if (r.headers["accept-encoding"].orEmpty().contains("gzip")) {
            val gz = vendorCache.getOrPut("$name.gz") {
                java.io.ByteArrayOutputStream().also { out ->
                    java.util.zip.GZIPOutputStream(out).use { z -> ctx.assets.open("vendor/$name").use { it.copyTo(z) } }
                }.toByteArray()
            }
            Response(200, gz, type, headers + ("Content-Encoding" to "gzip"))
        } else {
            Response(200, ctx.assets.open("vendor/$name").use { it.readBytes() }, type, headers)
        }
    }

    /** Bundled guide screenshots and module logos change only with the app; cached in RAM (~45 KB for icons). */
    private fun pngAsset(r: Request, directory: String, name: String): Response {
        if (!PNG_NAME_RE.matches(name)) return Response.error(404, "not found")
        val headers = mapOf("ETag" to appEtag, "Cache-Control" to "public, max-age=604800, immutable")
        if (r.headers["if-none-match"] == appEtag) return Response(304, ByteArray(0), "image/png", headers)
        val key = "$directory/$name"
        val bytes = assetCache[key] ?: try {
            ctx.assets.open(key).use { it.readBytes() }.also { loaded ->
                // Cache tiny module icons permanently; avoid caching large guide screenshots on 1 GB phones.
                if (directory == "module-icons" || !lowRam) assetCache[key] = loaded
            }
        } catch (_: java.io.IOException) {
            return Response.error(404, "not found")
        }
        return Response(200, bytes, "image/png", headers)
    }

    private val sharePage by lazy { ctx.assets.open("direct-share.html").use { it.readBytes() } }
    private val shareScript by lazy { ctx.assets.open("direct-share.js").use { it.readBytes() } }
    private val dropPage by lazy { ctx.assets.open("drop.html").use { it.readBytes() } }
    private val dropScript by lazy { ctx.assets.open("drop.js").use { it.readBytes() } }
    private val dropPageGzip by lazy { gzipBest(dropPage) }
    private val dropScriptGzip by lazy { gzipBest(dropScript) }
    private val calendarPage by lazy { ctx.assets.open("calendar.html").use { it.readBytes() } }
    private val calendarScript by lazy { ctx.assets.open("calendar.js").use { it.readBytes() } }
    private val calendarPageGzip by lazy { gzipBest(calendarPage) }
    private val calendarScriptGzip by lazy { gzipBest(calendarScript) }

    private fun gzipBest(raw: ByteArray): ByteArray = java.io.ByteArrayOutputStream().also { out ->
        object : java.util.zip.GZIPOutputStream(out) {
            init { def.setLevel(java.util.zip.Deflater.BEST_COMPRESSION) }
        }.use { it.write(raw) }
    }.toByteArray()

    private fun cachedLocalAppAsset(
        r: Request,
        contentType: String,
        raw: ByteArray,
        gz: ByteArray,
        baseHeaders: Map<String, String>,
    ): Response {
        val headers = baseHeaders + mapOf(
            "ETag" to appEtag,
            "Cache-Control" to "no-cache",
            "Vary" to "Accept-Encoding",
        )
        if (r.headers["if-none-match"] == appEtag) return Response(304, ByteArray(0), contentType, headers)
        val useGz = r.headers["accept-encoding"].orEmpty().contains("gzip", ignoreCase = true)
        return Response(200, if (useGz) gz else raw, contentType, if (useGz) headers + ("Content-Encoding" to "gzip") else headers)
    }
    private val pageGzip by lazy {
        java.io.ByteArrayOutputStream().also { out ->
            object : java.util.zip.GZIPOutputStream(out) {
                init { def.setLevel(java.util.zip.Deflater.BEST_COMPRESSION) }
            }.use { z -> ctx.assets.open("dashboard.html").use { it.copyTo(z) } }
        }.toByteArray()
    }

    /** The API itself; [peer] is set when another phone in the cluster sent the request. */
    private fun route(r: Request, peer: Peer? = null): Response {
        if (r.path.startsWith("/api/desktop/")) return DesktopLink.get(ctx).api(r)
        if (r.path == "/api/macropads" || r.path.startsWith("/api/macropads/")) return MacroPads.get(ctx).api(r)
        val seg = r.path.removePrefix("/api/").split('/')
        return when {
            r.method == "POST" && seg == listOf("logout") -> {
                auth.logout(r.cookie(COOKIE))
                Response.json(JSONObject().put("ok", true), headers = mapOf("Set-Cookie" to "$COOKIE=; Max-Age=0; Path=/; HttpOnly; SameSite=Strict"))
            }
            seg.firstOrNull() == "camera" -> cameraRoute(r, seg.drop(1))
            seg.firstOrNull() == "ai" && seg.getOrNull(1) in setOf("routines", "briefs", "speak") -> routines.handle(r, seg.drop(1))
            seg.firstOrNull() == "ai" -> ai.handle(r, seg.drop(1))
            seg.firstOrNull() == "wol" -> wol.handle(r, seg.drop(1))
            seg.firstOrNull() == "mail" -> mail.handle(r, seg.drop(1))
            seg.firstOrNull() == "repeater" -> repeater.handle(r, seg.drop(1))
            seg.firstOrNull() == "mcp" -> mcp.api(r, seg.drop(1), peer != null)
            seg.firstOrNull() == "network" -> network.handle(r, seg.drop(1))
            seg.firstOrNull() == "ddns" -> ddns.handle(r, seg.drop(1))
            seg.firstOrNull() == "domains" -> domains.handle(r, seg.drop(1))
            seg.firstOrNull() == "firewall" -> firewall.handle(r, seg.drop(1))
            seg.firstOrNull() == "ui" && seg.getOrNull(1) == "prefs" -> uiPrefs.handle(r, seg.drop(2))
            r.method == "GET" && seg == listOf("status") -> Response.json(status())
            seg.firstOrNull() == "memory-tier" -> memoryTierRoute(r, seg.drop(1))
            // Everything the overview shows (plus settings to avoid an extra roundtrip), in one request.
            r.method == "GET" && seg == listOf("overview") -> Response.json(
                JSONObject().put("status", status()).put("modules", modules()).put("deploys", deploysJson())
                    .put("services", servicesJson()).put("settings", settings())
            )
            r.method == "GET" && seg == listOf("settings") -> Response.json(settings())
            r.method == "POST" && seg == listOf("settings") -> saveSettings(r)
            r.method == "GET" && seg == listOf("modules") -> {
                if (r.query["check"] == "1") AppUpdates.maybeCheckAsync(ctx, force = false)
                Response.json(modules())
            }
            r.method == "POST" && seg == listOf("modules", "check-updates") -> checkModuleUpdates()
            r.method == "POST" && seg == listOf("modules", "update-all") -> updateAllModules(r)
            r.method == "GET" && seg.size == 3 && seg[0] == "modules" && seg[2] == "export" -> exportApp(seg[1], r, peer)
            r.method == "GET" && seg.size == 3 && seg[0] == "modules" && seg[2] == "connection" -> moduleConnection(seg[1])
            r.method == "GET" && seg == listOf("modules", "minecraft", "server") -> minecraftServer()
            r.method == "POST" && seg == listOf("modules", "minecraft", "server") -> minecraftServer(r)
            r.method == "GET" && seg == listOf("modules", "minecraft", "versions") -> minecraftVersions(r)
            r.method == "POST" && seg == listOf("modules", "minecraft", "version") -> minecraftVersion(r)
            r.method == "POST" && seg.size == 3 && seg[0] in setOf("modules", "deploys") && seg[2] == "move" -> startMove(seg[0], seg[1], r)
            seg[0] == "deploys" && seg.size >= 3 && seg[2] in DeployApi.ACTIONS -> deployApi.handle(r, seg[1], seg[2], seg.drop(3), peer)
            r.method == "GET" && seg.size == 3 && seg[0] == "deploys" && seg[2] == "config" -> {
                // The full config includes secrets (env, repo token): only for a phone taking it over.
                if (peer == null) return Response.error(403, "Only other phones in the cluster can read this")
                deploys.get(seg[1])?.let { Response.json(it.toStored()) } ?: Response.error(404, "no deployment ${seg[1]}")
            }
            r.method == "POST" && seg.size == 3 && seg[0] == "modules" -> moduleAction(seg[1], seg[2], r)
            r.method == "GET" && seg.size == 3 && seg[0] == "services" && seg[2] == "logs" -> logs(seg[1])
            r.method == "POST" && seg.size == 3 && seg[0] == "services" && seg[2] == "restart" -> restart(seg[1])
            r.method == "POST" && seg == listOf("server", "restart") -> {
                ServerService.restart(ctx)
                Response.ok()
            }
            r.method == "GET" && seg == listOf("job") -> Response.json(job())
            r.method == "GET" && seg == listOf("services") -> Response.json(servicesJson())
            r.method == "GET" && seg == listOf("deploys") -> Response.json(deploysJson())
            r.method == "POST" && seg == listOf("deploys") -> createDeploy(r)
            r.method == "POST" && seg.size == 3 && seg[0] == "deploys" -> deployAction(seg[1], seg[2])
            r.method == "DELETE" && seg.size == 2 && seg[0] == "deploys" -> deleteDeploy(seg[1])
            seg.firstOrNull() == "db" -> databases.handle(r, seg.drop(1).filter { it.isNotEmpty() })
            seg.firstOrNull() == "docs" -> databases.handleDocs(r, seg.drop(1).filter { it.isNotEmpty() })
            seg[0] == "files" -> files.handle(r, seg.drop(1).filter { it.isNotEmpty() })
            r.method == "GET" && seg == listOf("terminal") ->
                if (peer != null) Terminal.open(r, ServerService.running, fromPeer = true) { cluster.state.byFingerprint(r.peer) != null }
                else Terminal.open(r, ServerService.running) { sessionValid(r) }
            seg[0] == "ssh" -> ssh.handle(r, seg.drop(1))
            seg[0] == "tailscale" -> tailscaleRoute(r, seg.drop(1))
            r.method == "GET" && seg == listOf("update") -> Response.json(Updater.json(ctx, r.query["refresh"] == "1"))
            r.method == "POST" && seg == listOf("update", "install") ->
                Updater.installLatest(ctx)?.let { Response.error(409, it) } ?: Response.ok()
            r.method == "POST" && seg == listOf("update", "upload") ->
                Updater.installUpload(ctx, r)?.let { Response.error(409, it) }
                    ?: Updater.error?.let { Response.error(400, it) } ?: Response.ok()
            else -> Response.error(404, "no such endpoint")
        }
    }

    // --- auth ---------------------------------------------------------------------------

    private fun login(r: Request): Response = synchronized(auth) {
        val password = r.json().optString("password")
        val result = auth.password(r.client) { passwordMatches(password) }
        if (result.accepted) newSession(r) else authError(result)
    }

    private fun newSession(r: Request): Response {
        val token = auth.newSession()
        return Response.json(
            JSONObject().put("ok", true),
            headers = mapOf("Set-Cookie" to "$COOKIE=$token; Max-Age=${AuthSecurity.SESSION_MS / 1000}; Path=/; HttpOnly; SameSite=Strict" +
                if (AuthSecurity.secureCookie(r.headers)) "; Secure" else ""),
        )
    }

    private fun authorized(r: Request): Response? = synchronized(auth) {
        if (auth.session(r.cookie(COOKIE))) return null
        val bearer = AuthSecurity.bearer(r.headers) ?: return Response.error(401, "log in first")
        val result = auth.password(r.client) { passwordMatches(bearer) }
        if (result.accepted) null else authError(result)
    }

    private fun authError(result: AuthSecurity.Result, status: Int = 401): Response = if (result.retrySeconds > 0) {
        Response.json(JSONObject().put("error", "Too many password attempts. Try again in ${result.retrySeconds} seconds.")
            .put("retryAfter", result.retrySeconds), 429, mapOf("Retry-After" to result.retrySeconds.toString()))
    } else Response.error(status, "Incorrect password")

    private fun passwordMatches(given: String) = cfg.dashboardPassword.let { pw ->
        pw.isNotEmpty() && MessageDigest.isEqual(given.toByteArray(), pw.toByteArray())
    }

    // --- views --------------------------------------------------------------------------

    private fun status(): JSONObject {
        val d = Device(ctx)
        return JSONObject()
            .put("model", d.model)
            .put("android", d.android)
            .put("battery", d.batteryPercent)
            .put("batteryTemp", d.batteryTempC.toDouble())
            .put("charging", d.charging)
            .put("hot", d.hot)
            .put("ramFreeMb", d.ramFreeMb)
            .put("ramTotalMb", d.ramTotalMb)
            .put("storageFreeMb", d.storageFreeMb)
            .put("storageTotalMb", d.storageTotalMb)
            .put("ips", jsonArray(d.ips))
            .put("mdns", MdnsCore.fqdn(cfg.mdnsHostname) ?: JSONObject.NULL)
            .put("port80", port80Bound)
            .put("memoryTier", ServerService.memoryTier?.statusJson(d) ?: MemoryTierManager.snapshotJson(ctx, d))
            .put("uptime", d.uptimeS)
            .put("running", ServerService.running)
            .put("version", appVersionName)
            .put("metrics", Metrics.sample(ctx))
            .put("node", JSONObject().put("id", cluster.state.id).put("name", cluster.name))
    }

    private fun servicesJson() = jsonArray(
        ServerService.supervisor?.daemons.orEmpty().map { d ->
            JSONObject().put("name", d.spec.name).put("state", d.state.name.lowercase()).put("restarts", d.restarts)
        }
    )

    private fun deploysJson() = jsonArray(deploys.all().map { it.toJson(daemon(it.service), deploys.state(it, alpine)) })

    private fun daemon(name: String) = ServerService.supervisor?.daemons?.firstOrNull { it.spec.name == name }

    private fun serviceJson(o: JSONObject, name: String): JSONObject {
        val d = daemon(name) ?: return o.put("state", "stopped")
        return o.put("state", d.state.name.lowercase()).put("restarts", d.restarts)
    }

    /** Aggregate state of an app's processes: the least healthy one wins. */
    private fun appState(o: JSONObject, a: AppDef): JSONObject {
        val ds = a.serviceNames.map(::daemon)
        if (ds.any { it == null }) return o.put("state", "stopped")
        val order = listOf("running", "starting", "stopped", "backoff")
        val worst = ds.filterNotNull().maxByOrNull { order.indexOf(it.state.name.lowercase()) }!!
        return o.put("state", worst.state.name.lowercase()).put("restarts", ds.sumOf { it!!.restarts })
    }

    /** Every module the user can add or remove: built-ins and catalog apps. */
    private fun modules(): JSONObject {
        val core = jsonArray(CORE.map { m ->
            serviceJson(
                JSONObject()
                    .put("id", m.id)
                    .put("name", m.name)
                    .put("description", m.description)
                    .put("port", if (m.id == "ssh") cfg.sshPort else m.port)
                    .put("kind", "core")
                    .put("installed", true)
                    .put("enabled", coreEnabled(m.id))
                    .apply { if (m.id == "tailscale") put("tailscale", tailscaleJson()) },
                m.service,
            )
        })
        val tierMgr = ServerService.memoryTier
        val catalog = jsonArray(apps.catalog.map { a ->
            val installed = apps.isInstalled(a)
            val blocked = LegacyProfileCore.blockedReason(a.id, a.arches, ociArch, lowRam, smartTier = cfg.smartMemoryTier)
            val hibernated = installed && cfg.smartMemoryTier && tierMgr?.isHibernated(a.id) == true
            val o = JSONObject()
                .put("id", a.id)
                .put("name", a.name)
                .put("description", a.description)
                .put("port", a.port)
                .put("openable", a.openable)
                .put("hasConnection", installed && a.connection != null)
                .put("size", a.size)
                .put("kind", "app")
                .put("installed", installed)
                .put("enabled", !cfg.isDisabled(a.id))
                .put("hibernated", hibernated)
                .put("storageLabel", a.storageLabel ?: JSONObject.NULL)
                .put("storageDir", cfg.storageDir(a) ?: JSONObject.NULL)
                .put("sharedWith", jsonArray(apps.sharing(a).map { it.name }))
            if (blocked != null && !installed) o.put("notice", blocked)
            else if (lowRam && cfg.smartMemoryTier && LegacyProfileCore.isExclusiveHeavy32Bit(a.id) && !installed) {
                o.put("notice", "Runs in Smart Memory Tiering Exclusive Mode (idle apps hibernate automatically; 4 GB internal flash spill pool)")
            }
            var mcState: MinecraftCore.State? = null
            if (installed) {
                AppUpdates.statusFor(ctx, apps, alpine, a)?.let { o.put("update", it.toJson()) }
                if (a.id == "minecraft") {
                    mcState = MinecraftCore.state(alpine.root, cfg.storageDir(a))
                    o.put("server", mcState.toJson())
                }
            }
            // Suppress a stale EULA log notice once the EULA has been accepted on disk.
            if (!(a.id == "minecraft" && mcState?.eula == true)) {
                a.serviceNames.mapNotNull(::daemon).lastOrNull()?.let { d ->
                    a.noticePattern?.let { p ->
                        d.log.tail(400).asReversed().firstNotNullOfOrNull { l -> p.find(l) }?.let { m ->
                            o.put("notice", a.noticeText.orEmpty().replace("$1", m.groupValues.getOrElse(1) { "" }))
                        }
                    }
                }
            }
            o.put("services", jsonArray(a.serviceNames))
            appState(o, a)
        })
        core.put(JSONObject().put("id", "camera").put("name", "IPCam")
            .put("description", "Remote photos, video, flash, microphone and speaker announcements. Enable access in the phone app.")
            .put("port", 0).put("kind", "core").put("installed", true).put("enabled", cfg.cameraEnabled)
            .put("state", if (CameraService.instance != null) "ready" else "needs phone setup"))
        core.put(JSONObject().put("id", "ai").put("name", "AI")
            .put("description", "Chat and an OpenAI-compatible API for your other apps, with models on this phone or cloud services you connect.")
            .put("port", AiCore.PORT).put("kind", "core").put("installed", true).put("enabled", ai.cfg.enabled)
            .put("state", if (ai.running) "running" else "stopped"))
        core.put(JSONObject().put("id", "wol").put("name", "Wake on LAN")
            .put("description", "Wake computers at home from anywhere: the phone sends the magic packet on your network.")
            .put("port", 0).put("kind", "core").put("installed", true).put("enabled", cfg.wolEnabled)
            .put("state", if (cfg.wolEnabled) "ready" else "stopped"))
        core.put(JSONObject().put("id", "solver").put("name", "Cloudflare solver")
            .put("description", "Passes Cloudflare's browser checks for Prowlarr with this phone's own WebView, so indexers behind them work. A FlareSolverr stand-in that only this phone can reach; Prowlarr and its indexers are connected to it for you.")
            .put("port", 0).put("kind", "core").put("installed", true).put("enabled", cfg.solverEnabled)
            .put("state", if (solver.running) "running" else "stopped")
            .put("notice", solver.lastError?.let { "The last check failed: $it" }))
        core.put(JSONObject().put("id", "repeater").put("name", "Wi-Fi repeater")
            .put("description", "Share this phone's internet over its own Wi-Fi network (Wi-Fi Direct) through built-in HTTP and SOCKS5 proxies. No root; devices set a proxy.")
            .put("port", RepeaterCore.HTTP_PORT).put("kind", "core").put("installed", true).put("enabled", cfg.repeaterEnabled)
            .put("state", repeater.json().getString("state")))
        core.put(network.module())
        // Typical memory and CPU use, shown on each module card.
        val resources = ModuleResources.all(ctx)
        for (list in listOf(core, catalog)) for (i in 0 until list.length()) {
            val m = list.getJSONObject(i)
            resources[m.getString("id")]?.let { m.put("resources", it.json()) }
        }
        return JSONObject().put("core", core).put("apps", catalog).put("job", job())
            .put("updateChecking", AppUpdates.checking)
    }

    private fun job() = JSONObject()
        .put("title", Jobs.title ?: JSONObject.NULL)
        .put("running", Jobs.running)
        .put("error", Jobs.error ?: JSONObject.NULL)
        .put("log", jsonArray(Jobs.log.tail(200)))

    private fun logs(name: String): Response {
        if (name == "solver") return Response.json(JSONObject().put("name", name).put("lines", jsonArray(solver.log.tail(200))))
        val d = daemon(name) ?: return Response.error(404, "$name is not running")
        return Response.json(JSONObject().put("name", name).put("lines", jsonArray(d.log.tail(200))))
    }

    // --- actions ------------------------------------------------------------------------

    private fun restart(name: String): Response {
        val d = daemon(name) ?: return Response.error(404, "$name is not running")
        d.restart()
        return Response.ok()
    }

    private fun checkModuleUpdates(): Response {
        if (Jobs.running) return Response.error(409, "another install is running")
        AppUpdates.maybeCheckAsync(ctx, force = true)
        return Response.json(modules())
    }

    private fun updateAllModules(r: Request): Response {
        if (Jobs.running) return Response.error(409, "another install is running")
        val requested = r.json().optJSONArray("ids")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }.toSet()
        }?.takeIf { it.isNotEmpty() }
        val ids = AppUpdatesCore.selectUpdateAllIds(
            AppUpdates.eligibleApps(ctx, apps, alpine).map { it.id },
            requested,
        )
        if (ids.isEmpty()) return Response.error(409, "No apps have updates available")
        ServerService.updateAll(ctx, ids)
        return Response.json(JSONObject().put("ok", true).put("ids", jsonArray(ids)))
    }

    /** The Paper server's settings in the Minecraft folder, for the module card's server dialog. */
    private fun minecraftServer(): Response = minecraftApp()?.let {
        Response.json(MinecraftCore.state(alpine.root, cfg.storageDir(it)).toJson())
    } ?: Response.error(404, "Minecraft is not installed")

    private fun minecraftServer(r: Request): Response {
        val app = minecraftApp() ?: return Response.error(404, "Minecraft is not installed")
        val body = r.json()
        return try {
            val patch = MinecraftCore.parsePatch(body)
            val state = MinecraftCore.apply(
                alpine.root,
                cfg.storageDir(app),
                acceptEula = patch.acceptEula,
                memoryMb = patch.memoryMb,
                players = patch.players,
                onlineMode = patch.onlineMode,
                motd = patch.motd,
            )
            // Settings apply on the next start, so the dialog offers to restart a running server.
            val running = patch.hasSettingsChange && app.serviceNames.mapNotNull(::daemon).any { it.state == Supervisor.State.RUNNING }
            Response.json(state.toJson().put("restart", running))
        } catch (e: IllegalArgumentException) {
            Response.error(400, e.message ?: "Invalid setting")
        }
    }

    /** Fetches PaperMC Fill v3 release versions on demand when opening the version picker. */
    private fun minecraftVersions(r: Request): Response {
        val app = minecraftApp() ?: return Response.error(404, "Minecraft is not installed")
        return try {
            val state = MinecraftCore.state(alpine.root, cfg.storageDir(app))
            val versions = MinecraftPaper.listVersions(force = r.query["refresh"] == "1")
            Response.json(MinecraftCore.versionListJson(state, versions))
        } catch (e: java.io.IOException) {
            Response.error(502, e.message ?: "Couldn't reach PaperMC")
        }
    }

    /** Queues a background job to install the chosen Paper release and matching Java runtime. */
    private fun minecraftVersion(r: Request): Response {
        minecraftApp() ?: return Response.error(404, "Minecraft is not installed")
        if (Jobs.running) return Response.error(409, "Another job is already running")
        val version = try {
            MinecraftCore.parseVersionRequest(r.json())
        } catch (e: IllegalArgumentException) {
            return Response.error(400, e.message ?: "Invalid Paper version")
        }
        ServerService.switchMinecraftVersion(ctx, version)
        return Response.json(JSONObject().put("ok", true).put("version", version).put("job", true))
    }

    private fun minecraftApp() = apps.catalog.firstOrNull { it.id == "minecraft" && apps.isInstalled(it) }

    private fun moduleConnection(id: String): Response {
        val app = apps.catalog.firstOrNull { it.id == id && it.connection != null && apps.isInstalled(it) }
            ?: return Response.error(404, "No module connection details")
        val connection = checkNotNull(app.connection)
        val password = connection.password(alpine.root) ?: return Response.error(404, "Default credentials are unavailable")
        return Response.json(JSONObject().put("port", app.port).put("username", connection.username).put("password", password),
            headers = mapOf("Cache-Control" to "no-store"))
    }

    private fun moduleAction(id: String, action: String, r: Request): Response {
        if (id == "network") {
            if (action !in setOf("enable", "disable")) return Response.error(400, "Network tools can only be turned on or off")
            return network.enable(action == "enable")
        }
        if (id == "camera") {
            if (action !in setOf("enable", "disable")) return Response.error(400, "IPCam can only be enabled or disabled")
            cfg.cameraEnabled = action == "enable"
            if (!cfg.cameraEnabled) CameraService.stop(ctx)
            return Response.ok()
        }
        if (id == "wol") {
            if (action !in setOf("enable", "disable")) return Response.error(400, "Wake on LAN can only be turned on or off")
            cfg.wolEnabled = action == "enable"
            return Response.ok()
        }
        if (id == "repeater") {
            if (action !in setOf("enable", "disable")) return Response.error(400, "The Wi-Fi repeater can only be turned on or off")
            return repeater.setEnabled(action == "enable")?.let { Response.error(409, it) } ?: Response.ok()
        }
        if (id == "solver") {
            if (action !in setOf("enable", "disable")) return Response.error(400, "The Cloudflare solver can only be turned on or off")
            cfg.solverEnabled = action == "enable"
            if (cfg.solverEnabled) solver.start() else solver.stop()
            return Response.ok()
        }
        if (id == "ai") {
            if (action !in setOf("enable", "disable")) return Response.error(400, "AI can only be turned on or off")
            ai.cfg.enabled = action == "enable"
            if (ai.cfg.enabled) { ai.start(); routines.ensureStarted() } else ai.stop()
            // Starts or stops the on-phone model with the other services.
            ServerService.restart(ctx)
            return Response.ok()
        }
        CORE.firstOrNull { it.id == id }?.let { m ->
            when (action) {
                "enable", "disable" -> setCoreEnabled(m.id, action == "enable", r)?.let { return it }
                else -> return Response.error(400, "built-in modules can only be enabled or disabled")
            }
            ServerService.restart(ctx)
            return Response.ok()
        }
        val app = apps.catalog.firstOrNull { it.id == id } ?: return Response.error(404, "no module $id")
        if (Jobs.running && action in setOf("install", "update", "remove", "clear")) return Response.error(409, "another install is running")
        when (action) {
            "install" -> {
                val arch = runCatching { Oci.archFor(paths.libDir) }.getOrDefault("arm")
                LegacyProfileCore.blockedReason(app.id, app.arches, arch, lowRam, smartTier = cfg.smartMemoryTier)?.let {
                    return Response.error(409, "${app.name}: $it")
                }
                ServerService.install(ctx, app)
            }
            "update" -> {
                if (!apps.isInstalled(app)) return Response.error(409, "${app.name} isn't installed")
                ServerService.update(ctx, app)
            }
            "remove" -> r.json().let {
                val library = it.optBoolean("deleteLibrary")
                if (library && !LibraryDeleteCore.confirmed(it.optString(LibraryDeleteCore.FIELD))) return Response.error(400, LibraryDeleteCore.REFUSED)
                ServerService.uninstall(ctx, app, it.optBoolean("deleteData") || library, library)
            }
            "clear" -> {
                if (!apps.isInstalled(app)) return Response.error(409, "${app.name} isn't installed")
                val body = r.json()
                val library = body.optBoolean("deleteLibrary")
                if (library && !LibraryDeleteCore.confirmed(body.optString(LibraryDeleteCore.FIELD))) return Response.error(400, LibraryDeleteCore.REFUSED)
                ServerService.clearData(ctx, app, library)
            }
            "enable", "disable" -> {
                cfg.setDisabled(app.id, action == "disable")
                if (action == "enable") ServerService.memoryTier?.prepareForApp(app.id)
                ServerService.restart(ctx)
            }
            "hibernate" -> {
                if (!apps.isInstalled(app)) return Response.error(409, "${app.name} isn't installed")
                val ok = ServerService.memoryTier?.hibernate(app.id) == true
                if (!ok) return Response.error(409, "Could not hibernate ${app.name}")
            }
            "wake" -> {
                if (!apps.isInstalled(app)) return Response.error(409, "${app.name} isn't installed")
                ServerService.memoryTier?.wake(app.id)
            }
            else -> return Response.error(400, "unknown action $action")
        }
        return Response.ok()
    }

    // --- moving apps between phones ----------------------------------------------------------

    /**
     * An app's data for the phone taking it over (see [ServerService.move]); ?size=1 only
     * measures it. The app must be off, so its database isn't copied mid-write.
     */
    private fun exportApp(id: String, r: Request, peer: Peer?): Response {
        if (peer == null) return Response.error(403, "Only other phones in the cluster can copy an app's data")
        val app = apps.catalog.firstOrNull { it.id == id } ?: return Response.error(404, "no module $id")
        if (!apps.isInstalled(app)) return Response.error(409, "${app.name} isn't installed on ${cluster.name}")
        val library = r.query["library"] == "1"
        val roots = apps.archiveRoots(app, cfg, alpine, library)
        if (r.query["size"] == "1") {
            val lib = roots.firstOrNull { it.name == "library" }
            return Response.json(JSONObject()
                .put("bytes", AppArchive.size(roots.filter { it !== lib }))
                .put("libraryBytes", lib?.let { AppArchive.size(listOf(it)) } ?: 0)
                .put("sharedWith", jsonArray(apps.sharing(app).map { it.name })))
        }
        if (!cfg.isDisabled(app.id) || app.serviceNames.any { daemon(it) != null }) {
            return Response.error(409, "Turn ${app.name} off on ${cluster.name} first")
        }
        return Response(200, ByteArray(0), "application/octet-stream", stream = { AppArchive.write(roots, it) })
    }

    /** Takes over app or deployment [id] from another phone; runs as a job on this phone. */
    private fun startMove(kind: String, id: String, r: Request): Response {
        val body = r.json()
        val from = cluster.state.peer(body.optString("from")) ?: return Response.error(404, "Pick a phone in the cluster to move it from")
        if (Jobs.running) return Response.error(409, "Another job is running on ${cluster.name}; wait for it to finish")
        if (kind == "modules") {
            val app = apps.catalog.firstOrNull { it.id == id } ?: return Response.error(404, "no module $id")
            val arch = Oci.archFor(paths.libDir)
            if (app.arches.isNotEmpty() && arch !in app.arches) return Response.error(409, "${app.name} isn't available for ${cluster.name}'s CPU ($arch)")
        } else {
            if (!Regex("[a-z0-9-]{1,64}").matches(id)) return Response.error(400, "invalid deployment")
            if (deploys.get(id) != null) return Response.error(409, "${cluster.name} already has a deployment called $id")
        }
        ServerService.move(ctx, if (kind == "modules") "app" else "deploy", id, from.id, body.optBoolean("library"), body.optBoolean("removeSource"))
        return Response.ok()
    }

    private fun coreEnabled(id: String) = when (id) {
        "ssh" -> cfg.sshEnabled
        "web" -> cfg.webEnabled
        "tunnel" -> cfg.tunnelToken.isNotEmpty() && !cfg.isDisabled("tunnel")
        "tailscale" -> cfg.tailscaleEnabled
        else -> false
    }

    /** Returns an error response, or null on success. */
    private fun setCoreEnabled(id: String, on: Boolean, r: Request): Response? {
        when (id) {
            "ssh" -> cfg.sshEnabled = on
            "web" -> cfg.webEnabled = on
            "tunnel" -> {
                val token = r.json().optString("token").trim()
                if (token.isNotEmpty()) cfg.tunnelToken = token
                if (on && cfg.tunnelToken.isEmpty()) return Response.error(400, "a tunnel token is needed")
                cfg.setDisabled("tunnel", !on)
            }
            "tailscale" -> {
                if (on) saveTailscale(r.json())?.let { return it }
                cfg.tailscaleEnabled = on
            }
        }
        return null
    }

    // --- Tailscale ----------------------------------------------------------------------

    private val tailscale get() = Tailscale(paths, cfg)

    private fun tailscaleJson() = JSONObject()
        .put("enabled", cfg.tailscaleEnabled)
        .put("hostname", cfg.tailscaleHostname)
        .put("hasAuthKey", cfg.tailscaleAuthKey.isNotEmpty())
        .put("exitNode", cfg.tailscaleExitNode)
        .put("routes", cfg.tailscaleRoutes)
        .put("tags", cfg.tailscaleTags)
        .put("serve", cfg.tailscaleServe)
        .put("proxy", cfg.tailscaleProxy)
        .put("proxyPort", Tailscale.PROXY_PORT)
        .put("status", if (cfg.tailscaleEnabled) tailscale.status() else JSONObject().put("state", "Stopped"))

    private fun tailscaleRoute(r: Request, seg: List<String>): Response {
        if (r.method == "GET" && seg.isEmpty()) return Response.json(tailscaleJson())
        if (r.method != "POST") return Response.error(404, "No such Tailscale endpoint")
        if (!cfg.tailscaleEnabled || daemon("tailscaled") == null) return Response.error(409, "Turn on the Tailscale module first")
        when (seg) {
            emptyList<String>() -> {
                val proxy = cfg.tailscaleProxy
                saveTailscale(r.json())?.let { return it }
                // The proxy is a tailscaled flag, so it needs a new process (which then applies
                // everything); the rest is applied to the running one with `tailscale up`.
                if (proxy != cfg.tailscaleProxy) ServerService.restart(ctx) else background { tailscale.apply() }
            }
            listOf("login") -> background { tailscale.apply() }
            listOf("logout") -> tailscale.logout()?.let { return Response.error(500, it) }
            else -> return Response.error(404, "No such Tailscale endpoint")
        }
        return Response.ok()
    }

    private fun background(block: () -> Unit) = Thread(block, "tailscale-up").apply { isDaemon = true; start() }

    /** Validates and saves Tailscale settings present in [body]; returns an error, or null. */
    private fun saveTailscale(body: JSONObject): Response? {
        val host = body.optString("hostname", cfg.tailscaleHostname).trim().lowercase()
        if (!Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?").matches(host)) {
            return Response.error(400, "Use letters, digits and dashes for the device name")
        }
        val cidr = Regex("[0-9a-fA-F:.]+/[0-9]{1,3}")
        val routes = body.optString("routes", cfg.tailscaleRoutes).split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        routes.firstOrNull { !cidr.matches(it) }?.let { return Response.error(400, "$it isn't a subnet like 192.168.1.0/24") }
        val tags = body.optString("tags", cfg.tailscaleTags).split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            .map { if (it.startsWith("tag:")) it else "tag:$it" }
        val serve = body.optString("serve", cfg.tailscaleServe)
        if (serve !in setOf("off", "tailnet", "funnel")) return Response.error(400, "Unknown Serve mode")
        cfg.tailscaleHostname = host
        cfg.tailscaleRoutes = routes.joinToString(",")
        cfg.tailscaleTags = tags.joinToString(",")
        cfg.tailscaleServe = serve
        if (body.has("exitNode")) cfg.tailscaleExitNode = body.optBoolean("exitNode")
        if (body.has("proxy")) cfg.tailscaleProxy = body.optBoolean("proxy")
        // An empty key keeps the saved one; "clearAuthKey" forgets it.
        body.optString("authKey").trim().takeIf { it.isNotEmpty() }?.let { cfg.tailscaleAuthKey = it }
        if (body.optBoolean("clearAuthKey")) cfg.tailscaleAuthKey = ""
        return null
    }

    private fun memoryTierRoute(r: Request, seg: List<String>): Response {
        val mgr = ServerService.memoryTier
        return when {
            r.method == "GET" && seg.isEmpty() -> Response.json(mgr?.statusJson() ?: MemoryTierManager.snapshotJson(ctx))
            r.method == "POST" && seg == listOf("hibernate") -> {
                val id = r.json().optString("app").trim()
                if (id.isEmpty()) return Response.error(400, "Missing app id")
                if (mgr?.hibernate(id) == true) Response.json(mgr.statusJson())
                else Response.error(409, "Could not hibernate $id")
            }
            r.method == "POST" && seg == listOf("wake") -> {
                val id = r.json().optString("app").trim()
                if (id.isEmpty()) return Response.error(400, "Missing app id")
                mgr?.wake(id)
                Response.json(mgr?.statusJson() ?: MemoryTierManager.snapshotJson(ctx))
            }
            r.method == "POST" && seg == listOf("trim") -> {
                val freedMb = mgr?.trimPool(force = true) ?: 0L
                Response.json(JSONObject().put("freedMb", freedMb).put("memoryTier", mgr?.statusJson() ?: MemoryTierManager.snapshotJson(ctx)))
            }
            else -> Response.error(404, "no such memory-tier endpoint")
        }
    }

    private fun settings() = JSONObject().put("autostart", cfg.autostart).put("openOnBoot", cfg.openOnBoot)
        .put("mdnsHostname", cfg.mdnsHostname)
        .put("smartMemoryTier", cfg.smartMemoryTier)
        .put("offloadPoolBudgetMb", cfg.offloadPoolBudgetMb)
        .put("idleHibernateMinutes", cfg.idleHibernateMinutes)
        .put("cameraEnabled", cfg.cameraEnabled).put("wolEnabled", cfg.wolEnabled)
        .put("dashboardPort", cfg.dashboardPort).put("sshPort", cfg.sshPort).put("webPort", cfg.webPort)
        .put("appsDns", cfg.appsDns)

    private fun saveSettings(r: Request): Response = synchronized(auth) {
        val body = r.json()
        val password = body.optString("password")
        if (password.isNotEmpty()) {
            val result = auth.password(r.client) { passwordMatches(body.optString("currentPassword")) }
            if (!result.accepted) return authError(result, 403)
            if (password.length !in 12..128 || password.any { it.isISOControl() }) {
                return Response.error(400, "Use 12–128 characters without control characters")
            }
        }
        if (body.has("autostart") && body.opt("autostart") !is Boolean) return Response.error(400, "Invalid startup preference")
        if (body.has("autostart")) cfg.autostart = body.getBoolean("autostart")
        if (body.has("openOnBoot") && body.opt("openOnBoot") !is Boolean) return Response.error(400, "Invalid startup preference")
        if (body.has("openOnBoot")) cfg.openOnBoot = body.getBoolean("openOnBoot")
        if (body.has("mdnsHostname")) {
            val nextHost = MdnsCore.normalizeHostname(body.optString("mdnsHostname"))
            if (nextHost != cfg.mdnsHostname) {
                cfg.mdnsHostname = nextHost
                if (ServerService.running) ServerService.restart(ctx)
            }
        }
        if (body.has("smartMemoryTier") && body.opt("smartMemoryTier") is Boolean) {
            cfg.smartMemoryTier = body.getBoolean("smartMemoryTier")
        }
        if (body.has("offloadPoolBudgetMb")) {
            val mb = body.optLong("offloadPoolBudgetMb", -1L)
            if (mb !in MemoryTierCore.MIN_OFFLOAD_POOL_MB..MemoryTierCore.MAX_OFFLOAD_POOL_MB) {
                return Response.error(400, "Choose an internal offload pool size between 512 and 8192 MB")
            }
            cfg.offloadPoolBudgetMb = mb
        }
        if (body.has("idleHibernateMinutes")) {
            val mins = body.optInt("idleHibernateMinutes", -1)
            if (mins !in MemoryTierCore.MIN_IDLE_HIBERNATE_MINUTES..MemoryTierCore.MAX_IDLE_HIBERNATE_MINUTES) {
                return Response.error(400, "Choose an idle hibernation timeout between 2 and 120 minutes")
            }
            cfg.idleHibernateMinutes = mins
        }
        if (body.has("appsDns")) {
            val dns = DnsConfig.parseCustom(body.optString("appsDns"))
                ?: return Response.error(400, "Enter up to three IP addresses, like 1.1.1.1, 9.9.9.9")
            cfg.appsDns = dns.joinToString(", ")
            Thread({ runCatching { Alpine(ctx, paths).refresh() } }, "dns").start()
        }
        if (body.has("sshPort")) {
            val port = body.optInt("sshPort", -1)
            if (!Config.validPort(port)) return Response.error(400, "Choose a port between 1024 and 65535 that Homedroid doesn't use")
            if (port != cfg.sshPort) {
                if (!portFree(port) || deploys.usesPort(port)) return Response.error(409, "Another app on the phone is already using port $port")
                cfg.sshPort = port
                if (cfg.sshEnabled) ServerService.restart(ctx)
            }
        }
        if (password.isNotEmpty()) {
            synchronized(auth) {
                cfg.dashboardPassword = password
                auth.revokeSessions()
                return newSession(r)
            }
        }
        return Response.ok()
    }

    private fun portFree(port: Int) = try {
        java.net.ServerSocket(port).close()
        true
    } catch (_: java.io.IOException) {
        false
    }

    private fun cameraRoute(r: Request, seg: List<String>): Response {
        if (!cfg.cameraEnabled) return Response.error(409, "Enable the IPCam module first")
        val service = CameraService.instance
        val dir = CameraService.directory(ctx)
        if (r.method == "GET" && seg.isEmpty()) {
            val state = service?.request("status")?.let {
                if (it.status == 200) JSONObject(String(it.body)) else null
            } ?: JSONObject().put("armed", false)
            state.put("cameras", jsonArray(CameraService.cameras(ctx)))
            val preferences = CameraPreferences(ctx)
            state.put("storage", JSONObject().put("quotaMb", preferences.quotaMb)
                .put("usedBytes", CaptureStore(dir) { preferences.quotaMb * 1024L * 1024 }.used()))
            state.put("files", jsonArray(dir.listFiles().orEmpty()
                .filter { it.isFile && it.extension in setOf("jpg", "mp4", "wav") }
                .sortedByDescending { it.name }.take(100).map {
                    JSONObject().put("name", it.name).put("bytes", it.length())
                }))
            return Response.json(state)
        }
        if (r.method == "GET" && seg == listOf("audio")) {
            return service?.let { Response.json(it.audio(r.query["after"]?.toLongOrNull() ?: 0)) }
                ?: Response.error(409, "Enable IPCam access in the phone app")
        }
        if (r.method == "GET" && seg.size == 2 && seg[0] == "files") {
            val name = seg[1]
            if (!Regex("[0-9]+-[0-9a-f-]+\\.(jpg|mp4|wav)").matches(name)) return Response.error(404, "No such capture")
            val file = java.io.File(dir, name)
            if (!file.isFile) return Response.error(404, "No such capture")
            return files.download(r, file)
        }
        if (r.method == "GET" && seg == listOf("live", "frame")) {
            val live = service ?: return Response.error(409, "Enable IPCam access in the phone app")
            val (seq, jpeg) = live.nextFrame(r.query["after"]?.toLongOrNull() ?: -1) ?: return Response(204, byteArrayOf())
            return Response(200, jpeg, "image/jpeg", mapOf("X-Frame" to seq.toString(), "Cache-Control" to "no-store"))
        }
        if (r.method == "POST" && seg == listOf("settings") && service == null) {
            return try {
                val body = r.json()
                val id = body.getString("id")
                require(id in ctx.getSystemService(android.hardware.camera2.CameraManager::class.java).cameraIdList) { "Unknown camera" }
                CameraPreferences(ctx).save(id, body)
                Response.json(JSONObject().put("saved", true))
            } catch (e: Exception) { Response.error(400, e.message ?: "Invalid camera settings") }
        }
        if (r.method == "POST" && seg == listOf("storage") && service == null) {
            return try {
                val preferences = CameraPreferences(ctx)
                val quota = r.json().getInt("quotaMb")
                require(quota in 128..102400) { "Storage must be between 128 and 102400 MB" }
                val store = CaptureStore(dir) { preferences.quotaMb * 1024L * 1024 }
                check(store.activeBytes() <= quota * 1024L * 1024) { "Incomplete captures occupy more than the requested quota" }
                preferences.quotaMb = quota
                check(store.reserve(0)) { "Could not free enough capture storage" }
                Response.json(JSONObject().put("saved", true))
            } catch (e: Exception) { Response.error(400, e.message ?: "Invalid storage settings") }
        }
        if (r.method == "POST" && seg.joinToString("/") in setOf("photo", "record", "stop", "torch", "live/start", "live/stop", "microphone/start", "microphone/stop", "announce", "settings", "storage", "monitor/start", "monitor/stop")) {
            return service?.request(seg.joinToString("/"), r.json())
                ?: Response.error(409, "Enable IPCam camera and microphone access in the phone app first")
        }
        return Response.error(404, "No such IPCam endpoint")
    }

    private fun createDeploy(r: Request): Response {
        val d = try {
            deploys.create(r.json())
        } catch (e: IllegalArgumentException) {
            return Response.error(400, e.message ?: "invalid deployment")
        }
        // An uploaded project deploys once its archive arrives.
        if (d.source == "git") ServerService.deploy(ctx, d.id)
        // The hook secrets are shown this once; only the token's hash is kept.
        return Response.json(d.toJson(null).put("token", deploys.issueToken(d.id)).put("webhookSecret", d.webhookSecret))
    }

    private fun deployAction(id: String, action: String): Response {
        deploys.get(id) ?: return Response.error(404, "no deployment $id")
        when (action) {
            "redeploy" -> ServerService.deploy(ctx, id)
            "restart" -> return restart(Deploys.serviceName(id))
            else -> return Response.error(400, "unknown action $action")
        }
        return Response.ok()
    }

    private fun deleteDeploy(id: String): Response {
        deploys.get(id) ?: return Response.error(404, "no deployment $id")
        ServerService.undeploy(ctx, id)
        return Response.ok()
    }

    private class Core(val id: String, val name: String, val description: String, val port: Int, val service: String)

    companion object {
        @Volatile private var phoneInstance: Dashboard? = null
        @Volatile var port80Bound: Boolean = false
            private set

        private val MANIFEST_BYTES = """{"name":"SmartHome · Homedroid","short_name":"SmartHome","start_url":"/","display":"standalone","background_color":"#101114","theme_color":"#101114","icons":[{"src":"/favicon.svg","sizes":"any","type":"image/svg+xml"}]}""".toByteArray()

        /** Issue a normal session only after our own HTTP listener has started. */
        fun sessionForPhone(): String? {
            val live = phoneInstance ?: return null
            return synchronized(live.auth) {
                if (phoneInstance !== live) null else {
                    val token = live.auth.newSession()
                    "$COOKIE=$token; Max-Age=${AuthSecurity.SESSION_MS / 1000}; Path=/; HttpOnly; SameSite=Strict"
                }
            }
        }

        /** The private, non-exported phone settings screen is already trusted. */
        fun changePasswordFromPhone(ctx: Context, password: String) {
            require(PhoneSettings.validPassword(password)) { "Use 12–128 characters without control characters" }
            val live = phoneInstance
            if (live != null) synchronized(live.auth) {
                live.cfg.dashboardPassword = password
                live.auth.revokeSessions()
            } else {
                val config = Config(ctx)
                config.dashboardPassword = password
                AuthSecurity(config.dashboardAuth, persist = { config.dashboardAuth = it }).revokeSessions()
            }
        }

        private const val COOKIE = "homedroid_session"
        private val PNG_NAME_RE = Regex("[a-z0-9-]+\\.png")
        private val VENDOR = setOf("xterm.js", "xterm.css", "addon-fit.js", "JetBrainsMono-Regular.woff2")

        private val SECURITY_HEADERS = mapOf(
            "Content-Security-Policy" to "default-src 'self'; img-src 'self' blob:; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; object-src 'none'; frame-src http: https:; base-uri 'none'; frame-ancestors 'none'; form-action 'self'",
            "X-Frame-Options" to "DENY",
            "Referrer-Policy" to "no-referrer",
        )

        private val CORE = listOf(
            Core("ssh", "SSH & SFTP", "Shell and file transfer, public-key login only.", Config.DEFAULT_SSH_PORT, "sshd"),
            Core("web", "Web hosting", "Caddy web server for ~/www and deployed sites.", 8080, "caddy"),
            Core("tunnel", "Cloudflare Tunnel", "Publishes services on the internet, no port forwarding.", 0, "cloudflared"),
            Core("tailscale", "Tailscale", "Private access from your own devices, anywhere. No VPN slot or root needed.", 0, "tailscaled"),
        )
    }
}
