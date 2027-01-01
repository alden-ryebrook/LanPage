package com.lanpage.app

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

/** 后台账号角色（2.9.0）。 */
object AccountRoles {
    const val ADMIN = "admin"
    const val USER = "user"

    fun valid(role: String?): Boolean = role == ADMIN || role == USER

    fun label(role: String?): String = if (role == USER) "普通用户（只读）" else "管理员"
}

/** 后台账号的公开信息（不含密码哈希）。 */
data class AdminAccount(
    val user: String,
    val role: String,
    val primary: Boolean,
    val createdAt: Long,
    val lastLogin: Long
)

/**
 * 多账号存储（2.9.0）：后台可添加多个账号，每个账号可为「管理员」或「普通用户」，
 * 并支持自定义主管理员用户名（不再固定 admin）。
 * 主管理员账号与旧版 credentials() 保持同步，旧版单账号升级后数据不丢。
 */
class AccountStore(private val file: File) {
    private class Entry(
        var user: String,
        var role: String,
        var primary: Boolean,
        val created: Long,
        var lastLogin: Long,
        var salt: String,
        var hash: String
    )

    private val lock = Any()
    /** key = 用户名小写；保持插入顺序。 */
    private val entries = LinkedHashMap<String, Entry>()

    init {
        load()
    }

    private fun key(user: String): String = user.trim().lowercase(Locale.ROOT)

