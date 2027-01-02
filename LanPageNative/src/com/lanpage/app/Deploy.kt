package com.lanpage.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.Properties

/**
 * 2.6.0: one-click public deployment to GitHub Pages.
 *
 * Everything here is pure JDK (HttpURLConnection, no Android APIs) so the
 * complete flow — account validation, repo creation, Git Data API upload,
 * Pages enablement, history — is exercised by desktop JVM tests against a
 * mock GitHub API server.
 */

data class DeployHttpResponse(val code: Int, val body: String = "", val bytes: ByteArray = ByteArray(0))

/** Pluggable HTTP transport (tests can swap it; production uses HttpURLConnection). */
fun interface DeployTransport {
    fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?): DeployHttpResponse
}

object UrlDeployTransport : DeployTransport {
    override fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?): DeployHttpResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "LanPage/2.6.0")
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            if (body != null) {
                conn.doOutput = true
                if (headers.keys.none { it.equals("Content-Type", true) }) {
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { readLimited(it, 4 * 1024 * 1024) } ?: ByteArray(0)
            return DeployHttpResponse(code, String(bytes, Charsets.UTF_8), bytes)
        } finally {
            conn.disconnect()
        }
    }
}

private fun readLimited(input: InputStream, max: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        val keep = minOf(n, max - total)
        if (keep > 0) {
            out.write(buf, 0, keep)
            total += keep
        }
        if (total >= max) break
    }
    return out.toByteArray()
}

/** Tiny JSON helpers for GitHub API payloads (flat objects + one nested sha lookup). */
object DeployJson {
    fun str(value: String?): String {
        if (value == null) return "null"
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** Reads a JSON string field (first occurrence) and decodes the common escapes. */
    fun field(json: String, key: String): String? {
        val needle = "\"" + key + "\""
        var from = 0
        while (true) {
            val i = json.indexOf(needle, from)
            if (i < 0) return null
            var j = i + needle.length
            while (j < json.length && (json[j] == ' ' || json[j] == '\t' || json[j] == '\n' || json[j] == '\r')) j++
            if (j >= json.length || json[j] != ':') {
                from = i + needle.length
                continue
            }
            j++
            while (j < json.length && (json[j] == ' ' || json[j] == '\t' || json[j] == '\n' || json[j] == '\r')) j++
            if (j >= json.length || json[j] != '"') {
                from = i + needle.length
                continue
            }
            // decode string literal
            val sb = StringBuilder()
            j++
            while (j < json.length) {
                val c = json[j]
                if (c == '"') return sb.toString()
                if (c == '\\' && j + 1 < json.length) {
                    j++
                    when (val e = json[j]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (j + 4 < json.length) {
                                val hex = json.substring(j + 1, j + 5)
                                val code = hex.toIntOrNull(16)
                                if (code != null) sb.append(code.toChar())
                                j += 4
                            }
                        }
                        else -> sb.append(e)
                    }
                    j++
                } else {
                    sb.append(c)
                    j++
                }
            }
            return sb.toString()
        }
    }

    fun int(fieldValue: String?): Int? = fieldValue?.trim()?.toIntOrNull()

    /** Extracts `"object": { ... "sha": "..." }` (git ref responses). */
    fun objectSha(json: String): String? {
        val i = json.indexOf("\"object\"")
        if (i < 0) return null
        val sub = json.substring(i)
        return field(sub, "sha")
    }

    fun errorMessage(json: String, fallback: String): String {
        val m = field(json, "message")
        return if (!m.isNullOrBlank()) m else fallback
    }
}

data class GitHubAccount(
    val login: String,
    val name: String,
    val avatarUrl: String,
    val tokenHint: String
)

data class DeployRecord(
    val id: String,
    val ts: Long,
    val provider: String,
    val siteId: String,
    val slug: String,
    val title: String,
    val repo: String,
    val url: String,
    val branch: String,
    val commit: String,
    val status: String,
    val statusText: String,
    /** Provider-specific extra data: Cloudflare deployment id | Netlify "siteId|deployId". */
    val extra: String = ""
)

data class DeployOutcome(
    val ok: Boolean,
    val error: String? = null,
    val url: String? = null,
    val message: String? = null,
    val record: DeployRecord? = null
)

