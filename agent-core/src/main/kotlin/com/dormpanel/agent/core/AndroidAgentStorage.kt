package com.dormpanel.agent.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** Construct and call on an I/O dispatcher. Secrets are protected with an app-specific Keystore key. */
class AndroidAgentCredentials(context: Context) : AgentCredentials {
    private val preferences = context.applicationContext.getSharedPreferences("agent-secret-v2", Context.MODE_PRIVATE)

    fun endpointIds(): Set<String> = preferences.all.keys.toSet()

    private fun key(create: Boolean): SecretKey {
        val alias = "dormpanel-agent-device-v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return generator.generateKey()
    }

    @Synchronized
    override fun read(endpointId: String): AgentCredential? {
        val encrypted = preferences.getString(AgentProtocol.identity(endpointId), null) ?: return null
        val parts = encrypted.split('|', limit = 2)
        require(parts.size == 2)
        val hostId = AgentProtocol.identity(parts[0])
        val content = Base64.decode(parts[1], Base64.NO_WRAP)
        require(content.size in 29..4096)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, content.copyOfRange(0, 12)))
        cipher.updateAAD("$endpointId|$hostId".encodeToByteArray())
        val value = JSONObject(cipher.doFinal(content, 12, content.size - 12).decodeToString())
        val scopes = value.getJSONArray("scopes")
        return AgentCredential(value.getString("clientId"), value.getString("token"),
            List(scopes.length()) { scopes.getString(it) }.toSet(), hostId)
    }

    @Synchronized
    override fun write(endpointId: String, value: AgentCredential?) {
        AgentProtocol.identity(endpointId)
        if (value == null) {
            check(preferences.edit().remove(endpointId).commit())
            return
        }
        check(preferences.contains(endpointId) || preferences.all.size < 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD("$endpointId|${value.hostId}".encodeToByteArray())
        val data = JSONObject().put("clientId", value.clientId).put("token", value.token)
            .put("scopes", JSONArray(value.scopes.toList())).toString()
        val encrypted = cipher.iv + cipher.doFinal(data.encodeToByteArray())
        check(preferences.edit().putString(endpointId, value.hostId + "|" + Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }
}

/** Each cache value contains the projection, acknowledgement state and cursor in one atomic commit. */
class AndroidAgentCache(context: Context) : AgentCache {
    private val directory = File(context.applicationContext.noBackupFilesDir, "agent-snapshot-v2")

    private fun digest(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun owner(endpoint: String) = digest(endpoint)
    private fun legacy(key: String) = File(directory, "${digest(key)}.json")
    private fun path(key: String) = File(directory, "${owner(key.substringBefore('|'))}-${digest(key)}.json")

    fun remove(key: String) {
        Files.deleteIfExists(path(key).toPath())
        Files.deleteIfExists(legacy(key).toPath())
    }

    fun removeEndpoint(endpoint: String) {
        val prefix = owner(endpoint) + "-"
        directory.listFiles().orEmpty().filter { it.name.startsWith(prefix) }.forEach { Files.deleteIfExists(it.toPath()) }
    }

    fun pruneOrphans(endpoints: Set<String>, legacyKeys: Set<String>?) {
        val owners = endpoints.mapTo(hashSetOf(), ::owner)
        val legacyNames = legacyKeys?.mapTo(hashSetOf()) { legacy(it).name }
        directory.listFiles().orEmpty().filter { file ->
            if ('-' in file.name) file.name.substringBefore('-') !in owners && file.extension in setOf("json", "pending")
            else file.extension == "json" && legacyNames != null && file.name !in legacyNames
        }.forEach { Files.deleteIfExists(it.toPath()) }
    }

    override fun read(key: String): String? {
        val file = path(key).takeIf(File::exists) ?: legacy(key)
        if (!file.exists()) return null
        return file.inputStream().buffered().use {
            val bytes = it.readNBytesCompat(MAX_SNAPSHOT + 1)
            require(bytes.size <= MAX_SNAPSHOT)
            bytes.decodeToString()
        }
    }

    override fun write(key: String, snapshot: String) {
        val data = snapshot.encodeToByteArray()
        require(data.size <= MAX_SNAPSHOT)
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val target = path(key)
        val temporary = File.createTempFile(target.nameWithoutExtension, ".pending", directory)
        try {
            FileOutputStream(temporary).use {
                it.write(data)
                it.fd.sync()
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
        Files.deleteIfExists(legacy(key).toPath())
        trim(target)
    }

    @Synchronized
    private fun trim(target: File) {
        val entries = directory.listFiles().orEmpty()
        val orphanCutoff = System.currentTimeMillis() - 86_400_000
        entries.filter { it.extension == "pending" && it.lastModified() < orphanCutoff }.forEach(File::delete)
        val committed = entries.filter { it.extension == "json" }
        if (committed.size <= 32) return
        committed.filter { it != target }.sortedByDescending(File::lastModified).drop(31).forEach(File::delete)
    }

    // InputStream.readNBytes is unavailable on the oldest supported Android runtime.
    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (output.size() < limit) {
            val amount = read(buffer, 0, minOf(buffer.size, limit - output.size()))
            if (amount < 0) break
            output.write(buffer, 0, amount)
        }
        return output.toByteArray()
    }
}

/** Read or write explicit host configuration on an I/O dispatcher. */
class AndroidAgentEndpoints(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("agent-endpoints-v1", Context.MODE_PRIVATE)

    @Synchronized
    fun read(): List<AgentEndpoint> {
        val rows = JSONArray(preferences.getString("hosts", "[]"))
        require(rows.length() <= 8)
        return List(rows.length()) {
            val row = rows.getJSONObject(it)
            AgentEndpoint(row.getString("endpointId"), row.getString("url"), row.getString("sha256"), row.getString("hostId"))
        }
    }

    @Synchronized
    fun write(endpoints: List<AgentEndpoint>) = write(endpoints, metadata())

    fun metadata(): String = preferences.getString("metadata", "{}") ?: "{}"

    @Synchronized
    fun write(endpoints: List<AgentEndpoint>, metadata: String) {
        require(endpoints.size <= 8 && endpoints.distinctBy { it.endpointId }.size == endpoints.size)
        val rows = JSONArray(endpoints.map {
            JSONObject().put("endpointId", it.endpointId).put("url", it.url)
                .put("sha256", it.sha256).put("hostId", it.hostId)
        })
        check(preferences.edit().putString("hosts", rows.toString()).putString("metadata", metadata).commit())
    }
}

/** Stores opaque operation identities in no-backup storage before the first network send. */
class AndroidAgentOperations(context: Context) : AgentOperationJournal {
    private val directory = File(context.applicationContext.noBackupFilesDir, "agent-operations-v1")

    private fun prefix(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun name(binding: String) = prefix(binding.substringBefore('|')) + "-" + prefix(binding)
    private fun files(): Array<File> =
        directory.listFiles() ?: if (!directory.exists()) emptyArray() else error("Cannot enumerate control journal")

    private fun file(binding: String, operation: String) = files().firstOrNull {
        it.name.removePrefix("arch-").startsWith(name(binding) + "-") && it.name.endsWith(operation)
    }
    private fun data(file: File?): JSONObject = if (file == null || Files.size(file.toPath()) == 0L) JSONObject()
        else JSONObject(android.util.AtomicFile(file).readFully().decodeToString())
    private fun write(file: File, data: JSONObject) {
        val atomic = android.util.AtomicFile(file)
        val bytes = data.toString().encodeToByteArray()
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
        check(atomic.readFully().contentEquals(bytes)) { "Control journal write was not committed" }
    }

    @Synchronized
    override fun entries(binding: String): Set<String> {
        val prefix = name(binding) + "-"
        return files().map(File::getName).filter { it.startsWith(prefix) && it.length == prefix.length + 101 }
            .map { it.takeLast(36) }.toSet()
    }

    @Synchronized
    override fun archived(binding: String): Set<String> {
        val prefix = "arch-" + name(binding) + "-"
        return files().map(File::getName).filter { it.startsWith(prefix) && it.length == prefix.length + 101 }
            .map { it.takeLast(36) }.toSet()
    }

    @Synchronized
    override fun reserve(binding: String, operation: String, fingerprint: String, todo: AgentTodoIntent?): String =
        reserve(binding, operation, fingerprint, todo, false)

    @Synchronized
    override fun reserve(binding: String, operation: String, fingerprint: String, todo: AgentTodoIntent?, critical: Boolean): String {
        require(java.util.UUID.fromString(operation).toString() == operation)
        require(fingerprint.matches(Regex("[0-9a-f]{64}")))
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val prefix = name(binding) + "-" + fingerprint + "-"
        files().firstOrNull {
            val name = it.name.removePrefix("arch-")
            name.startsWith(prefix) && name.length == prefix.length + 36
        }?.let { prior ->
            val data = data(prior)
            val previous = data.optJSONObject("todo")?.let(::AgentTodoIntent)
            check(previous == null || todo == null || previous == todo)
            if (previous == null && todo != null && !data.optBoolean("todoAbandoned")) {
                write(prior, data.put("todo", todo.json()).put("host", binding.split('|')[1]))
            }
            return prior.name.takeLast(36)
        }
        val active = files().filter {
            it.name.startsWith(name(binding) + "-") && it.name.length == name(binding).length + 102
        }
        if (active.count { data(it).optBoolean("critical") == critical } >= if (critical) 16 else 48) {
            throw AgentOperationCapacity(critical)
        }
        write(File(directory, prefix + operation), JSONObject().put("todo", todo?.json())
            .put("host", binding.split('|')[1]).put("critical", critical).put("attempted", false))
        return operation
    }

    @Synchronized
    override fun beginSend(binding: String, operation: String): Boolean {
        val entry = checkNotNull(file(binding, operation))
        val value = data(entry)
        if (value.optBoolean("attempted", true)) return false
        write(entry, value.put("attempted", true))
        return true
    }

    @Synchronized
    override fun abandonTodo(binding: String, operation: String) {
        val entry = checkNotNull(file(binding, operation))
        val value = data(entry)
        value.remove("todo")
        write(entry, value.put("todoAbandoned", true))
    }

    @Synchronized
    fun todoProtection(host: String): AgentTodoProtection {
        val targets = mutableSetOf<String>()
        var unknown = false
        for (entry in files()) {
            val name = entry.name.removePrefix("arch-")
            if (name.length != 231 || entry.name.startsWith("done-")) continue
            val value = data(entry)
            if (value.optJSONObject("todo") == null || value.has("host") && value.optString("host") != host) continue
            val target = value.optString("target")
            if (target.isBlank()) unknown = true else targets += target
        }
        return AgentTodoProtection(unknown, targets)
    }

    @Synchronized
    override fun todo(binding: String, operation: String): AgentTodoIntent? =
        data(file(binding, operation)).optJSONObject("todo")?.let(::AgentTodoIntent)

    @Synchronized
    override fun target(binding: String, operation: String): String? =
        data(file(binding, operation)).optString("target").ifBlank { null }

    @Synchronized
    override fun rememberTarget(binding: String, operation: String, task: String) {
        val entry = checkNotNull(file(binding, operation))
        val value = data(entry)
        check(!value.has("target") || value.getString("target") == task)
        write(entry, value.put("target", task))
    }

    @Synchronized
    override fun archive(binding: String, operation: String) {
        val entry = file(binding, operation) ?: return
        if (entry.name.startsWith("arch-")) return
        if (files().count { it.name.startsWith("arch-" + name(binding)) } >= 128) return
        Files.move(entry.toPath(), File(directory, "arch-" + entry.name).toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    @Synchronized
    override fun detachRetry(binding: String, operation: String) {
        val entry = checkNotNull(file(binding, operation))
        check(entry.name.startsWith("arch-"))
        check(data(entry).optJSONObject("todo") == null) { "Todo recovery is still pending" }
        val prefix = "done-" + name(binding) + "-"
        val closed = files().filter { it.name.startsWith(prefix) }.sortedBy(File::lastModified)
        closed.take((closed.size - 127).coerceAtLeast(0)).forEach { Files.deleteIfExists(it.toPath()) }
        Files.move(entry.toPath(), File(directory, "done-" + entry.name.removePrefix("arch-")).toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    @Synchronized
    override fun remove(binding: String, operation: String) {
        require(java.util.UUID.fromString(operation).toString() == operation)
        val prefix = name(binding) + "-"
        files().filter { it.name.removePrefix("arch-").startsWith(prefix) && it.name.endsWith(operation) }
            .forEach { Files.deleteIfExists(it.toPath()) }
    }

    @Synchronized
    fun removeEndpoint(endpoint: String) {
        val prefix = prefix(endpoint) + "-"
        files().filter { it.name.removePrefix("arch-").removePrefix("done-").startsWith(prefix) }
            .forEach { Files.deleteIfExists(it.toPath()) }
    }
}
