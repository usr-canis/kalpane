package dev.kalpane.sync

import dev.kalpane.data.writeAtomic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

class SyncException(message: String) : Exception(message)
private class RefMoved : Exception()

data class RepoInfo(val tokenExpiry: String?)

data class SyncResult(val head: String, val base: Map<String, String>, val pulled: Int, val pushed: Int, val conflicts: Int)

/**
 * Syncs the notes folder with a branch of a private GitHub repository through the Git Data API.
 * Every push is a normal commit on top of the remote head; the branch is never force-updated.
 */
class GitHubSync(
    private val repo: String,
    private val branch: String,
    private val token: String,
    private val api: String = "https://api.github.com/",
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false) // never forward the token elsewhere
        .build()
    private var expiryHeader: String? = null

    init {
        if (!repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) throw SyncException("Use the form owner/repository.")
    }

    private fun call(method: String, path: String, body: JsonElement? = null, allow: Set<Int> = emptySet()): Pair<Int, JsonElement?> {
        val url = api.toHttpUrl().newBuilder().addPathSegments("repos/$repo").apply {
            path.split('/').filter { it.isNotEmpty() }.forEach { addPathSegment(it) }
        }
        val request = Request.Builder()
            .url(url.build())
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .method(method, body?.toString()?.toRequestBody("application/json".toMediaType()))
            .build()
        val response = try { client.newCall(request).execute() } catch (e: IOException) {
            throw SyncException("Could not reach GitHub. Local changes are kept.")
        }
        response.use { r ->
            r.header("github-authentication-token-expiration")?.let { expiryHeader = it }
            val text = r.body?.string().orEmpty()
            if (r.code in allow) return r.code to text.takeIf { it.isNotBlank() }?.let(json::parseToJsonElement)
            if (!r.isSuccessful) throw SyncException(
                when (r.code) {
                    401 -> "GitHub rejected the token. It may have expired; edit the remote in Settings."
                    403 -> if (r.header("x-ratelimit-remaining") == "0") "GitHub rate limit reached. Try again later."
                    else "The token cannot access this repository. It needs Contents: read and write."
                    404 -> "Repository or branch not found. Check the name and that the token can access it."
                    409 -> "The repository is empty. Create it with a README first."
                    else -> "GitHub request failed (${r.code}). Local changes are kept."
                }
            )
            return r.code to text.takeIf { it.isNotBlank() }?.let(json::parseToJsonElement)
        }
    }

    private fun get(path: String) = call("GET", path).second!!.jsonObject
    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    /** Checks the repository is private, writable, and has the branch. */
    fun verify(): RepoInfo {
        val meta = get("")
        if (meta["private"]?.jsonPrimitive?.boolean != true) throw SyncException("Choose a private repository for your notes.")
        if (meta["permissions"]?.jsonObject?.get("push")?.jsonPrimitive?.boolean == false) {
            throw SyncException("The token needs Contents: read and write.")
        }
        head()
        return RepoInfo(expiryHeader)
    }

    val tokenExpiry get() = expiryHeader

    private fun head(): String {
        val (code, body) = call("GET", "git/ref/heads/$branch", allow = setOf(404, 409))
        if (code == 409) throw SyncException("The repository is empty. Create it with a README first.")
        if (code == 404) throw SyncException("Branch “$branch” not found in $repo.")
        return body!!.jsonObject.getValue("object").jsonObject.str("sha")
    }

    private fun remoteTree(commit: String): Pair<String, Map<String, String>> {
        val tree = get("git/commits/$commit").getValue("tree").jsonObject.str("sha")
        val listing = fetchAbsolute(
            api.toHttpUrl().newBuilder().addPathSegments("repos/$repo/git/trees").addPathSegment(tree)
                .addQueryParameter("recursive", "1").build().toString()
        )
        if (listing["truncated"]?.jsonPrimitive?.boolean == true) throw SyncException("The repository is too large to pull.")
        val files = listing.getValue("tree").jsonArray.map { it.jsonObject }
            .filter { it.str("type") == "blob" && SyncPlanner.isNotePath(it.str("path")) }
            .associate { it.str("path") to it.str("sha") }
        return tree to files
    }

    private fun fetchAbsolute(url: String): JsonObject {
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28").build()
        val response = try { client.newCall(request).execute() } catch (e: IOException) {
            throw SyncException("Could not reach GitHub. Local changes are kept.")
        }
        response.use { r ->
            if (!r.isSuccessful) throw SyncException("GitHub request failed (${r.code}). Local changes are kept.")
            return json.parseToJsonElement(r.body!!.string()).jsonObject
        }
    }

    private fun blob(sha: String): ByteArray {
        val b = get("git/blobs/$sha")
        if ((b["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L) > 50L * 1024 * 1024) throw SyncException("A file in the repository is larger than 50 MB.")
        return Base64.getMimeDecoder().decode(b.str("content"))
    }

    private fun createBlob(bytes: ByteArray): String = call("POST", "git/blobs", buildJsonObject {
        put("content", Base64.getEncoder().encodeToString(bytes))
        put("encoding", "base64")
    }).second!!.jsonObject.str("sha")

    enum class Mode { Pull, Push }

    /**
     * Pulls (and with [Mode.Push] also commits and pushes) the paths accepted by [scope].
     * [base] is the file state after the last sync; the returned base covers all paths.
     */
    fun run(
        root: File,
        base: Map<String, String>,
        mode: Mode,
        message: String,
        scope: (String) -> Boolean = { true },
        /** Receives the new base once remote changes are on disk, so that a push failing later cannot turn them into conflicts. */
        onPulled: (Map<String, String>) -> Unit = {},
    ): SyncResult {
        val progress = Progress(base, onPulled)
        repeat(3) {
            try { return attempt(root, progress, mode, message, scope) } catch (_: RefMoved) { /* Someone pushed meanwhile: merge again. */ }
        }
        throw SyncException("The branch kept changing during push. Try again.")
    }

    /** What earlier attempts of the same run already brought down. */
    private class Progress(var base: Map<String, String>, val onPulled: (Map<String, String>) -> Unit) {
        var pulled = 0
        val conflicts = LinkedHashSet<String>()
    }

    /** Pull then push everything. */
    fun sync(root: File, base: Map<String, String>): SyncResult = run(root, base, Mode.Push, "Update notes from Kalpane")

    private fun attempt(root: File, progress: Progress, mode: Mode, message: String, scope: (String) -> Boolean): SyncResult {
        val base = progress.base
        val head = head()
        val (tree, remote) = remoteTree(head)
        val full = SyncPlanner.plan(SyncPlanner.scan(root), remote, base)
        val plan = SyncPlan(
            full.download.filter(scope), full.deleteLocal.filter(scope),
            full.upload.filter(scope), full.deleteRemote.filter(scope), full.conflicts.filter(scope),
        )
        fun file(path: String) = File(root, path)

        // Bring remote changes down first; the local folder is the working copy.
        // Conflicting versions are fetched before anything is written, so a lost connection leaves no half-made copies.
        val conflicting = plan.conflicts.associateWith { blob(remote.getValue(it)) }
        plan.download.forEach { writeAtomic(file(it), blob(remote.getValue(it))) }
        plan.deleteLocal.forEach { file(it).delete() }
        val upload = plan.upload.toMutableSet()
        val copies = LinkedHashSet<String>()
        for ((path, theirs) in conflicting) {
            when {
                path.endsWith("/notebook.json") -> writeAtomic(file(path), mergeOrder(file(path).readBytes(), theirs))
                path.contains("/assets/") -> Unit
                else -> {
                    val copy = SyncPlanner.conflictPath(path) { file(it).exists() || it in remote }
                    writeAtomic(file(copy), theirs)
                    upload += copy
                    copies += copy
                }
            }
            upload += path
        }
        pruneEmptyDirs(root)
        val local = SyncPlanner.scan(root)
        progress.pulled += plan.download.size + plan.deleteLocal.size
        progress.conflicts += copies.map { it.removeSuffix(".md").removeSuffix(".canvas.json") }
        val pulled = progress.pulled
        val conflicts = progress.conflicts.size

        fun newBase(state: Map<String, String>): Map<String, String> {
            val out = base.filterKeys { !scope(it) }.toMutableMap()
            state.filterKeys(scope).forEach { (k, v) -> out[k] = v }
            return out
        }
        progress.base = newBase(remote)
        progress.onPulled(progress.base)
        if (mode == Mode.Pull) {
            // Paths still differing locally stay as changes to push later.
            return SyncResult(head, progress.base, pulled, 0, conflicts)
        }
        if (upload.isEmpty() && plan.deleteRemote.isEmpty()) {
            return SyncResult(head, progress.base, pulled, 0, conflicts)
        }
        val entries = buildJsonArray {
            for (path in upload.sorted()) {
                val sha = local[path] ?: continue
                if (sha !in remote.values) createBlob(file(path).readBytes())
                add(buildJsonObject { put("path", path); put("mode", "100644"); put("type", "blob"); put("sha", sha) })
            }
            for (path in plan.deleteRemote) {
                add(buildJsonObject { put("path", path); put("mode", "100644"); put("type", "blob"); put("sha", JsonNull) })
            }
        }
        val newTree = call("POST", "git/trees", buildJsonObject { put("base_tree", tree); put("tree", entries) }).second!!.jsonObject.str("sha")
        val commit = call("POST", "git/commits", buildJsonObject {
            put("message", message)
            put("tree", newTree)
            put("parents", buildJsonArray { add(JsonPrimitive(head)) })
        }).second!!.jsonObject.str("sha")
        val (code, _) = call("PATCH", "git/refs/heads/$branch", buildJsonObject {
            put("sha", commit); put("force", false)
        }, allow = setOf(409, 422))
        if (code == 409 || code == 422) throw RefMoved()
        val pushedState = remote.filterKeys { !scope(it) } + local.filterKeys(scope)
        // Conflict copies were pushed even when a page's scope does not name them.
        val pushed = newBase(pushedState) + local.filterKeys { it in copies }
        return SyncResult(commit, pushed, pulled, upload.size + plan.deleteRemote.size, conflicts)
    }

    /**
     * Replaces the working copy with the branch's files (like `git checkout`). Only call with
     * no local changes. Returns the new base.
     */
    fun checkout(root: File): Map<String, String> {
        val (_, remote) = remoteTree(head())
        val local = SyncPlanner.scan(root)
        val changed = remote.filter { (path, sha) -> local[path] != sha }
        // Download everything first: losing the connection halfway must leave the current branch intact.
        val staging = File(root, ".checkout").apply { deleteRecursively() }
        try {
            changed.values.toSet().forEach { sha -> writeAtomic(File(staging, sha), blob(sha)) }
            local.keys.filter { it !in remote }.forEach { File(root, it).delete() }
            changed.forEach { (path, sha) -> writeAtomic(File(root, path), File(staging, sha).readBytes()) }
        } finally {
            staging.deleteRecursively()
        }
        pruneEmptyDirs(root)
        return remote
    }

    /** Contents of a file as of the last sync, for discarding local changes. */
    fun blobBytes(sha: String): ByteArray = blob(sha)

    fun branches(): List<String> {
        val (_, body) = call("GET", "git/matching-refs/heads")
        return body!!.jsonArray.map { it.jsonObject.str("ref").removePrefix("refs/heads/") }.sorted()
    }

    /** Creates [name] at the current head of this client's branch. */
    fun createBranch(name: String) {
        if (!name.matches(Regex("[A-Za-z0-9._/-]+")) || name.startsWith("/") || name.endsWith("/") || ".." in name) {
            throw SyncException("Use letters, numbers, dots, dashes and slashes for branch names.")
        }
        val (code, _) = call("POST", "git/refs", buildJsonObject {
            put("ref", "refs/heads/$name"); put("sha", head())
        }, allow = setOf(422))
        if (code == 422) throw SyncException("Branch “$name” already exists.")
    }

    data class Commit(val sha: String, val message: String, val date: String, val url: String)

    /** Commits on this branch touching any of [paths], newest first. */
    fun history(paths: List<String>, limit: Int = 30): List<Commit> = paths.flatMap { path ->
        val url = api.toHttpUrl().newBuilder().addPathSegments("repos/$repo/commits")
            .addQueryParameter("sha", branch).apply { if (path.isNotEmpty()) addQueryParameter("path", path) }
            .addQueryParameter("per_page", limit.toString()).build()
        fetchArray(url.toString()).map { c ->
            val o = c.jsonObject
            val commit = o.getValue("commit").jsonObject
            Commit(
                sha = o.str("sha"),
                message = commit.str("message").lineSequence().first(),
                date = commit.getValue("committer").jsonObject.str("date"),
                url = o.str("html_url"),
            )
        }
    }.distinctBy { it.sha }.sortedByDescending { it.date }.take(limit)

    private fun fetchArray(url: String): JsonArray {
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28").build()
        val response = try { client.newCall(request).execute() } catch (e: IOException) {
            throw SyncException("No connection to GitHub.")
        }
        response.use { r ->
            if (!r.isSuccessful) throw SyncException("Could not load history (${r.code}).")
            return json.parseToJsonElement(r.body!!.string()).jsonArray
        }
    }

    /** Contents of [path] at commit [ref], or null if the file did not exist there. */
    fun fileAt(path: String, ref: String): ByteArray? {
        val url = api.toHttpUrl().newBuilder().addPathSegments("repos/$repo/contents")
            .apply { path.split('/').forEach { addPathSegment(it) } }
            .addQueryParameter("ref", ref).build()
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28").build()
        val response = try { client.newCall(request).execute() } catch (e: IOException) {
            throw SyncException("Could not reach GitHub.")
        }
        response.use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw SyncException("Could not load that version (${r.code}).")
            val o = json.parseToJsonElement(r.body!!.string()).jsonObject
            val content = o["content"]?.jsonPrimitive?.content.orEmpty()
            // Files over 1 MB come without inline content; fetch the blob instead.
            return if (content.isNotBlank()) Base64.getMimeDecoder().decode(content) else blob(o.str("sha"))
        }
    }

    /** Page order from both sides: ours first, then pages only they have. */
    private fun mergeOrder(ours: ByteArray, theirs: ByteArray): ByteArray {
        fun pages(bytes: ByteArray) = runCatching {
            json.parseToJsonElement(bytes.decodeToString()).jsonObject["pages"]?.jsonArray?.map { it.jsonPrimitive.content }
        }.getOrNull().orEmpty()
        fun pinned(bytes: ByteArray) = runCatching {
            json.parseToJsonElement(bytes.decodeToString()).jsonObject["pinned"]?.jsonPrimitive?.boolean
        }.getOrNull() == true
        val a = pages(ours); val b = pages(theirs)
        val merged = a + b.filter { it !in a }
        return buildJsonObject {
            put("pages", JsonArray(merged.map { JsonPrimitive(it) }))
            if (pinned(ours) || pinned(theirs)) put("pinned", true)
        }.toString().toByteArray()
    }

    private fun pruneEmptyDirs(root: File) {
        root.walkBottomUp().filter { it.isDirectory && it != root }.forEach { d ->
            if (d.listFiles().isNullOrEmpty()) d.delete()
        }
    }
}