/** Thin GitHub REST v3 client over [DeployTransport]. */
class GitHubClient(
    val apiBase: String = DeployEndpoints.githubApi(),
    val token: String = "",
    val transport: DeployTransport = UrlDeployTransport
) {
    private fun headers(): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Accept"] = "application/vnd.github+json"
        h["X-GitHub-Api-Version"] = "2022-11-28"
        if (token.isNotBlank()) h["Authorization"] = "Bearer $token"
        return h
    }

    private fun get(path: String): DeployHttpResponse = transport.send("GET", apiBase + path, headers(), null)
    private fun post(path: String, json: String): DeployHttpResponse =
        transport.send("POST", apiBase + path, headers(), json.toByteArray(Charsets.UTF_8))
    private fun put(path: String, json: String): DeployHttpResponse =
        transport.send("PUT", apiBase + path, headers(), json.toByteArray(Charsets.UTF_8))
    private fun patch(path: String, json: String): DeployHttpResponse =
        transport.send("PATCH", apiBase + path, headers(), json.toByteArray(Charsets.UTF_8))

    fun user(): Pair<GitHubAccount?, String?> {
        val r = get("/user")
        if (r.code == 401) return Pair(null, "GitHub 令牌无效或已过期（401），请重新生成并粘贴")
        if (r.code !in 200..299) return Pair(null, "验证 GitHub 账号失败（${r.code}）：" + DeployJson.errorMessage(r.body, "请求失败"))
        val login = DeployJson.field(r.body, "login") ?: return Pair(null, "GitHub 返回内容缺少 login")
        val acct = GitHubAccount(
            login = login,
            name = DeployJson.field(r.body, "name") ?: "",
            avatarUrl = DeployJson.field(r.body, "avatar_url") ?: "",
            tokenHint = if (token.length <= 4) "…" else "…" + token.takeLast(4)
        )
        return Pair(acct, null)
    }

    /** Creates a public/private repository under the authenticated user. */
    fun createRepo(name: String, privateRepo: Boolean, description: String): Triple<Int, String, String?> {
        // returns (httpCode, fullName, defaultBranchOrError)
        val payload = "{\"name\":${DeployJson.str(name)},\"private\":$privateRepo,\"description\":${DeployJson.str(description)},\"auto_init\":false,\"has_issues\":false,\"has_projects\":false,\"has_wiki\":false}"
        val r = post("/user/repos", payload)
        if (r.code in 200..299) {
            val full = DeployJson.field(r.body, "full_name") ?: name
            val branch = DeployJson.field(r.body, "default_branch") ?: "main"
            return Triple(r.code, full, branch)
        }
        return Triple(r.code, "", DeployJson.errorMessage(r.body, "创建仓库失败（${r.code}）"))
    }

    /** GET repo: returns (code, description, defaultBranch, message). */
    fun repoInfo(owner: String, repo: String): Pair<Int, Triple<String, String, String>> {
        val r = get("/repos/${enc(owner)}/${enc(repo)}")
        return Pair(
            r.code,
            Triple(
                DeployJson.field(r.body, "description") ?: "",
                DeployJson.field(r.body, "default_branch") ?: "main",
                DeployJson.errorMessage(r.body, "查询仓库失败（${r.code}）")
            )
        )
    }

    /** Returns (code, sha, message). 404/409 mean the repository has no commits yet. */
    fun refSha(owner: String, repo: String, branch: String): Triple<Int, String, String> {
        val r = get("/repos/${enc(owner)}/${enc(repo)}/git/ref/heads/${encRef(branch)}")
        if (r.code in 200..299) {
            val sha = DeployJson.objectSha(r.body) ?: DeployJson.field(r.body, "sha") ?: ""
            return Triple(r.code, sha, "")
        }
        return Triple(r.code, "", DeployJson.errorMessage(r.body, "读取分支失败（${r.code}）"))
    }

    fun createBlob(owner: String, repo: String, base64: String): Pair<String?, String?> {
        val payload = "{\"content\":${DeployJson.str(base64)},\"encoding\":\"base64\"}"
        val r = post("/repos/${enc(owner)}/${enc(repo)}/git/blobs", payload)
        if (r.code !in 200..299) return Pair(null, DeployJson.errorMessage(r.body, "上传二进制文件失败（${r.code}）"))
        return Pair(DeployJson.field(r.body, "sha"), null)
    }

    /** Creates a tree (without base_tree → the commit becomes a full snapshot). */
    fun createTree(owner: String, repo: String, entriesJson: String): Pair<String?, String?> {
        val payload = "{\"tree\":[$entriesJson]}"
        val r = post("/repos/${enc(owner)}/${enc(repo)}/git/trees", payload)
        if (r.code !in 200..299) return Pair(null, DeployJson.errorMessage(r.body, "创建目录树失败（${r.code}）"))
        return Pair(DeployJson.field(r.body, "sha"), null)
    }

    fun createCommit(owner: String, repo: String, message: String, treeSha: String, parents: List<String>): Pair<String?, String?> {
        val parentsJson = parents.joinToString(",", "[", "]") { DeployJson.str(it) }
        val payload = "{\"message\":${DeployJson.str(message)},\"tree\":${DeployJson.str(treeSha)},\"parents\":$parentsJson}"
        val r = post("/repos/${enc(owner)}/${enc(repo)}/git/commits", payload)
        if (r.code !in 200..299) return Pair(null, DeployJson.errorMessage(r.body, "创建提交失败（${r.code}）"))
        return Pair(DeployJson.field(r.body, "sha"), null)
    }

    fun createRef(owner: String, repo: String, branch: String, sha: String): String? {
        val payload = "{\"ref\":${DeployJson.str("refs/heads/$branch")},\"sha\":${DeployJson.str(sha)}}"
        val r = post("/repos/${enc(owner)}/${enc(repo)}/git/refs", payload)
        if (r.code !in 200..299) return DeployJson.errorMessage(r.body, "创建分支失败（${r.code}）")
        return null
    }

    /**
     * Moves [branch] forward to [sha] using the Merges API (POST .../merges).
     * POST is used instead of "PATCH /git/refs/..." on purpose: Android's
     * HttpURLConnection rejects PATCH, while a fast-forward merge (base is an
     * ancestor of head) simply advances the branch without creating a merge commit.
     */
    fun updateRef(owner: String, repo: String, branch: String, sha: String): String? {
        val payload = "{\"base\":${DeployJson.str(branch)},\"head\":${DeployJson.str(sha)},\"commit_message\":\"Deploy from LanPage\"}"
        val r = post("/repos/${enc(owner)}/${enc(repo)}/merges", payload)
        if (r.code in 200..299) return null
        if (r.code == 409) return "更新分支失败：仓库刚刚有了新提交（409），请重新点一次部署"
        return DeployJson.errorMessage(r.body, "更新分支失败（${r.code}）")
    }

    /** Enables (or re-points) GitHub Pages for the repository. Returns (code, htmlUrl, message). */
    fun enablePages(owner: String, repo: String, branch: String): Triple<Int, String, String> {
        val payload = "{\"source\":{\"branch\":${DeployJson.str(branch)},\"path\":\"/\"},\"build_type\":\"legacy\"}"
        var r = post("/repos/${enc(owner)}/${enc(repo)}/pages", payload)
        if (r.code == 409) {
            // Already enabled → update its source, which also triggers a new build.
            r = put("/repos/${enc(owner)}/${enc(repo)}/pages", payload)
        }
        if (r.code in 200..299) {
            return Triple(r.code, DeployJson.field(r.body, "html_url") ?: "", "")
        }
        if (r.code == 422) {
            // Pages may already exist; try the update endpoint once.
            val r2 = put("/repos/${enc(owner)}/${enc(repo)}/pages", payload)
            if (r2.code in 200..299) return Triple(r2.code, DeployJson.field(r2.body, "html_url") ?: "", "")
            return Triple(r2.code, "", DeployJson.errorMessage(r2.body, "开启 GitHub Pages 失败（${r2.code}）"))
        }
        return Triple(r.code, "", DeployJson.errorMessage(r.body, "开启 GitHub Pages 失败（${r.code}）"))
    }

    fun pagesInfo(owner: String, repo: String): Pair<Int, String> {
        val r = get("/repos/${enc(owner)}/${enc(repo)}/pages")
        if (r.code in 200..299) return Pair(r.code, DeployJson.field(r.body, "html_url") ?: "")
        return Pair(r.code, DeployJson.errorMessage(r.body, "查询 Pages 失败（${r.code}）"))
    }

    /** Latest Pages build status: (code, status e.g. queued/building/built/errored, message). */
    fun latestBuild(owner: String, repo: String): Triple<Int, String, String> {
        val r = get("/repos/${enc(owner)}/${enc(repo)}/pages/builds/latest")
        if (r.code in 200..299) return Triple(r.code, DeployJson.field(r.body, "status") ?: "", "")
        return Triple(r.code, "", DeployJson.errorMessage(r.body, "查询构建状态失败（${r.code}）"))
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** Encodes each path segment of a branch/ref, keeping the slashes. */
    private fun encRef(ref: String): String = ref.split('/').joinToString("/") { enc(it) }

    companion object {
        const val MANAGED_DESCRIPTION = "LanPage 一键部署的静态网站（由轻页 App 创建）"
    }
}

object DeployEndpoints {
    fun githubApi(): String = System.getProperty("lanpage.deploy.githubApi")?.trimEnd('/') ?: "https://api.github.com"
    fun githubWeb(): String = System.getProperty("lanpage.deploy.githubWeb")?.trimEnd('/') ?: "https://github.com"
    fun cloudflareApi(): String = System.getProperty("lanpage.deploy.cloudflareApi")?.trimEnd('/') ?: "https://api.cloudflare.com/client/v4"
    fun netlifyApi(): String = System.getProperty("lanpage.deploy.netlifyApi")?.trimEnd('/') ?: "https://api.netlify.com/api/v1"
}

/** Deploy limits kept intentionally conservative (cloud API / mobile network friendly). */
object DeployLimits {
    const val MAX_FILES = 1500
    const val MAX_TOTAL_BYTES = 45L * 1024 * 1024
    const val MAX_SINGLE_BYTES = 20L * 1024 * 1024
    const val KEEP_HISTORY = 60
}

object DeployProviders {
    const val GITHUB = "github"
    const val CLOUDFLARE = "cloudflare"
    const val NETLIFY = "netlify"
    val ALL = listOf(GITHUB, CLOUDFLARE, NETLIFY)

    fun label(provider: String): String = when (provider) {
        GITHUB -> "GitHub Pages"
        CLOUDFLARE -> "Cloudflare Pages"
        NETLIFY -> "Netlify"
        else -> provider
    }
}

/** A connected deployment provider account (token itself is never included). */
data class ProviderAccount(
    val provider: String,
    val login: String,
    val name: String = "",
    val hint: String = "",
    val detail: String = ""
)

// ============================================================================
// Cloudflare Pages client (Direct Upload, API v4)
// ============================================================================

