package com.lanpage.app

import java.io.File
import java.util.Base64

data class DirectDoc(val name: String, val uri: String)

/**
 * A site whose files stay exactly where they are on the phone: either a whole
 * folder tree granted through the Storage Access Framework (kind = "tree") or
 * a set of individually picked documents (kind = "docs"). Nothing is copied
 * into the app's private storage.
 */
data class DirectSource(
    val siteId: String,
    val kind: String,
    val treeUri: String = "",
    val docs: List<DirectDoc> = emptyList()
)

class DirectSourceStore(private val file: File) {
    private val lock = Any()
    private val map = LinkedHashMap<String, DirectSource>()

    init {
        load()
    }

    private fun load() {
        if (!file.isFile) return
        try {
            var headerOk = false
            val trees = HashMap<String, String>()
            val docs = HashMap<String, ArrayList<DirectDoc>>()
            file.forEachLine { raw ->
                val line = raw.trimEnd('\r')
                if (!headerOk) {
                    headerOk = true
                    return@forEachLine
                }
                if (line.isBlank()) return@forEachLine
                val p = line.split('\t')
                when (p.getOrNull(0)) {
                    "T" -> if (p.size >= 3) {
                        val siteId = p[1]
                        val uri = dsB64d(p[2]) ?: return@forEachLine
                        if (siteId.isNotEmpty() && uri.isNotEmpty()) trees[siteId] = uri
                    }
                    "D" -> if (p.size >= 4) {
                        val siteId = p[1]
                        val name = dsB64d(p[2]) ?: return@forEachLine
                        val uri = dsB64d(p[3]) ?: return@forEachLine
                        if (siteId.isNotEmpty() && uri.isNotEmpty()) docs.getOrPut(siteId) { ArrayList() }.add(DirectDoc(name, uri))
                    }
                }
            }
            for ((siteId, uri) in trees) map[siteId] = DirectSource(siteId, "tree", treeUri = uri)
            for ((siteId, list) in docs) map[siteId] = DirectSource(siteId, "docs", docs = list)
        } catch (_: Throwable) {
        }
    }

    private fun saveLocked() {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val sb = StringBuilder("LANPAGE_DIRECT_V1\n")
            for (src in map.values) {
                if (src.kind == "tree" && src.treeUri.isNotEmpty()) {
                    sb.append("T\t").append(src.siteId).append('\t').append(dsB64e(src.treeUri)).append('\n')
                } else {
                    for (doc in src.docs) {
                        sb.append("D\t").append(src.siteId).append('\t').append(dsB64e(doc.name)).append('\t')
                            .append(dsB64e(doc.uri)).append('\n')
                    }
                }
            }
            val tmp = File(parent, file.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun get(siteId: String): DirectSource? = synchronized(lock) { map[siteId] }

    fun set(source: DirectSource) {
        synchronized(lock) {
            map[source.siteId] = source
            saveLocked()
        }
    }

    fun delete(siteId: String) {
        synchronized(lock) {
            if (map.remove(siteId) != null) saveLocked()
        }
    }

    fun allIds(): Set<String> = synchronized(lock) { HashSet(map.keys) }
}

object DirectSites {
    /** Creates a Site record for an in-place SAF source; no folder is created in sitesDir. */
    fun create(existing: List<Site>, rawName: String?, now: Long = System.currentTimeMillis()): Site {
        val name = Sites.cleanTitle(rawName) ?: "我的站点"
        val taken = existing.map { it.slug }.toSet()
        val slug = Sites.slugFromName(name, taken)
        val id = Sites.newId(existing.map { it.id }.toSet())
        return Site(id, slug, name, null, now)
    }
}

private fun dsB64e(text: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

private fun dsB64d(text: String): String? = try {
    String(Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
} catch (_: Throwable) {
    null
}