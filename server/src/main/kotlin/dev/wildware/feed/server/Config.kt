package dev.wildware.feed.server

/**
 * Configuration, from the environment, with the TS server's names, defaults and rules
 * (spec/01-config-and-auth.md §1). A bad value fails at boot naming the variable.
 */
data class Config(
    val dataDir: String,
    val adminPasswordHash: String,
    val sessionSecret: String,
    val tokenSecret: String,
    val publicBaseUrl: String,
    val maxImageBytes: Long,
    val maxVideoBytes: Long,
    val maxFileBytes: Long,
    /** HOLD_S. Nothing waits on it any more (request_input returns at once); kept so the setting still parses. */
    val holdSeconds: Int,
    val apns: Apns?,
    /** Where to listen (adapter-node's PORT/HOST; same defaults). */
    val port: Int,
    val host: String,
    /** The origin requests are taken to come from, for the CSRF check and redirects. */
    val origin: String,
    /** adapter-node's ADDRESS_HEADER and XFF_DEPTH: where the client address comes from (null: the socket). */
    val addressHeader: String? = null,
    val xffDepth: Int = 1,
    /**
     * Exempt loopback clients (127.0.0.0/8, ::1) from the sign-in lockout. Only a desktop app hosting
     * the server sets it: there every client is 127.0.0.1, so one bad script would lock the owner out.
     */
    val trustLoopback: Boolean = false,
    /** DATABASE_URL: Postgres (Heroku's `postgres://` form or a JDBC URL). Unset: SQLite in [dataDir]. */
    val databaseUrl: String? = null,
    /** MEDIA_STORE=s3 and S3_*: media in a bucket (Cloudflare R2, S3, MinIO). Null: on disk under [dataDir]. */
    val s3: S3? = null,
    /** FFMPEG_THREADS: ffmpeg's thread cap (null: ffmpeg decides). DERIVE_WORKERS: derivations at once. */
    val ffmpegThreads: Int? = null,
    val deriveWorkers: Int = 2,
    /** LARGE_MEDIA_BYTES: originals bigger than this are measured from a link, never fetched whole or transcoded. */
    val largeMediaBytes: Long = dev.wildware.feed.server.media.Derive.LARGE_BYTES,
    /**
     * WEB_DIR: the web app's bundle, served at the site's root. Unset: the `web` folder of the
     * installed server, when it has one. Null: no web app; every page path answers 404.
     */
    val webDir: String? = null,
    /** SECRETS_KEY and SECRETS_KEY_OLD: what seals shared secrets (docs/SECRETS.md). Null: secrets are off. */
    val secretsKeys: SecretsKeys? = null,
    /**
     * ROW_SECURITY=on: Postgres row security on every team table (docs/HOSTING.md §2), the backstop
     * that keeps a forgotten `team_id` from showing one team another's rows. Off by default, and
     * nothing on SQLite. Null (tests, the desktop app): leave the database as it is.
     */
    val rowSecurity: Boolean? = null,
    /**
     * TEAM_DOMAIN: many teams on one server (docs/HOSTING.md §4). A request to
     * `<slug>.<teamDomain>` is that team's; the bare domain is the directory (the admin API and
     * `/api/server` only); any other address is the home team's, as on a self-hosted server.
     * Unset: one team, the home team, at every address. Needs Postgres, and turns row security on.
     */
    val teamDomain: String? = null,
    /**
     * ADMIN_API_KEYS: the keys the control plane signs admin calls with (comma-separated, two
     * while one is rotated). Unset: every `/admin/` route answers 404. [toString] leaves them out.
     */
    val adminApiKeys: List<String> = emptyList(),
    /**
     * CONTROL_PLANE_ORIGIN: the control plane's own origin (`https://feed.example.com`), the only
     * page allowed to post a browser sign-in ticket to `/auth/ticket`. Unset: that route answers 404.
     */
    val controlPlaneOrigin: String? = null,
    /**
     * ADMIN_HOST: with many teams, one more address that is the directory (the admin API), for
     * when TEAM_DOMAIN itself is another site's (a marketing page). Under TEAM_DOMAIN, its first
     * label must be a name no team may take (`admin`).
     */
    val adminHost: String? = null,
    /**
     * BEHIND_CLOUDFLARE=on: some requests come through Cloudflare and some straight to the
     * router. A request whose router-seen peer is one of [cloudflareRanges] is taken to be from
     * the address in CF-Connecting-IP; any other request from that peer, as before. Without the
     * check, a request sent straight to the server could name any address it liked.
     */
    val behindCloudflare: Boolean = false,
    /** CLOUDFLARE_IPS: Cloudflare's address ranges (comma-separated CIDRs); unset: [CloudflareIps.DEFAULT]. */
    val cloudflareRanges: List<String> = CloudflareIps.DEFAULT,
    /**
     * CLOUDFLARE_ORIGIN_SECRET: the value our Cloudflare rule puts in the `Feed-Origin-Auth` header
     * of every request it passes on. Required with [behindCloudflare]; [toString] leaves it out.
     */
    val cloudflareOriginSecret: String? = null,
    /**
     * Set only by the desktop app, fresh each time it starts its own server: `GET /api/server?proof=`
     * answers with an HMAC of the nonce under it, so the app knows it reached the server it started
     * before it sends that server a key. [toString] leaves it out.
     */
    val localProofKey: String? = null,
    /**
     * Who sent feedback goes to, as the app and an agent's approval card name them (FEEDBACK_RECIPIENT,
     * such as "Wildware"; server/spec/14-feedback.md). It goes to Sentry on SENTRY_DSN, or nowhere.
     */
    val feedbackRecipient: String? = null,
    /**
     * MEDIA_EDGE_URL and MEDIA_EDGE_SECRET (with MEDIA_STORE=s3): media is sent from the edge Worker
     * (`media-edge/`, docs/HOSTING.md §4). `/media/<id>/<variant>` checks access as always, then
     * redirects to a link signed under the secret. Null: the server sends the bytes itself.
     */
    val mediaEdge: MediaEdgeConfig? = null,
    /**
     * GITHUB_APP_*: the GitHub App that puts pull requests on cards (docs/GITHUB.md). Null: GitHub
     * is off. [toString] leaves its secrets out.
     */
    val github: GitHub? = null,
) {
    /** Many teams ([teamDomain] set). */
    val multiTeam: Boolean get() = teamDomain != null

    override fun toString(): String =
        "Config(dataDir=$dataDir, publicBaseUrl=$publicBaseUrl, port=$port, host=$host, databaseUrl=${databaseUrl?.let { "set" }}, " +
            "s3=$s3, mediaEdge=${mediaEdge?.url}, teamDomain=$teamDomain, adminApiKeys=${adminApiKeys.size})"

    /** The key secrets are sealed under now, and older ones still accepted while they are re-sealed. [toString] leaves them out. */
    class SecretsKeys(val current: String, val old: List<String> = emptyList()) {
        override fun toString() = "SecretsKeys(${old.size} old)"
    }

    /** A private S3-compatible bucket, addressed path-style. [toString] leaves the secret out. */
    data class S3(val endpoint: String, val bucket: String, val accessKeyId: String, val secretAccessKey: String, val region: String) {
        override fun toString() = "S3(endpoint=$endpoint, bucket=$bucket)"
    }

    /** Where the media edge is and the secret its links are signed under. [toString] leaves the secret out. */
    /** The GitHub App: its URL name, client id and secret, private key (PEM text) and webhook secret. */
    data class GitHub(val slug: String, val clientId: String, val clientSecret: String, val privateKey: String, val webhookSecret: String) {
        override fun toString() = "GitHub(slug=$slug)"
    }

    data class MediaEdgeConfig(val url: String, val secret: String) {
        override fun toString() = "MediaEdgeConfig(url=$url)"
    }

    /** [keyPath] is APNS_KEY_PATH; on a host with no lasting files, [keyText] (APNS_KEY, the .p8 contents) instead. */
    data class Apns(val keyId: String, val teamId: String, val keyPath: String, val bundleId: String, val keyText: String? = null) {
        override fun toString() = "Apns(keyId=$keyId, teamId=$teamId, keyPath=$keyPath, bundleId=$bundleId)"
    }

    class Invalid(val issues: List<String>) :
        IllegalArgumentException("Invalid configuration:\n  " + issues.joinToString("\n  "))

    companion object {
        const val MIN_SECRET_LENGTH = 32

        /** Read and check [env]. An empty string counts as unset, as in the TS server. */
        fun load(env: Map<String, String> = System.getenv()): Config {
            val get = { name: String -> env[name]?.takeIf { it.isNotEmpty() } }
            val issues = mutableListOf<String>()

            fun bytes(name: String, fallback: Long): Long {
                val raw = get(name) ?: return fallback
                val n = jsNumber(raw)
                return when {
                    n == null -> { issues += "$name: Invalid input: expected number, received NaN"; fallback }
                    n != Math.floor(n) || n.isInfinite() -> { issues += "$name: Invalid input: expected int, received number"; fallback }
                    n <= 0 -> { issues += "$name: Too small: expected number to be >0"; fallback }
                    else -> n.toLong()
                }
            }

            fun secret(name: String): String {
                val value = get(name)
                if (value == null) issues += "$name: $name is required"
                else if (value.length < MIN_SECRET_LENGTH) issues += "$name: $name must be at least $MIN_SECRET_LENGTH characters"
                return value ?: ""
            }

            val dataDir = get("DATA_DIR") ?: "data"
            val hash = get("ADMIN_PASSWORD_HASH")
            if (hash == null) issues += "ADMIN_PASSWORD_HASH: ADMIN_PASSWORD_HASH is required"
            else if (!hash.startsWith("\$argon2id\$")) issues += "ADMIN_PASSWORD_HASH: ADMIN_PASSWORD_HASH must be an argon2id hash"
            val sessionSecret = secret("SESSION_SECRET")
            val tokenSecret = secret("TOKEN_SECRET")

            val rawBase = get("PUBLIC_BASE_URL") ?: "http://localhost:5173"
            if (!Regex("^https?://[^/]+").containsMatchIn(rawBase)) issues += "PUBLIC_BASE_URL: PUBLIC_BASE_URL must be an absolute http(s) URL"
            val base = rawBase.trimEnd('/')

            val maxImage = bytes("MAX_IMAGE_BYTES", 10L * 1024 * 1024)
            val maxVideo = bytes("MAX_VIDEO_BYTES", 200L * 1024 * 1024)
            val maxFile = bytes("MAX_FILE_BYTES", 50L * 1024 * 1024)
            val largeMedia = bytes("LARGE_MEDIA_BYTES", dev.wildware.feed.server.media.Derive.LARGE_BYTES)

            var hold = 55
            get("HOLD_S")?.let { raw ->
                val n = jsNumber(raw)
                when {
                    n == null -> issues += "HOLD_S: Invalid input: expected number, received NaN"
                    n != Math.floor(n) -> issues += "HOLD_S: Invalid input: expected int, received number"
                    n < 1 -> issues += "HOLD_S: Too small: expected number to be >=1"
                    n > 59 -> issues += "HOLD_S: Too big: expected number to be <=59"
                    else -> hold = n.toInt()
                }
            }

            val fieldsOk = issues.isEmpty()
            // APNS_KEY (the key itself, for hosts like Heroku) stands in for APNS_KEY_PATH.
            val apnsKey = get("APNS_KEY")?.replace("\\n", "\n")
            val apnsParts = listOf("APNS_KEY_ID", "APNS_TEAM_ID", "APNS_KEY_PATH", "APNS_BUNDLE_ID").map(get)
                .let { if (apnsKey != null && it[2] == null) it.toMutableList().apply { this[2] = "APNS_KEY" } else it }
            if (fieldsOk && apnsParts.any { it == null } && apnsParts.any { it != null }) {
                issues += "APNS_KEY_ID, APNS_TEAM_ID, APNS_KEY_PATH and APNS_BUNDLE_ID must be set together, or none"
            }

            val s3 = when (val store = get("MEDIA_STORE") ?: "local") {
                "local" -> null
                "s3" -> {
                    val parts = listOf("S3_ENDPOINT", "S3_BUCKET", "S3_ACCESS_KEY_ID", "S3_SECRET_ACCESS_KEY").associateWith(get)
                    parts.filterValues { it == null }.keys.forEach { issues += "$it: $it is required when MEDIA_STORE is s3" }
                    val endpoint = parts["S3_ENDPOINT"]
                    if (endpoint != null && !Regex("^https?://[^/]+").containsMatchIn(endpoint)) issues += "S3_ENDPOINT: S3_ENDPOINT must be an absolute http(s) URL"
                    if (parts.values.all { it != null }) {
                        S3(endpoint!!.trimEnd('/'), parts["S3_BUCKET"]!!, parts["S3_ACCESS_KEY_ID"]!!, parts["S3_SECRET_ACCESS_KEY"]!!, get("S3_REGION") ?: "auto")
                    } else {
                        null
                    }
                }
                else -> { issues += "MEDIA_STORE: MEDIA_STORE must be local or s3, not $store"; null }
            }

            val edgeUrl = get("MEDIA_EDGE_URL")?.trim()?.trimEnd('/')
            val edgeSecret = get("MEDIA_EDGE_SECRET")
            if ((edgeUrl == null) != (edgeSecret == null)) issues += "MEDIA_EDGE_URL: MEDIA_EDGE_URL and MEDIA_EDGE_SECRET must be set together, or neither"
            if (edgeUrl != null && !Regex("^https://[^/?#\\s]+$").matches(edgeUrl)) issues += "MEDIA_EDGE_URL: MEDIA_EDGE_URL must be an https origin, such as https://media.example.com"
            if (edgeSecret != null && edgeSecret.length < MIN_SECRET_LENGTH) issues += "MEDIA_EDGE_SECRET: MEDIA_EDGE_SECRET must be at least $MIN_SECRET_LENGTH characters"
            if (edgeUrl != null && get("MEDIA_STORE") != "s3") issues += "MEDIA_EDGE_URL: the media edge serves from a bucket, so it needs MEDIA_STORE=s3"

            val secretsKey = get("SECRETS_KEY")
            if (secretsKey != null && secretsKey.length < MIN_SECRET_LENGTH) issues += "SECRETS_KEY: SECRETS_KEY must be at least $MIN_SECRET_LENGTH characters"
            val oldSecretsKeys = get("SECRETS_KEY_OLD")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            if (oldSecretsKeys.any { it.length < MIN_SECRET_LENGTH }) issues += "SECRETS_KEY_OLD: each old key must be at least $MIN_SECRET_LENGTH characters"
            if (oldSecretsKeys.isNotEmpty() && secretsKey == null) issues += "SECRETS_KEY_OLD: SECRETS_KEY_OLD needs SECRETS_KEY, the key to re-seal under"

            val rowSecurity = when (val raw = get("ROW_SECURITY") ?: "off") {
                "on" -> true
                "off" -> false
                else -> { issues += "ROW_SECURITY: ROW_SECURITY must be on or off, not $raw"; false }
            }

            val teamDomain = get("TEAM_DOMAIN")?.trim()?.lowercase()?.trimEnd('.')
            if (teamDomain != null) {
                if (!Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$").matches(teamDomain)) {
                    issues += "TEAM_DOMAIN: TEAM_DOMAIN must be a domain name, such as feed.example.com"
                }
                if (get("DATABASE_URL") == null) issues += "TEAM_DOMAIN: many teams need Postgres (DATABASE_URL)"
                // The home team's own address can't be a team's: a customer could take its name.
                val homeHost = Regex("^https?://([^/:]+)").find(base)?.groupValues?.get(1)?.lowercase()?.trimEnd('.')
                if (homeHost != null && (homeHost == teamDomain || homeHost.endsWith(".$teamDomain"))) {
                    issues += "TEAM_DOMAIN: PUBLIC_BASE_URL (the home team's address) must not be $teamDomain or under it"
                }
                if (rowSecurity == false && get("ROW_SECURITY") != null) issues += "ROW_SECURITY: many teams (TEAM_DOMAIN) always run with row security on"
            }
            val adminKeys = get("ADMIN_API_KEYS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            if (adminKeys.any { it.length < MIN_SECRET_LENGTH }) issues += "ADMIN_API_KEYS: each key must be at least $MIN_SECRET_LENGTH characters"
            if (adminKeys.size > 2) issues += "ADMIN_API_KEYS: at most two keys (the current one and the one being retired)"
            val adminHost = get("ADMIN_HOST")?.trim()?.lowercase()?.trimEnd('.')
            if (adminHost != null) {
                if (teamDomain == null) issues += "ADMIN_HOST: ADMIN_HOST needs TEAM_DOMAIN"
                if (!Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$").matches(adminHost)) {
                    issues += "ADMIN_HOST: ADMIN_HOST must be a host name, such as admin.feed.example.com"
                } else if (adminHost == Regex("^https?://([^/:]+)").find(base)?.groupValues?.get(1)?.lowercase()?.trimEnd('.')) {
                    issues += "ADMIN_HOST: ADMIN_HOST can't be the home team's own address (PUBLIC_BASE_URL)"
                } else if (teamDomain != null && adminHost.endsWith(".$teamDomain")) {
                    val label = adminHost.removeSuffix(".$teamDomain")
                    if ('.' in label || label !in dev.wildware.feed.server.domain.Teams.RESERVED_SLUGS) {
                        issues += "ADMIN_HOST: under TEAM_DOMAIN, ADMIN_HOST must be a reserved name such as admin.$teamDomain"
                    }
                }
            }
            val behindCloudflare = when (val raw = get("BEHIND_CLOUDFLARE") ?: "off") {
                "on" -> true
                "off" -> false
                else -> { issues += "BEHIND_CLOUDFLARE: BEHIND_CLOUDFLARE must be on or off, not $raw"; false }
            }
            val cloudflareRanges = get("CLOUDFLARE_IPS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: CloudflareIps.DEFAULT
            cloudflareRanges.filter { CloudflareIps.parse(it) == null }.forEach { issues += "CLOUDFLARE_IPS: $it is not a CIDR range, or wider than /8 (IPv4) or /16 (IPv6)" }
            if (behindCloudflare && get("ADDRESS_HEADER")?.lowercase() != "x-forwarded-for") {
                issues += "BEHIND_CLOUDFLARE: needs ADDRESS_HEADER=X-Forwarded-For (the router's record of who connected)"
            }
            // Behind a proxy every client arrives from the proxy's address, so one lockout would hold
            // everyone (spec/01 §1.3). A server that really faces the internet says so.
            val trustSocket = get("TRUST_SOCKET_ADDRESS")?.lowercase() == "true"
            if (base.startsWith("https://") && get("ADDRESS_HEADER") == null && !trustSocket) {
                issues += "ADDRESS_HEADER: PUBLIC_BASE_URL is https, so this server is likely behind a proxy. Set ADDRESS_HEADER=X-Forwarded-For " +
                    "and XFF_DEPTH=1 so each client has its own sign-in limit, or TRUST_SOCKET_ADDRESS=true if clients connect to it directly"
            }
            val originSecret = get("CLOUDFLARE_ORIGIN_SECRET")
            if (behindCloudflare && originSecret == null) issues += "BEHIND_CLOUDFLARE: needs CLOUDFLARE_ORIGIN_SECRET, the header our Cloudflare rule adds"
            if (originSecret != null && originSecret.length < MIN_SECRET_LENGTH) issues += "CLOUDFLARE_ORIGIN_SECRET: CLOUDFLARE_ORIGIN_SECRET must be at least $MIN_SECRET_LENGTH characters"
            val controlPlane = get("CONTROL_PLANE_ORIGIN")?.trim()?.trimEnd('/')
            if (controlPlane != null && !Regex("^https?://[^/?#\\s]+$").matches(controlPlane)) {
                issues += "CONTROL_PLANE_ORIGIN: CONTROL_PLANE_ORIGIN must be an origin, such as https://feed.example.com"
            }

            val githubNames = listOf("GITHUB_APP_SLUG", "GITHUB_APP_CLIENT_ID", "GITHUB_APP_CLIENT_SECRET", "GITHUB_APP_PRIVATE_KEY", "GITHUB_APP_WEBHOOK_SECRET")
            val githubValues = githubNames.associateWith { get(it)?.trim()?.takeIf { v -> v.isNotEmpty() } }
            val github = when {
                githubValues.values.all { it == null } -> null
                githubValues.values.any { it == null } -> {
                    issues += "GITHUB_APP_*: set all of ${githubNames.joinToString(", ")}, or none (missing: ${githubValues.filterValues { it == null }.keys.joinToString(", ")})"
                    null
                }
                else -> {
                    val webhookSecret = githubValues["GITHUB_APP_WEBHOOK_SECRET"]!!
                    if (webhookSecret.length < MIN_SECRET_LENGTH) issues += "GITHUB_APP_WEBHOOK_SECRET: must be at least $MIN_SECRET_LENGTH characters"
                    val key = githubValues["GITHUB_APP_PRIVATE_KEY"]!!
                    if (runCatching { dev.wildware.feed.server.github.HttpGitHubApi.loadKey(key) }.isFailure) {
                        issues += "GITHUB_APP_PRIVATE_KEY: not an RSA private key in PEM form (the app's .pem file)"
                    }
                    GitHub(githubValues["GITHUB_APP_SLUG"]!!, githubValues["GITHUB_APP_CLIENT_ID"]!!, githubValues["GITHUB_APP_CLIENT_SECRET"]!!, key, webhookSecret)
                }
            }

            if (issues.isNotEmpty()) throw Invalid(issues)

            val port = env["PORT"]?.takeIf { it.isNotBlank() }?.toIntOrNull() ?: 3000
            val host = env["HOST"]?.takeIf { it.isNotBlank() } ?: "0.0.0.0"
            val origin = env["ORIGIN"]?.takeIf { it.isNotBlank() }?.trimEnd('/') ?: base

            return Config(
                dataDir = dataDir,
                adminPasswordHash = hash!!,
                sessionSecret = sessionSecret,
                tokenSecret = tokenSecret,
                publicBaseUrl = base,
                maxImageBytes = maxImage,
                maxVideoBytes = maxVideo,
                maxFileBytes = maxFile,
                holdSeconds = hold,
                apns = if (apnsParts.all { it != null }) Apns(apnsParts[0]!!, apnsParts[1]!!, apnsParts[2]!!, apnsParts[3]!!, apnsKey.takeIf { apnsParts[2] == "APNS_KEY" }) else null,
                port = port,
                host = host,
                origin = origin,
                addressHeader = env["ADDRESS_HEADER"]?.takeIf { it.isNotBlank() }?.lowercase(),
                xffDepth = env["XFF_DEPTH"]?.toIntOrNull() ?: 1,
                databaseUrl = env["DATABASE_URL"]?.takeIf { it.isNotBlank() },
                s3 = s3,
                ffmpegThreads = env["FFMPEG_THREADS"]?.toIntOrNull()?.takeIf { it > 0 },
                deriveWorkers = env["DERIVE_WORKERS"]?.toIntOrNull()?.takeIf { it > 0 } ?: 2,
                largeMediaBytes = largeMedia,
                webDir = env["WEB_DIR"]?.takeIf { it.isNotBlank() } ?: dev.wildware.feed.server.http.WebApp.besideInstall(),
                secretsKeys = secretsKey?.let { SecretsKeys(it, oldSecretsKeys.filter { old -> old != it }) },
                rowSecurity = rowSecurity || teamDomain != null,
                teamDomain = teamDomain,
                adminApiKeys = adminKeys,
                controlPlaneOrigin = controlPlane,
                adminHost = adminHost,
                behindCloudflare = behindCloudflare,
                cloudflareRanges = cloudflareRanges,
                cloudflareOriginSecret = originSecret,
                feedbackRecipient = get("FEEDBACK_RECIPIENT")?.trim()?.takeIf { it.isNotEmpty() }?.take(60),
                mediaEdge = if (edgeUrl != null && edgeSecret != null) MediaEdgeConfig(edgeUrl, edgeSecret) else null,
                github = github,
            )
        }

        /** JavaScript's `Number(string)`, enough of it: trims, accepts decimal, hex and exponents; null for NaN. */
        internal fun jsNumber(raw: String): Double? {
            val s = raw.trim()
            if (s.isEmpty()) return 0.0
            if (Regex("^0[xX][0-9a-fA-F]+$").matches(s)) return s.substring(2).toLong(16).toDouble()
            if (!Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?$").matches(s)) return null
            return s.toDouble()
        }
    }
}