class CloudflareClient(
    val apiBase: String = DeployEndpoints.cloudflareApi(),
    val token: String = "",
    val transport: DeployTransport = UrlDeployTransport
) {
    private fun headers(json: Boolean = false): MutableMap<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Authorization"] = "Bearer $token"
        h["Accept"] = "application/json"
        if (json) h["Content-Type"] = "application/json; charset=utf-8"
        return h
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun verifyToken(): String? {
        val r = transport.send("GET", apiBase + "/user/tokens/verify", headers(), null)
        if (r.code == 401 || r.code == 403) return "Cloudflare API 令牌无效或权限不足（${r.code}），请重新生成并粘贴"
        if (r.code !in 200..299) return "验证 Cloudflare 令牌失败（${r.code}）：" + cfError(r.body, "请求失败")
        if (!cfSuccess(r.body)) return "验证 Cloudflare 令牌失败：" + cfError(r.body, "令牌未通过验证")
        return null
    }

    /** Returns (list of (accountId, accountName), error). */
    fun listAccounts(): Pair<List<Pair<String, String>>, String?> {
        val r = transport.send("GET", apiBase + "/accounts", headers(), null)
        if (r.code !in 200..299) return Pair(emptyList(), "读取 Cloudflare 账户列表失败（${r.code}）：" + cfError(r.body, "请求失败"))
        val list = ArrayList<Pair<String, String>>()
        var pos = r.body.indexOf("\"result\":")
        if (pos < 0) return Pair(list, null)
        var searchFrom = pos + 9
        var guard = 0
        while (guard++ < 20) {
            val idIdx = r.body.indexOf("\"id\":", searchFrom)
            if (idIdx < 0) break
            val id = DeployJson.field(r.body.substring(idIdx), "id") ?: break
            val afterId = idIdx + r.body.substring(idIdx).indexOf(id) + id.length
            val name = DeployJson.field(r.body.substring(afterId), "name") ?: ""
            if (id.isNotBlank()) list.add(Pair(id, name))
            val next = r.body.indexOf("\"id\":", afterId)
            if (next < 0 || next == idIdx) break
            searchFrom = next
        }
        return Pair(list, null)
    }

    fun getProject(accountId: String, name: String): Pair<Int, String> {
        val r = transport.send("GET", apiBase + "/accounts/${enc(accountId)}/pages/projects/${enc(name)}", headers(), null)
        return Pair(r.code, r.body)
    }

    fun createProject(accountId: String, name: String): Pair<Int, String> {
        val payload = "{\"name\":${DeployJson.str(name)},\"production_branch\":\"main\"}"
        val r = transport.send("POST", apiBase + "/accounts/${enc(accountId)}/pages/projects", headers(true), payload.toByteArray(Charsets.UTF_8))
        return Pair(r.code, r.body)
    }

    /** Direct Upload: multipart form with a `manifest` JSON field and one part per file hash (SHA-256 hex). */
    fun createDeployment(accountId: String, name: String, manifestJson: String, filesByHash: List<Pair<String, ByteArray>>): Pair<Int, String> {
        val boundary = "----LanPageBoundary" + java.lang.Long.toHexString(System.nanoTime())
        val out = java.io.ByteArrayOutputStream()
        fun w(text: String) = out.write(text.toByteArray(Charsets.UTF_8))
        w("--$boundary\r\nContent-Disposition: form-data; name=\"manifest\"\r\n\r\n")
        w(manifestJson)
        w("\r\n")
        for ((hash, bytes) in filesByHash) {
            w("--$boundary\r\nContent-Disposition: form-data; name=\"$hash\"; filename=\"$hash\"\r\nContent-Type: application/octet-stream\r\n\r\n")
            out.write(bytes)
            w("\r\n")
        }
        w("--$boundary--\r\n")
        val h = headers()
        h["Content-Type"] = "multipart/form-data; boundary=$boundary"
        val r = transport.send("POST", apiBase + "/accounts/${enc(accountId)}/pages/projects/${enc(name)}/deployments", h, out.toByteArray())
        return Pair(r.code, r.body)
    }

    fun getDeployment(accountId: String, project: String, deployId: String): Pair<Int, String> {
        val r = transport.send("GET", apiBase + "/accounts/${enc(accountId)}/pages/projects/${enc(project)}/deployments/${enc(deployId)}", headers(), null)
        return Pair(r.code, r.body)
    }

    companion object {
        /** Cloudflare wraps every response in `"success": true/false` (tolerate optional whitespace). */
        fun cfSuccess(body: String): Boolean = Regex("\"success\"\\s*:\\s*true").containsMatchIn(body)

        fun cfError(body: String, fallback: String): String {
            val i = body.indexOf("\"errors\"")
            if (i >= 0) {
                val m = DeployJson.field(body.substring(i), "message")
                if (!m.isNullOrBlank()) return m
            }
            val m2 = DeployJson.field(body, "message")
            return if (!m2.isNullOrBlank()) m2 else fallback
        }
    }
}

// ============================================================================
// Netlify client (API v1, digest deploy)
// ============================================================================

class NetlifyClient(
    val apiBase: String = DeployEndpoints.netlifyApi(),
    val token: String = "",
    val transport: DeployTransport = UrlDeployTransport
) {
    private fun headers(json: Boolean = false): MutableMap<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Authorization"] = "Bearer $token"
        h["Accept"] = "application/json"
        if (json) h["Content-Type"] = "application/json; charset=utf-8"
        return h
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** Returns ((id, displayName, email), error). */
    fun userInfo(): Pair<Triple<String, String, String>?, String?> {
        val r = transport.send("GET", apiBase + "/user", headers(), null)
        if (r.code == 401) return Pair(null, "Netlify 令牌无效或已过期（401），请重新生成并粘贴")
        if (r.code !in 200..299) return Pair(null, "验证 Netlify 令牌失败（${r.code}）：" + netlifyError(r.body, "请求失败"))
        val id = DeployJson.field(r.body, "id") ?: ""
        val email = DeployJson.field(r.body, "email") ?: ""
        val full = DeployJson.field(r.body, "full_name") ?: ""
        val name = full.ifBlank { DeployJson.field(r.body, "name") ?: "" }
        if (id.isBlank() && email.isBlank()) return Pair(null, "Netlify 返回内容缺少用户信息")
        return Pair(Triple(id, name, email), null)
    }

    fun createSite(name: String): Pair<Int, String> {
        val payload = "{\"name\":${DeployJson.str(name)}}"
        val r = transport.send("POST", apiBase + "/sites", headers(true), payload.toByteArray(Charsets.UTF_8))
        return Pair(r.code, r.body)
    }

    fun getSite(siteId: String): Pair<Int, String> {
        val r = transport.send("GET", apiBase + "/sites/${enc(siteId)}", headers(), null)
        return Pair(r.code, r.body)
    }

    fun createDeploy(siteId: String, filesJson: String): Pair<Int, String> {
        val payload = "{\"files\":$filesJson,\"draft\":false}"
        val r = transport.send("POST", apiBase + "/sites/${enc(siteId)}/deploys", headers(true), payload.toByteArray(Charsets.UTF_8))
        return Pair(r.code, r.body)
    }

    fun uploadFile(deployId: String, relPath: String, bytes: ByteArray): Pair<Int, String> {
        val h = LinkedHashMap<String, String>()
        h["Authorization"] = "Bearer $token"
        h["Content-Type"] = "application/octet-stream"
        val encPath = relPath.split('/').joinToString("/") { enc(it) }
        val r = transport.send("PUT", apiBase + "/deploys/${enc(deployId)}/files/$encPath", h, bytes)
        return Pair(r.code, r.body)
    }

    fun getDeploy(deployId: String): Pair<Int, String> {
        val r = transport.send("GET", apiBase + "/deploys/${enc(deployId)}", headers(), null)
        return Pair(r.code, r.body)
    }

    companion object {
        fun netlifyError(body: String, fallback: String): String {
            val m = DeployJson.field(body, "message")
            if (!m.isNullOrBlank()) return m
            val e = DeployJson.field(body, "error")
            if (!e.isNullOrBlank()) return e
            return fallback
        }
    }
}

/**
 * Stores provider credentials + deploy history in the app-private deploy/ folder.
 * Nothing here is copied into config backups or returned to the browser: tokens
 * are only ever shown back as "…abcd".
 */
class DeployManager(val dir: File) {
    private val githubFile = File(dir, "github.properties")
    private val cloudflareFile = File(dir, "cloudflare.properties")
    private val netlifyFile = File(dir, "netlify.properties")
    private val historyFile = File(dir, "history.tsv")

    val githubWebBase: String get() = DeployEndpoints.githubWeb()
    val githubApiBase: String get() = DeployEndpoints.githubApi()

    // ------------------------------------------------------------------ creds

    fun githubAccount(): GitHubAccount? {
        val p = loadProps(githubFile) ?: return null
        val token = p.getProperty("token") ?: return null
        if (token.isBlank()) return null
        val login = p.getProperty("login") ?: return null
        return GitHubAccount(
            login = login,
            name = p.getProperty("name") ?: "",
            avatarUrl = p.getProperty("avatar") ?: "",
            tokenHint = tokenHint(token)
        )
    }

    fun githubToken(): String? = loadProps(githubFile)?.getProperty("token")?.takeIf { it.isNotBlank() }

    private fun tokenHint(token: String): String = if (token.length <= 4) "…" else "…" + token.takeLast(4)

    private fun providerFile(provider: String): File? = when (provider) {
        DeployProviders.GITHUB -> githubFile
        DeployProviders.CLOUDFLARE -> cloudflareFile
        DeployProviders.NETLIFY -> netlifyFile
        else -> null
    }