    private fun load() {
        if (!file.isFile) return
        try {
            file.forEachLine { lineRaw ->
                val line = lineRaw.trimEnd('\r')
                if (!line.startsWith("A\t")) return@forEachLine
                val p = line.split('\t')
                if (p.size < 8) return@forEachLine
                val user = b64d(p[1]) ?: return@forEachLine
                val role = if (AccountRoles.valid(p[2])) p[2] else AccountRoles.ADMIN
                val primary = p[3] == "1"
                val created = p[4].toLongOrNull() ?: 0L
                val lastLogin = p[5].toLongOrNull() ?: 0L
                val salt = p[6]
                val hash = p[7]
                if (user.isEmpty() || salt.isEmpty() || hash.isEmpty()) return@forEachLine
                entries[key(user)] = Entry(user, role, primary, created, lastLogin, salt, hash)
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveLocked() {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val sb = StringBuilder("LANPAGE_ACCOUNTS_V1\n")
            for (e in entries.values) {
                sb.append("A\t").append(b64e(e.user)).append('\t').append(e.role).append('\t')
                    .append(if (e.primary) "1" else "0").append('\t').append(e.created).append('\t')
                    .append(e.lastLogin).append('\t').append(e.salt).append('\t').append(e.hash).append('\n')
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

    private val rng = SecureRandom()
    private val hex = "0123456789abcdef"

    private fun newSalt(): String {
        val bytes = ByteArray(8)
        rng.nextBytes(bytes)
        val sb = StringBuilder()
        for (b in bytes) sb.append(hex[(b.toInt() shr 4) and 0xF]).append(hex[b.toInt() and 0xF])
        return sb.toString()
    }

    private fun digest(salt: String, pass: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest("lanpage-account|$salt|$pass".toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in bytes) sb.append(hex[(b.toInt() shr 4) and 0xF]).append(hex[b.toInt() and 0xF])
        return sb.toString()
    }

    private fun matches(entry: Entry, pass: String): Boolean {
        val actual = digest(entry.salt, pass)
        return MessageDigest.isEqual(actual.toByteArray(Charsets.UTF_8), entry.hash.toByteArray(Charsets.UTF_8))
    }

    private fun setPassword(entry: Entry, pass: String) {
        entry.salt = newSalt()
        entry.hash = digest(entry.salt, pass)
    }

    fun all(): List<AdminAccount> = synchronized(lock) {
        entries.values
            .sortedWith(compareByDescending<Entry> { it.primary }.thenBy { it.created })
            .map { AdminAccount(it.user, it.role, it.primary, it.created, it.lastLogin) }
    }

    fun find(user: String): AdminAccount? = synchronized(lock) {
        entries[key(user)]?.let { AdminAccount(it.user, it.role, it.primary, it.created, it.lastLogin) }
    }

    /** 非主账号是否占用了该用户名（用于主管理员改名冲突检测）。 */
    fun primaryRenameConflict(newUser: String): Boolean = synchronized(lock) {
        val e = entries[key(newUser)] ?: return false
        !e.primary
    }

    /**
     * 将主管理员账号与 backend.credentials() 同步：用户名/密码以 credentials 为准，
     * 角色固定为管理员。若不存在则按旧版账号自动补建，实现无痛升级。
     */
    fun syncPrimary(user: String, pass: String) {
        val name = user.trim()
        if (name.isEmpty()) return
        synchronized(lock) {
            var primary = entries.values.firstOrNull { it.primary }
            val k = key(name)
            if (primary == null) {
                val existing = entries[k]
                if (existing != null) {
                    existing.primary = true
                    existing.role = AccountRoles.ADMIN
                    primary = existing
                } else {
                    val now = System.currentTimeMillis()
                    primary = Entry(name, AccountRoles.ADMIN, true, now, 0L, newSalt(), "")
                    setPassword(primary, pass)
                    entries[k] = primary
                    saveLocked()
                    return
                }
            }
            val other = entries[k]
            if (other != null && other !== primary) entries.remove(k)
            val oldKey = key(primary.user)
            var changed = false
            if (primary.user != name) {
                primary.user = name
                changed = true
            }
            if (!primary.primary || primary.role != AccountRoles.ADMIN) {
                primary.primary = true
                primary.role = AccountRoles.ADMIN
                changed = true
            }
            if (!matches(primary, pass)) {
                setPassword(primary, pass)
                changed = true
            }
            if (oldKey != k) {
                entries.remove(oldKey)
                entries[k] = primary
                changed = true
            }
            if (changed) saveLocked()
        }
    }

    /** 校验用户名+密码；成功返回账号信息并记录最近登录时间。 */
    fun verify(user: String, pass: String): AdminAccount? {
        val name = user.trim()
        if (name.isEmpty() || pass.isEmpty()) return null
        synchronized(lock) {
            val e = entries[key(name)] ?: return null
            if (!matches(e, pass)) return null
            e.lastLogin = System.currentTimeMillis()
            saveLocked()
            return AdminAccount(e.user, e.role, e.primary, e.created, e.lastLogin)
        }
    }

    /**
     * 新增或修改非主账号。[original] 为空表示新增；否则定位要修改的账号（用户名可改）。
     * [pass] 留空表示不修改密码（仅修改时允许）。
     */
    fun upsert(original: String?, user: String?, pass: String?, role: String?): String? {
        val name = user?.trim().orEmpty()
        adminUserError(name)?.let { return it }
        val r = role?.trim().orEmpty()
        if (!AccountRoles.valid(r)) return "角色只能选择管理员或普通用户"
        val rawPass = pass.orEmpty()
        synchronized(lock) {
            val orig = original?.trim().orEmpty()
            if (orig.isEmpty()) {
                if (entries.containsKey(key(name))) return "账号「$name」已存在，请直接编辑该账号"
                if (rawPass.isEmpty()) return "请填写初始密码（4–32 位可见字符）"
                adminPasswordError(rawPass)?.let { return it }
                entries[key(name)] = Entry(name, r, false, System.currentTimeMillis(), 0L, newSalt(), "").also { setPassword(it, rawPass) }
                saveLocked()
                return null
            }
            val existing = entries[key(orig)] ?: return "账号不存在或已被删除"
            if (existing.primary) return "主管理员账号请在「主管理员账号与密码」中修改"
            val newKey = key(name)
            val clash = entries[newKey]
            if (clash != null && clash !== existing) return "用户名「$name」已被其他账号使用"
            if (rawPass.isNotEmpty()) adminPasswordError(rawPass)?.let { return it }
            if (existing.role == AccountRoles.ADMIN && r != AccountRoles.ADMIN && entries.values.count { it.role == AccountRoles.ADMIN } <= 1) {
                return "至少需要保留一个管理员账号"
            }
            val oldKey = key(existing.user)
            existing.user = name
            existing.role = r
            if (rawPass.isNotEmpty()) setPassword(existing, rawPass)
            if (oldKey != newKey) {
                entries.remove(oldKey)
                entries[newKey] = existing
            }
            saveLocked()
            return null
        }
    }

    fun delete(user: String?): String? {
        val name = user?.trim().orEmpty()
        synchronized(lock) {
            val e = entries[key(name)] ?: return "账号不存在或已被删除"
            if (e.primary) return "主管理员账号不能删除"
            if (e.role == AccountRoles.ADMIN && entries.values.count { it.role == AccountRoles.ADMIN } <= 1) {
                return "至少需要保留一个管理员账号"
            }
            entries.remove(key(name))
            saveLocked()
            return null
        }
    }

    private fun b64e(s: String): String = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
    private fun b64d(s: String): String? = try {
        String(Base64.getDecoder().decode(s), Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }
}