    /** Connected account for [provider] (never includes the token). */
    fun account(provider: String): ProviderAccount? {
        val p = loadProps(providerFile(provider) ?: return null) ?: return null
        val token = p.getProperty("token")?.takeIf { it.isNotBlank() } ?: return null
        return when (provider) {
            DeployProviders.GITHUB -> {
                val login = p.getProperty("login") ?: return null
                ProviderAccount(DeployProviders.GITHUB, login, p.getProperty("name") ?: "", tokenHint(token), "")
            }
            DeployProviders.CLOUDFLARE -> {
                val accId = p.getProperty("accountId") ?: ""
                val accName = p.getProperty("accountName") ?: ""
                ProviderAccount(DeployProviders.CLOUDFLARE, accName.ifBlank { accId }, accName, tokenHint(token), accId)
            }
            DeployProviders.NETLIFY -> {
                val login = p.getProperty("login") ?: return null
                ProviderAccount(DeployProviders.NETLIFY, login, p.getProperty("name") ?: "", tokenHint(token), p.getProperty("email") ?: "")
            }
            else -> null
        }
    }

    fun accounts(): Map<String, ProviderAccount> {
        val out = LinkedHashMap<String, ProviderAccount>()
        for (pv in DeployProviders.ALL) account(pv)?.let { out[pv] = it }
        return out
    }

    fun connect(provider: String, rawToken: String, accountIdRaw: String = "", transport: DeployTransport = UrlDeployTransport): DeployOutcome {
        val pv = provider.trim().lowercase(Locale.ROOT)
        if (pv !in DeployProviders.ALL) return DeployOutcome(false, error = "不支持的部署平台：$provider")
        val token = rawToken.trim()
        if (token.isEmpty()) return DeployOutcome(false, error = "请粘贴 " + DeployProviders.label(pv) + " 的访问令牌")
        if (token.any { it.isWhitespace() }) return DeployOutcome(false, error = "令牌里不应包含空格或换行，请检查是否复制完整")
        return when (pv) {
            DeployProviders.GITHUB -> githubConnect(token, transport)
            DeployProviders.CLOUDFLARE -> {
                val client = CloudflareClient(DeployEndpoints.cloudflareApi(), token, transport)
                val verr = client.verifyToken()
                if (verr != null) return DeployOutcome(false, error = verr)
                val (list, lerr) = client.listAccounts()
                if (lerr != null && list.isEmpty()) return DeployOutcome(false, error = lerr)
                val wanted = accountIdRaw.trim()
                var accId = ""
                var accName = ""
                if (wanted.isNotEmpty()) {
                    accId = wanted
                    accName = list.firstOrNull { it.first == wanted }?.second ?: ""
                } else {
                    val first = list.firstOrNull()
                    if (first == null) return DeployOutcome(false, error = "令牌里没有可访问的 Cloudflare 账户：请确认令牌权限包含「Account → Cloudflare Pages → Edit」和「Account → Account Settings → Read」，或在下方填写 Account ID")
                    accId = first.first
                    accName = first.second
                }
                val props = Properties()
                props.setProperty("token", token)
                props.setProperty("accountId", accId)
                props.setProperty("accountName", accName)
                props.setProperty("savedAt", System.currentTimeMillis().toString())
                saveProps(cloudflareFile, props)
                DeployOutcome(true, message = "已连接 Cloudflare 账号" + (if (accName.isNotBlank()) "：$accName" else "（$accId）"))
            }
            DeployProviders.NETLIFY -> {
                val client = NetlifyClient(DeployEndpoints.netlifyApi(), token, transport)
                val (info, err) = client.userInfo()
                if (info == null) return DeployOutcome(false, error = err)
                val login = info.third.ifBlank { info.second.ifBlank { info.first } }
                val props = Properties()
                props.setProperty("token", token)
                props.setProperty("login", login)
                props.setProperty("name", info.second)
                props.setProperty("email", info.third)
                props.setProperty("userId", info.first)
                props.setProperty("savedAt", System.currentTimeMillis().toString())
                saveProps(netlifyFile, props)
                DeployOutcome(true, message = "已连接 Netlify 账号 $login")
            }
            else -> DeployOutcome(false, error = "不支持的部署平台")
        }
    }

    /** Validates the GitHub token with GET /user and stores it on success. */
    fun githubConnect(rawToken: String, transport: DeployTransport = UrlDeployTransport): DeployOutcome {
        val token = rawToken.trim()
        if (token.isEmpty()) return DeployOutcome(false, error = "请粘贴 GitHub 令牌（Personal Access Token）")
        if (token.any { it.isWhitespace() }) return DeployOutcome(false, error = "令牌里不应包含空格或换行，请检查是否复制完整")
        val (acct, err) = GitHubClient(githubApiBase, token, transport).user()
        if (acct == null) return DeployOutcome(false, error = err)
        val p = Properties()
        p.setProperty("token", token)
        p.setProperty("login", acct.login)
        p.setProperty("name", acct.name)
        p.setProperty("avatar", acct.avatarUrl)
        p.setProperty("savedAt", System.currentTimeMillis().toString())
        saveProps(githubFile, p)
        return DeployOutcome(true, message = "已连接 GitHub 账号 @" + acct.login)
    }

    fun disconnect(provider: String) {
        val f = providerFile(provider.trim().lowercase(Locale.ROOT)) ?: return
        try {
            if (f.exists()) f.delete()
        } catch (_: Throwable) {
        }
    }

    fun githubDisconnect() = disconnect(DeployProviders.GITHUB)

    // ---------------------------------------------------------------- history

    fun history(): List<DeployRecord> = readHistory().sortedByDescending { it.ts }

    fun recordFor(id: String): DeployRecord? = readHistory().firstOrNull { it.id == id }

    private fun readHistory(): MutableList<DeployRecord> {
        val out = ArrayList<DeployRecord>()
        if (!historyFile.isFile) return out
        try {
            for (line in historyFile.readLines(Charsets.UTF_8)) {
                if (line.isBlank()) continue
                val f = line.split('\t').map { safeDecode(it) }
                if (f.size < 13) continue
                out.add(
                    DeployRecord(
                        id = f[0], ts = f[1].toLongOrNull() ?: 0L, provider = f[2], siteId = f[3], slug = f[4], title = f[5],
                        repo = f[6], url = f[7], branch = f[8], commit = f[9], status = f[10], statusText = f[11],
                        extra = f.getOrElse(12) { "" }
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun writeHistory(list: List<DeployRecord>) {
        try {
            if (!dir.exists()) dir.mkdirs()
            val sorted = list.sortedByDescending { it.ts }.take(DeployLimits.KEEP_HISTORY)
            val sb = StringBuilder()
            for (r in sorted) {
                sb.append(
                    listOf(
                        r.id, r.ts.toString(), r.provider, r.siteId, r.slug, r.title, r.repo, r.url,
                        r.branch, r.commit, r.status, r.statusText, r.extra
                    ).joinToString("\t") { safeEncode(it) }
                ).append('\n')
            }
            historyFile.writeText(sb.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private fun save(record: DeployRecord) {
        val list = readHistory()
        list.removeAll { it.id == record.id }
        list.add(record)
        writeHistory(list)
    }

    fun deleteRecord(id: String): Boolean {
        val list = readHistory()
        val removed = list.removeAll { it.id == id }
        if (removed) writeHistory(list)
        return removed
    }

    // --------------------------------------------------------------- deploy

    private fun nowStamp(): Pair<String, String> {
        val now = System.currentTimeMillis()
        return Pair(
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(now)) + "-" + (100 + java.util.Random().nextInt(900)),
            now.toString()
        )
    }

    /** Dispatches a deploy to the chosen provider. */
    fun deploySite(
        site: Site,
        content: SiteContent,
        provider: String,
        targetName: String,
        privateRepo: Boolean = false,
        commitMessage: String = "",
        transport: DeployTransport = UrlDeployTransport,
        onProgress: ((String) -> Unit)? = null
    ): DeployOutcome {
        return when (provider.trim().lowercase(Locale.ROOT)) {
            DeployProviders.GITHUB -> deployGitHub(site, content, targetName, privateRepo, commitMessage, transport, onProgress)
            DeployProviders.CLOUDFLARE -> deployCloudflare(site, content, targetName, commitMessage, transport, onProgress)
            DeployProviders.NETLIFY -> deployNetlify(site, content, targetName, commitMessage, transport, onProgress)
            else -> DeployOutcome(false, error = "不支持的部署平台：$provider")
        }
    }

    /**
     * One-click deploy to GitHub Pages: creates (or reuses a LanPage-managed) repository,
     * uploads a full snapshot via the Git Data API, enables GitHub Pages and records the URL.
     */
    fun deployGitHub(
        site: Site,
        content: SiteContent,
        repoNameRaw: String,
        privateRepo: Boolean,
        commitMessageRaw: String = "",
        transport: DeployTransport = UrlDeployTransport,
        onProgress: ((String) -> Unit)? = null
    ): DeployOutcome {
        val token = githubToken() ?: return DeployOutcome(false, error = "还没有连接 GitHub 账号，请先粘贴令牌连接")
        val client = GitHubClient(githubApiBase, token, transport)
        val (viewer, uerr) = client.user()
        if (viewer == null) return DeployOutcome(false, error = uerr)
        val owner = viewer.login
        val repoName = sanitizeRepoName(repoNameRaw.ifBlank { site.slug + "-site" })
        if (repoName.isEmpty()) return DeployOutcome(false, error = "仓库名不合法：只能包含字母、数字、点、下划线和连字符")
        // 0. validate the site snapshot BEFORE creating any repository on GitHub
        val files = content.listFiles().filter { it.size >= 0 && isDeployable(it.rel) }
        validateSnapshot(files)?.let { return DeployOutcome(false, error = it) }
        onProgress?.invoke("检查仓库 $owner/$repoName …")

        // 1. repository (create, or reuse only if it was created by LanPage)
        val (getCode, info) = client.repoInfo(owner, repoName)
        val branch: String
        var created = false
        if (getCode == 404) {
            onProgress?.invoke("创建仓库 $repoName …")
            val (code, full, br) = client.createRepo(repoName, privateRepo, GitHubClient.MANAGED_DESCRIPTION)
            if (code !in 200..299) {
                return DeployOutcome(false, error = "创建 GitHub 仓库失败：" + (br?.takeIf { it.isNotBlank() } ?: "HTTP $code"))
            }
            branch = br?.takeIf { it.isNotBlank() } ?: "main"
            created = true
        } else if (getCode in 200..299) {
            val (desc, defBranch, msg) = info
            val managed = desc.contains("LanPage") || history().any { it.provider == DeployProviders.GITHUB && it.repo.equals("$owner/$repoName", true) }
            if (!managed) {
                return DeployOutcome(false, error = "GitHub 上已存在同名仓库 $owner/$repoName，且不是由轻页创建的。为避免覆盖你现有的代码，请换一个仓库名（例如 ${repoName}-site）。")
            }
            branch = defBranch.ifBlank { "main" }
        } else {
            return DeployOutcome(false, error = "检查 GitHub 仓库失败：" + info.third)
        }
        // 2. build tree entries (text inline; binary via blob API)
        val entries = ArrayList<String>()
        var hasNoJekyll = false
        var skippedUnreadable = 0
        for (f in files) {
            val bytes = try {
                content.open(f.rel, 0)?.use { readLimited(it, (DeployLimits.MAX_SINGLE_BYTES + 1).toInt()) }
            } catch (_: Throwable) {
                null
            }
            if (bytes == null) {
                // Unreadable single file (e.g. a symlink pointing outside the site folder): skip it
                // instead of aborting the whole deploy. A revoked folder grant is already caught above.
                skippedUnreadable++
                continue
            }
            if (bytes.size > DeployLimits.MAX_SINGLE_BYTES) {
                return DeployOutcome(false, error = "文件「${f.rel}」超过单个文件上限 ${formatBytes(DeployLimits.MAX_SINGLE_BYTES)}")
            }
            if (bytes.isEmpty()) {
                entries.add("{\"path\":${DeployJson.str(f.rel)},\"mode\":\"100644\",\"type\":\"blob\",\"content\":\"\"}")
                if (f.rel == ".nojekyll") hasNoJekyll = true
                continue
            }
            val text = decodeUtf8Strict(bytes)
            if (text != null && bytes.size <= 2 * 1024 * 1024) {
                entries.add("{\"path\":${DeployJson.str(f.rel)},\"mode\":\"100644\",\"type\":\"blob\",\"content\":${DeployJson.str(text)}}")
            } else {
                onProgress?.invoke("上传 ${f.rel}（${formatBytes(bytes.size.toLong())}）…")
                val (blobSha, berr) = client.createBlob(owner, repoName, Base64.getEncoder().encodeToString(bytes))
                if (blobSha == null) return DeployOutcome(false, error = "上传文件「${f.rel}」失败：${berr ?: "未知错误"}")
                entries.add("{\"path\":${DeployJson.str(f.rel)},\"mode\":\"100644\",\"type\":\"blob\",\"sha\":${DeployJson.str(blobSha)}}")
            }
            if (f.rel == ".nojekyll") hasNoJekyll = true
        }
        if (!hasNoJekyll) {
            entries.add("{\"path\":\".nojekyll\",\"mode\":\"100644\",\"type\":\"blob\",\"content\":\"\"}")
        }

        // 3. tree + commit (+ branch)
        onProgress?.invoke("生成文件快照（${files.size} 个文件）…")
        val uploadedCount = entries.size - (if (hasNoJekyll) 1 else 0)
        if (uploadedCount <= 0) return DeployOutcome(false, error = "站点里没有可上传的文件（隐藏文件和密钥文件会被自动跳过）")
        val (treeSha, terr) = client.createTree(owner, repoName, entries.joinToString(","))
        if (treeSha == null) return DeployOutcome(false, error = terr ?: "创建目录树失败")
        val message = commitMessageRaw.trim().ifEmpty { "Deploy ${site.title.ifBlank { site.slug }} from LanPage" }.take(200)
        val (refCode, parentSha, refErr) = client.refSha(owner, repoName, branch)
        val commitSha: String
        if (refCode in 200..299 && parentSha.isNotBlank()) {
            val (sha, cerr) = client.createCommit(owner, repoName, message, treeSha, listOf(parentSha))
            if (sha == null) return DeployOutcome(false, error = cerr ?: "创建提交失败")
            val uerr2 = client.updateRef(owner, repoName, branch, sha)
            if (uerr2 != null) return DeployOutcome(false, error = uerr2)
            commitSha = sha
        } else if (refCode == 404 || refCode == 409 || (refCode in 200..299 && parentSha.isBlank())) {
            val (sha, cerr) = client.createCommit(owner, repoName, message, treeSha, emptyList())
            if (sha == null) return DeployOutcome(false, error = cerr ?: "创建初始提交失败")
            val rerr = client.createRef(owner, repoName, branch, sha)
            if (rerr != null) return DeployOutcome(false, error = rerr)
            commitSha = sha
        } else {
            return DeployOutcome(false, error = "读取仓库分支失败：" + refErr)
        }

        // 4. GitHub Pages
        onProgress?.invoke("开启 GitHub Pages …")
        val (pCode, pUrl, pErr) = client.enablePages(owner, repoName, branch)
        if (pCode !in 200..299) {
            return DeployOutcome(false, error = "代码已上传，但开启 GitHub Pages 失败：" + pErr.ifBlank { "HTTP $pCode" } + "（如使用私有仓库，GitHub Pages 需要付费套餐；可改用公开仓库再部署）")
        }
        var url = pUrl
        if (url.isBlank()) {
            url = "https://$owner.github.io/${repoName.lowercase(Locale.ROOT)}/"
            if (repoName.equals(owner, ignoreCase = true)) url = "https://$owner.github.io/"
        }
        if (!url.endsWith("/")) url += "/"

        val (id, ts) = nowStamp()
        val record = DeployRecord(
            id = id, ts = ts.toLong(), provider = DeployProviders.GITHUB, siteId = site.id, slug = site.slug, title = site.title,
            repo = "$owner/$repoName", url = url, branch = branch, commit = commitSha,
            status = "queued", statusText = "已推送，Pages 构建中（首次通常 1–3 分钟生效）"
        )
        readHistory().filter { it.provider == DeployProviders.GITHUB && it.siteId == site.id && it.repo.equals(record.repo, true) }
            .forEach { deleteRecord(it.id) }
        save(record)
        val note = if (created) "已创建公开仓库" else "已更新仓库"
        val skipNote = if (skippedUnreadable > 0) "，已跳过 $skippedUnreadable 个隐藏或无法读取的文件" else ""
        return DeployOutcome(
            ok = true, url = url, record = record,
            message = "$note $owner/$repoName（分支 $branch，${entries.size} 个文件$skipNote，提交 ${commitSha.take(7)}）。公网链接：$url"
        )
    }

    // ------------------------------------------------------- Cloudflare Pages

    private fun deployCloudflare(
        site: Site,
        content: SiteContent,
        projectNameRaw: String,
        commitMessageRaw: String,
        transport: DeployTransport,
        onProgress: ((String) -> Unit)?
    ): DeployOutcome {
        val props = loadProps(cloudflareFile) ?: return DeployOutcome(false, error = "还没有连接 Cloudflare 账号，请先粘贴 API 令牌连接")
        val token = props.getProperty("token")?.takeIf { it.isNotBlank() } ?: return DeployOutcome(false, error = "Cloudflare 令牌缺失，请断开后重新连接")
        val accountId = props.getProperty("accountId")?.takeIf { it.isNotBlank() } ?: return DeployOutcome(false, error = "缺少 Cloudflare Account ID，请断开后重新连接并填写 Account ID")
        val accountName = props.getProperty("accountName") ?: ""
        val projectName = sanitizeHostName(projectNameRaw.ifBlank { site.slug + "-site" }, 58)
        if (projectName.isEmpty()) return DeployOutcome(false, error = "项目名不合法：Cloudflare Pages 项目名只能包含小写字母、数字和连字符（例如 my-site）")
        val (files, ferr) = readDeployFiles(content)
        if (files == null) return DeployOutcome(false, error = ferr ?: "读取站点文件失败")
        val client = CloudflareClient(DeployEndpoints.cloudflareApi(), token, transport)
        onProgress?.invoke("检查 Cloudflare Pages 项目 $projectName …")
        val (getCode, getBody) = client.getProject(accountId, projectName)
        var created = false
        if (getCode == 404) {
            onProgress?.invoke("创建 Cloudflare Pages 项目 $projectName …")
            val (cCode, cBody) = client.createProject(accountId, projectName)
            if (cCode !in 200..299) {
                return DeployOutcome(false, error = "创建 Cloudflare Pages 项目失败：" + CloudflareClient.cfError(cBody, "HTTP $cCode"))
            }
            created = true
        } else if (getCode in 200..299) {
            val managed = history().any { it.provider == DeployProviders.CLOUDFLARE && it.repo.equals(projectName, true) }
            if (!managed) {
                return DeployOutcome(false, error = "Cloudflare 账号「${accountName.ifBlank { accountId }}」里已存在同名 Pages 项目「$projectName」，且不是由轻页创建的。为避免覆盖你现有的项目，请换一个项目名（例如 ${projectName}-site）。")
            }
        } else {
            return DeployOutcome(false, error = "检查 Cloudflare Pages 项目失败：" + CloudflareClient.cfError(getBody, "HTTP $getCode"))
        }
        onProgress?.invoke("计算文件指纹（${files.size} 个文件）…")
        val hashes = LinkedHashMap<String, String>() // rel -> sha256 hex
        val bytesByHash = LinkedHashMap<String, ByteArray>()
        for ((rel, bytes) in files) {
            val h = sha256Hex(bytes)
            hashes[rel] = h
            if (!bytesByHash.containsKey(h)) bytesByHash[h] = bytes
        }
        val manifest = StringBuilder("{")
        var first = true
        for ((rel, h) in hashes) {
            if (!first) manifest.append(',')
            first = false
            manifest.append(DeployJson.str("/" + rel.trimStart('/'))).append(':').append(DeployJson.str(h))
        }
        manifest.append("}")
        onProgress?.invoke("上传 ${files.size} 个文件到 Cloudflare Pages（${bytesByHash.size} 个唯一文件）…")
        val (dCode, dBody) = client.createDeployment(accountId, projectName, manifest.toString(), bytesByHash.entries.map { Pair(it.key, it.value) })
        if (dCode !in 200..299) {
            return DeployOutcome(false, error = "上传到 Cloudflare Pages 失败：" + CloudflareClient.cfError(dBody, "HTTP $dCode"))
        }
        val depId = DeployJson.field(dBody, "id") ?: ""
        val url = "https://$projectName.pages.dev/"
        val (id, ts) = nowStamp()
        val record = DeployRecord(
            id = id, ts = ts.toLong(), provider = DeployProviders.CLOUDFLARE, siteId = site.id, slug = site.slug, title = site.title,
            repo = projectName, url = url, branch = "production", commit = depId,
            status = "queued", statusText = "已上传，Cloudflare Pages 正在发布（通常几秒到 1 分钟生效）", extra = depId
        )
        readHistory().filter { it.provider == DeployProviders.CLOUDFLARE && it.siteId == site.id && it.repo.equals(projectName, true) }
            .forEach { deleteRecord(it.id) }
        save(record)
        val note = if (created) "已创建 Pages 项目" else "已更新 Pages 项目"
        return DeployOutcome(
            ok = true, url = url, record = record,
            message = "$note $projectName（${files.size} 个文件，部署 ${depId.take(8)}）。公网链接：$url"
        )
    }

    // --------------------------------------------------------------- Netlify

    private fun deployNetlify(
        site: Site,
        content: SiteContent,
        siteNameRaw: String,
        commitMessageRaw: String,
        transport: DeployTransport,
        onProgress: ((String) -> Unit)?
    ): DeployOutcome {
        val props = loadProps(netlifyFile) ?: return DeployOutcome(false, error = "还没有连接 Netlify 账号，请先粘贴访问令牌连接")
        val token = props.getProperty("token")?.takeIf { it.isNotBlank() } ?: return DeployOutcome(false, error = "Netlify 令牌缺失，请断开后重新连接")
        val wantedName = sanitizeHostName(siteNameRaw.ifBlank { site.slug + "-site" }, 63)
        if (wantedName.isEmpty()) return DeployOutcome(false, error = "站点名不合法：Netlify 站点名只能包含小写字母、数字和连字符（例如 my-site）")
        val (files, ferr) = readDeployFiles(content)
        if (files == null) return DeployOutcome(false, error = ferr ?: "读取站点文件失败")
        val client = NetlifyClient(DeployEndpoints.netlifyApi(), token, transport)

        // Reuse the LanPage-created Netlify site for this LanPage site (same name), otherwise create one.
        val prev = history().firstOrNull { it.provider == DeployProviders.NETLIFY && it.siteId == site.id && it.extra.isNotBlank() }
        var netlifySiteId = ""
        var netlifyName = wantedName
        var publicUrl = ""
        var created = false
        var reuse = false
        if (prev != null && prev.repo.equals(wantedName, ignoreCase = true)) {
            val prevSiteId = prev.extra.substringBefore('|')
            val (gCode, gBody) = if (prevSiteId.isBlank()) Pair(0, "") else client.getSite(prevSiteId)
            if (gCode in 200..299) {
                netlifySiteId = prevSiteId
                netlifyName = DeployJson.field(gBody, "name") ?: wantedName
                publicUrl = netlifyUrl(gBody, netlifyName)
                reuse = true
            }
        }
        if (netlifySiteId.isEmpty()) {
            onProgress?.invoke("创建 Netlify 站点 $wantedName …")
            val (cCode, cBody) = client.createSite(wantedName)
            if (cCode == 422 || cCode == 409) {
                return DeployOutcome(false, error = "Netlify 站点名「$wantedName」已被占用，请换一个名称再试（例如 ${wantedName}-2）")
            }
            if (cCode !in 200..299) {
                return DeployOutcome(false, error = "创建 Netlify 站点失败：" + NetlifyClient.netlifyError(cBody, "HTTP $cCode"))
            }
            netlifySiteId = DeployJson.field(cBody, "id") ?: return DeployOutcome(false, error = "Netlify 没有返回站点 id")
            netlifyName = DeployJson.field(cBody, "name") ?: wantedName
            publicUrl = netlifyUrl(cBody, netlifyName)
            created = true
        }

        onProgress?.invoke("计算文件指纹（${files.size} 个文件）…")
        val filesJson = StringBuilder("{")
        val bytesBySha = LinkedHashMap<String, Pair<String, ByteArray>>() // sha1 -> (rel, bytes)
        var first = true
        for ((rel, bytes) in files) {
            val sha = sha1Hex(bytes)
            if (!first) filesJson.append(',')
            first = false
            filesJson.append(DeployJson.str("/" + rel.trimStart('/'))).append(':').append(DeployJson.str(sha))
            if (!bytesBySha.containsKey(sha)) bytesBySha[sha] = Pair(rel, bytes)
        }
        filesJson.append("}")
        onProgress?.invoke("创建 Netlify 部署…")
        val (dCode, dBody) = client.createDeploy(netlifySiteId, filesJson.toString())
        if (dCode !in 200..299) {
            return DeployOutcome(false, error = "创建 Netlify 部署失败：" + NetlifyClient.netlifyError(dBody, "HTTP $dCode"))
        }
        val deployId = DeployJson.field(dBody, "id") ?: return DeployOutcome(false, error = "Netlify 没有返回部署 id")
        val required = parseStringArray(dBody, "required")
        val toUpload = if (required == null) bytesBySha.keys.toList() else required.filter { bytesBySha.containsKey(it) }
        var uploaded = 0
        for ((i, sha) in toUpload.withIndex()) {
            val pair = bytesBySha[sha] ?: continue
            onProgress?.invoke("上传文件 ${i + 1}/${toUpload.size}：${pair.first}")
            val (uCode, uBody) = client.uploadFile(deployId, pair.first, pair.second)
            if (uCode !in 200..299) {
                return DeployOutcome(false, error = "上传文件「${pair.first}」到 Netlify 失败：" + NetlifyClient.netlifyError(uBody, "HTTP $uCode"))
            }
            uploaded++
        }

        val (id, ts) = nowStamp()
        val record = DeployRecord(
            id = id, ts = ts.toLong(), provider = DeployProviders.NETLIFY, siteId = site.id, slug = site.slug, title = site.title,
            repo = netlifyName, url = publicUrl, branch = "production", commit = deployId,
            status = "queued", statusText = "已上传，Netlify 正在发布（通常几秒到 1 分钟生效）", extra = netlifySiteId + "|" + deployId
        )
        readHistory().filter { it.provider == DeployProviders.NETLIFY && it.siteId == site.id && it.repo.equals(netlifyName, true) }
            .forEach { deleteRecord(it.id) }
        save(record)
        val note = if (reuse) "已更新 Netlify 站点" else if (created) "已创建 Netlify 站点" else "已更新 Netlify 站点"
        return DeployOutcome(
            ok = true, url = publicUrl, record = record,
            message = "$note $netlifyName（${files.size} 个文件，上传 $uploaded 个，部署 ${deployId.take(8)}）。公网链接：$publicUrl"
        )
    }

    private fun netlifyUrl(siteJson: String, name: String): String {
        val ssl = DeployJson.field(siteJson, "ssl_url") ?: ""
        val plain = DeployJson.field(siteJson, "url") ?: ""
        var url = when {
            ssl.startsWith("https://") -> ssl
            plain.startsWith("https://") -> plain
            plain.startsWith("http://") -> plain
            else -> "https://$name.netlify.app"
        }
        if (!url.endsWith("/")) url += "/"
        return url
    }

    /** Refreshes the build / deploy state of a deploy record on any provider. */
    fun refreshRecord(id: String, transport: DeployTransport = UrlDeployTransport): DeployOutcome {
        val rec = recordFor(id) ?: return DeployOutcome(false, error = "部署记录不存在")
        return when (rec.provider) {
            DeployProviders.GITHUB -> refreshGitHub(rec, transport)
            DeployProviders.CLOUDFLARE -> refreshCloudflare(rec, transport)
            DeployProviders.NETLIFY -> refreshNetlify(rec, transport)
            else -> DeployOutcome(false, error = "暂不支持刷新该平台的部署状态")
        }
    }

    private fun refreshGitHub(rec: DeployRecord, transport: DeployTransport): DeployOutcome {
        val parts = rec.repo.split('/')
        if (parts.size != 2) return DeployOutcome(false, error = "记录里的仓库名不合法")
        val token = githubToken() ?: return DeployOutcome(false, error = "GitHub 账号未连接，无法刷新状态")
        val client = GitHubClient(githubApiBase, token, transport)
        val (code, status, msg) = client.latestBuild(parts[0], parts[1])
        if (code == 404) {
            val (pCode, url) = client.pagesInfo(parts[0], parts[1])
            val text = if (pCode in 200..299) "Pages 已开启，等待首次构建（链接：$url）" else "尚未开始构建，请稍后再试"
            val updated = rec.copy(status = rec.status, statusText = text, url = if (url.startsWith("http")) url else rec.url)
            save(updated)
            return DeployOutcome(true, url = updated.url, message = text, record = updated)
        }
        if (code !in 200..299) return DeployOutcome(false, error = "刷新状态失败：" + msg.ifBlank { "HTTP $code" })
        val (st, text) = when (status.lowercase(Locale.ROOT)) {
            "built" -> Pair("built", "已上线，公网可访问")
            "building" -> Pair("building", "正在构建，通常 1–3 分钟")
            "queued" -> Pair("queued", "排队中，马上开始构建")
            "errored" -> Pair("errored", "构建失败，请打开 GitHub 仓库检查是否有超大文件或非法文件名")
            else -> Pair(status.ifBlank { rec.status }, "构建状态：" + status.ifBlank { "未知" })
        }
        val updated = rec.copy(status = st, statusText = text)
        save(updated)
        return DeployOutcome(true, url = updated.url, message = text, record = updated)
    }

    private fun refreshCloudflare(rec: DeployRecord, transport: DeployTransport): DeployOutcome {
        val props = loadProps(cloudflareFile) ?: return DeployOutcome(false, error = "Cloudflare 账号未连接，无法刷新状态")
        val token = props.getProperty("token")?.takeIf { it.isNotBlank() } ?: return DeployOutcome(false, error = "Cloudflare 令牌缺失，请重新连接")
        val accountId = props.getProperty("accountId")?.takeIf { it.isNotBlank() } ?: return DeployOutcome(false, error = "缺少 Cloudflare Account ID，请重新连接")
        if (rec.extra.isBlank()) return DeployOutcome(false, error = "这条记录缺少 Cloudflare 部署 ID，无法刷新")
        val client = CloudflareClient(DeployEndpoints.cloudflareApi(), token, transport)
        val (code, body) = client.getDeployment(accountId, rec.repo, rec.extra)
        if (code == 404) return DeployOutcome(false, error = "Cloudflare 上找不到这次部署（可能已过期或被删除）")
        if (code !in 200..299 || !CloudflareClient.cfSuccess(body)) {
            return DeployOutcome(false, error = "刷新 Cloudflare 状态失败：" + CloudflareClient.cfError(body, "HTTP $code"))
        }
        val idx = body.indexOf("\"latest_stage\"")
        val sub = if (idx >= 0) body.substring(idx) else body
        val stageStatus = (DeployJson.field(sub, "status") ?: "").lowercase(Locale.ROOT)
        val stageName = DeployJson.field(sub, "name") ?: ""
        val (st, text) = when (stageStatus) {
            "success", "active", "idle" -> Pair("built", "已上线，公网可访问")
            "failure", "cancelled" -> Pair("errored", "Cloudflare Pages 发布失败，请登录 Cloudflare 控制台查看构建日志")
            else -> Pair("building", "Cloudflare Pages 正在发布" + (if (stageName.isNotBlank()) "（阶段：$stageName）" else "") + "，请稍后再试")
        }
        val updated = rec.copy(status = st, statusText = text)
        save(updated)
        return DeployOutcome(true, url = updated.url, message = text, record = updated)
    }

    private fun refreshNetlify(rec: DeployRecord, transport: DeployTransport): DeployOutcome {
        val props = loadProps(netlifyFile) ?: return DeployOutcome(false, error = "Netlify 账号未连接，无法刷新状态")
        val token = props.getProperty("token")?.takeIf { it.isNotBlank() } ?: return DeployOutcome(false, error = "Netlify 令牌缺失，请重新连接")
        val deployId = rec.extra.substringAfter('|', "")
        if (deployId.isBlank()) return DeployOutcome(false, error = "这条记录缺少 Netlify 部署 ID，无法刷新")
        val client = NetlifyClient(DeployEndpoints.netlifyApi(), token, transport)
        val (code, body) = client.getDeploy(deployId)
        if (code == 404) return DeployOutcome(false, error = "Netlify 上找不到这次部署（可能已过期或被删除）")
        if (code !in 200..299) return DeployOutcome(false, error = "刷新 Netlify 状态失败：" + NetlifyClient.netlifyError(body, "HTTP $code"))
        val state = (DeployJson.field(body, "state") ?: "").lowercase(Locale.ROOT)
        val (st, text) = when (state) {
            "ready" -> Pair("built", "已上线，公网可访问")
            "error" -> Pair("errored", "Netlify 发布失败，请登录 Netlify 控制台查看部署日志")
            "processing", "uploading", "preparing", "enqueued", "pending", "uploaded" -> Pair("building", "Netlify 正在发布，请稍后再试")
            "" -> Pair(rec.status, "尚未返回发布状态，请稍后再试")
            else -> Pair("building", "Netlify 发布状态：$state")
        }
        val updated = rec.copy(status = st, statusText = text)
        save(updated)
        return DeployOutcome(true, url = updated.url, message = text, record = updated)
    }

    // ---------------------------------------------------- snapshot helpers

    /** Common limits check; returns an error message or null when OK. */
    private fun validateSnapshot(files: List<ContentEntry>): String? {
        if (files.isEmpty()) return "站点里没有可上传的文件（隐藏文件和密钥文件会被自动跳过）"
        if (files.size > DeployLimits.MAX_FILES) return "站点文件过多（${files.size} 个），一键部署最多支持 ${DeployLimits.MAX_FILES} 个文件"
        val totalBytes = files.sumOf { it.size }
        if (totalBytes > DeployLimits.MAX_TOTAL_BYTES) {
            return "站点总大小 ${formatBytes(totalBytes)} 超过一键部署上限 ${formatBytes(DeployLimits.MAX_TOTAL_BYTES)}，请删除大视频等文件后再试"
        }
        val tooBig = files.firstOrNull { it.size > DeployLimits.MAX_SINGLE_BYTES }
        if (tooBig != null) {
            return "文件「${tooBig.rel}」大小 ${formatBytes(tooBig.size)} 超过单个文件上限 ${formatBytes(DeployLimits.MAX_SINGLE_BYTES)}"
        }
        return null
    }

    /** Reads deployable files into memory (used by Cloudflare / Netlify; total is capped by limits). */
    private fun readDeployFiles(content: SiteContent): Pair<List<Pair<String, ByteArray>>?, String?> {
        val files = content.listFiles().filter { it.size >= 0 && isDeployable(it.rel) }
        validateSnapshot(files)?.let { return Pair(null, it) }
        val out = ArrayList<Pair<String, ByteArray>>()
        var skipped = 0
        for (f in files) {
            val bytes = try {
                content.open(f.rel, 0)?.use { readLimited(it, (DeployLimits.MAX_SINGLE_BYTES + 1).toInt()) }
            } catch (_: Throwable) {
                null
            }
            if (bytes == null) {
                skipped++
                continue
            }
            if (bytes.size > DeployLimits.MAX_SINGLE_BYTES) {
                return Pair(null, "文件「${f.rel}」超过单个文件上限 ${formatBytes(DeployLimits.MAX_SINGLE_BYTES)}")
            }
            out.add(Pair(f.rel, bytes))
        }
        if (out.isEmpty()) return Pair(null, "站点里没有可上传的文件（隐藏文件和密钥文件会被自动跳过）")
        return Pair(out, null)
    }

    private fun parseStringArray(json: String, key: String): List<String>? {
        val needle = "\"$key\""
        val i = json.indexOf(needle)
        if (i < 0) return null
        val open = json.indexOf('[', i + needle.length)
        if (open < 0) return null
        val close = json.indexOf(']', open)
        if (close < 0) return null
        val sub = json.substring(open + 1, close)
        return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(sub).map { it.groupValues[1] }.toList()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return hex(md.digest(bytes))
    }

    private fun sha1Hex(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        return hex(md.digest(bytes))
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }

    // -------------------------------------------------------------- helpers

    private fun loadProps(f: File?): Properties? {
        if (f == null) return null
        return try {
            if (!f.isFile) null else Properties().also { f.inputStream().use { ins -> it.load(ins) } }
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveProps(f: File, p: Properties) {
        try {
            if (!dir.exists()) dir.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.outputStream().use { p.store(it, "LanPage deploy credentials - keep private") }
            try {
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
            } catch (_: Throwable) {
            }
            if (f.exists()) f.delete()
            if (!tmp.renameTo(f)) {
                f.outputStream().use { p.store(it, "LanPage deploy credentials - keep private") }
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun safeEncode(s: String): String = try {
        URLEncoder.encode(s, "UTF-8")
    } catch (_: Throwable) {
        s.replace('\t', ' ').replace('\n', ' ')
    }

    private fun safeDecode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Throwable) {
        s
    }
}

/** Repository name normalisation (GitHub allows letters, digits, '.', '_', '-'). */
fun sanitizeRepoName(raw: String): String {
    var s = raw.trim().lowercase(Locale.ROOT)
    val sb = StringBuilder()
    for (ch in s) {
        sb.append(if (ch.isLetterOrDigit() && ch.code < 128 || ch == '.' || ch == '_' || ch == '-') ch else '-')
    }
    var t = sb.toString()
    if (t.endsWith(".git")) t = t.removeSuffix(".git")
    t = t.trim('-', '.', '_')
    t = t.replace(Regex("-{2,}"), "-")
    t = t.trim('-', '.', '_')
    if (t.length > 80) t = t.substring(0, 80).trim('-', '.', '_')
    return t
}

/**
 * Hostname-style project/site names used by Cloudflare Pages and Netlify:
 * lowercase letters, digits and hyphens only (no leading/trailing hyphen).
 */
fun sanitizeHostName(raw: String, maxLen: Int): String {
    val lower = raw.trim().lowercase(Locale.ROOT)
    val sb = StringBuilder()
    for (ch in lower) {
        sb.append(if ((ch in 'a'..'z') || (ch in '0'..'9') || ch == '-') ch else '-')
    }
    var t = sb.toString().replace(Regex("-{2,}"), "-").trim('-')
    if (t.length > maxLen) t = t.substring(0, maxLen).trim('-')
    return t
}

/** Files that must never be uploaded to a public site. */
fun isDeployable(rel: String): Boolean {
    val p = rel.replace('\\', '/')
    if (p.isEmpty() || p.startsWith("/") || p.contains("..")) return false
    val lower = p.lowercase(Locale.ROOT)
    val name = lower.substringAfterLast('/')
    val segments = lower.split('/')
    // Skip hidden files/folders (.git, .env, .secret, .DS_Store, .vscode, mac resource forks ...) —
    // only .well-known and the .nojekyll marker are meaningful on a public static site.
    for ((idx, seg) in segments.withIndex()) {
        if (seg.startsWith(".") && seg != ".well-known" && !(idx == segments.lastIndex && seg == ".nojekyll")) return false
        if (seg == "__macosx" || seg == "node_modules") return false
    }
    if (name == ".ds_store" || name == "thumbs.db" || name == "desktop.ini") return false
    // Never publish local secrets that might sit next to a site folder.
    if (name.endsWith(".pem") || name.endsWith(".key") || name.endsWith(".p12") || name.endsWith(".pfx") || name.endsWith(".jks") || name.endsWith(".keystore") ||
        name == "id_rsa" || name == "id_ed25519" || name == "direct.conf" || name == "github.properties") return false
    if (p.startsWith("backups/") || p.contains("/backups/")) return false
    return true
}

/** Strict UTF-8 decode; returns null for binary content (invalid UTF-8 or NUL bytes). */
fun decodeUtf8Strict(bytes: ByteArray): String? {
    for (b in bytes) if (b == 0.toByte()) return null
    return try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
