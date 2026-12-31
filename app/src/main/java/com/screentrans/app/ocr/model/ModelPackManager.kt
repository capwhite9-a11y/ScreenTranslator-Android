package com.screentrans.app.ocr.model

import android.content.Context
import com.screentrans.app.model.OcrScript
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

private val digestPattern = Regex("[0-9a-fA-F]{64}")

data class ModelPackEntry(
    val id: String,
    val version: String,
    val fileName: String,
    val sha256: String,
    val sizeBytes: Long,
    val downloadUrl: String,
    val scripts: Set<OcrScript>,
    val modelFormat: String = "ort",
    val minEngineVersion: Int = 1,
    val source: ModelSource = ModelSource.EXTERNAL
) {
    internal fun validate() {
        require(id.isNotBlank() && version.isNotBlank() && scripts.isNotEmpty())
        require(fileName.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*")) && !fileName.endsWith('.'))
        require(sizeBytes > 0 && digestPattern.matches(sha256))
        require(modelFormat.isNotBlank() && minEngineVersion >= 1)
    }

    internal fun json(): JSONObject = JSONObject()
        .put("id", id).put("version", version).put("fileName", fileName)
        .put("sha256", sha256).put("sizeBytes", sizeBytes).put("downloadUrl", downloadUrl)
        .put("scripts", JSONArray(scripts.map { it.name }.sorted()))
        .put("modelFormat", modelFormat)
        .put("minEngineVersion", minEngineVersion)
        .put("source", source.code)

    companion object {
        fun fromJson(obj: JSONObject): ModelPackEntry {
            val names = obj.getJSONArray("scripts")
            val format = obj.optString("modelFormat", "ort").ifBlank { "ort" }
            val minEngine = obj.optInt("minEngineVersion", 1)
            val source = ModelSource.fromCode(obj.optString("source", ModelSource.EXTERNAL.code))
            return ModelPackEntry(
                id = obj.getString("id"),
                version = obj.getString("version"),
                fileName = obj.getString("fileName"),
                sha256 = obj.getString("sha256"),
                sizeBytes = obj.getLong("sizeBytes"),
                downloadUrl = obj.getString("downloadUrl"),
                scripts = (0 until names.length()).map { OcrScript.valueOf(names.getString(it).uppercase()) }.toSet(),
                modelFormat = format,
                minEngineVersion = minEngine,
                source = source
            ).also { it.validate() }
        }
    }
}

data class InstalledPackInfo(
    val entry: ModelPackEntry,
    val file: File,
    val generation: Long,
    val activeLeaseCount: Int
)

data class ModelManifest(val packs: List<ModelPackEntry>) {
    companion object {
        fun parse(json: String): ModelManifest {
            val obj = JSONObject(json)
            val array = obj.optJSONArray("packs") ?: obj.getJSONArray("entries")
            return ModelManifest((0 until array.length()).map { ModelPackEntry.fromJson(array.getJSONObject(it)) })
        }
    }
}

class ModelLease internal constructor(
    val entry: ModelPackEntry,
    val file: File,
    val source: ModelSource = entry.source,
    internal val bundledSpec: BundledPackSpec? = null,
    private val release: () -> Unit
) : Closeable {
    private val closed = AtomicBoolean()
    override fun close() {
        if (closed.compareAndSet(false, true)) release()
    }
}

private fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

/** Blocking installation and maintenance belong on an IO dispatcher. */
class ModelPackManager(
    modelsRootDir: File,
    private val client: OkHttpClient = OkHttpClient(),
    private val bundledRepo: BundledModelRepository? = null
) {
    constructor(context: Context, client: OkHttpClient = OkHttpClient()) :
        this(
            modelsRootDir = File(context.filesDir, "models"),
            client = client,
            bundledRepo = BundledModelRepository.fromContext(
                context.applicationContext ?: context,
                File(context.filesDir, "models")
            )
        )

    companion object {
        const val DEFAULT_MAX_CACHE_BYTES = 160L * 1024 * 1024
        // Share leases across manager instances. Downloads never hold the lease lock.
        private val references = mutableMapOf<File, Int>()
        private val installLock = Any()
        // A reinstalled pack may reuse a path cached by another manager.
        private var publication = 0L
    }

    private val root = modelsRootDir.canonicalFile
    private data class Installed(val dir: File, val entry: ModelPackEntry, val generation: Long) {
        val file = File(dir, entry.fileName)
    }

    private val installed = mutableMapOf<File, Installed>()
    private var observedPublication = -1L

    private fun inventory(): List<Installed> {
        if (observedPublication != publication) {
            installed.clear()
            observedPublication = publication
        }
        val dirs = root.listFiles() ?: return emptyList()
        installed.keys.retainAll(dirs.toSet())
        return dirs.mapNotNull { dir ->
            if (!dir.name.startsWith("pack-") || !dir.isDirectory || Files.isSymbolicLink(dir.toPath())) {
                return@mapNotNull null
            }
            val item = installed[dir] ?: runCatching {
                val obj = JSONObject(File(dir, ".entry").readText())
                Installed(dir, ModelPackEntry.fromJson(obj), obj.getLong("generation"))
            }.getOrNull()?.also { installed[dir] = it } ?: return@mapNotNull null
            item.takeIf { it.file.isFile && it.file.length() == it.entry.sizeBytes }
        }
    }

    internal sealed class SelectedPack {
        // The release channel is independent of the user's local ZIP fingerprint.
        abstract val releaseVersion: String?

        data class External(val item: InstalledPackInfo, override val releaseVersion: String?) : SelectedPack()
        data class Bundled(val spec: BundledPackSpec) : SelectedPack() {
            override val releaseVersion: String get() = spec.version
        }
    }

    private fun Installed.info() = InstalledPackInfo(entry, file, generation, references[file] ?: 0)

    internal fun selectedPackFor(script: OcrScript): SelectedPack? =
        synchronized(references) { findBestForScript(script) }

    private fun BundledPackSpec.toModelPackEntry(): ModelPackEntry = ModelPackEntry(
        id = id,
        version = version,
        fileName = "bundled-$id-$version.ort",
        sha256 = recognizerSha256,
        sizeBytes = sizeBytes,
        downloadUrl = "asset://mangaocr/$recognizerAsset",
        scripts = scripts,
        modelFormat = modelFormat,
        minEngineVersion = minEngineVersion,
        source = ModelSource.BUNDLED
    )

    private fun findBestForScript(script: OcrScript): SelectedPack? {
        val (imports, downloads) = inventory().asSequence()
            .filter { script in it.entry.scripts }
            .filter { ModelVersionPolicy.isCompatible(it.entry.minEngineVersion, it.entry.modelFormat) }
            .filter { !ModelHealthTracker.isQuarantined(it.entry.id, it.entry.version) }
            .partition { it.entry.source == ModelSource.IMPORTED }
        // SAF versions are content hashes. Their lexical order says nothing about user intent.
        val latestImport = imports.maxByOrNull { it.generation }
        val bestDownload = downloads
            .maxWithOrNull(
                Comparator { a, b ->
                    val cmp = ModelVersionPolicy.compareSemVer(a.entry.version, b.entry.version)
                    if (cmp != 0) cmp else a.generation.compareTo(b.generation)
                }
            )
        val bestBundled = bundledRepo?.listBundledPacks()
            ?.asSequence()
            ?.filter { script in it.scripts }
            ?.filter { ModelVersionPolicy.isCompatible(it.minEngineVersion, it.modelFormat) }
            ?.filter { !ModelHealthTracker.isQuarantined(it.id, it.version) }
            ?.maxWithOrNull(Comparator { a, b -> ModelVersionPolicy.compareSemVer(a.version, b.version) })

        val activeDownload = bestDownload?.takeIf {
            bestBundled == null || ModelVersionPolicy.compareSemVer(it.entry.version, bestBundled.version) >= 0
        }
        // An explicit import overrides the APK and previous downloads for its scripts only.
        // A subsequent manual release update can become active without deleting that import.
        return when {
            latestImport != null && (bestDownload == null || latestImport.generation > bestDownload.generation) ->
                SelectedPack.External(latestImport.info(), activeDownload?.entry?.version ?: bestBundled?.version)
            activeDownload != null -> SelectedPack.External(activeDownload.info(), activeDownload.entry.version)
            bestBundled != null -> SelectedPack.Bundled(bestBundled)
            else -> null
        }
    }

    fun isReady(script: OcrScript): Boolean = selectedPackFor(script) != null

    fun hasBundledPack(script: OcrScript): Boolean =
        bundledRepo?.listBundledPacks()?.any {
            script in it.scripts && ModelVersionPolicy.isCompatible(it.minEngineVersion, it.modelFormat)
        } == true

    fun listBundledPacks(): List<BundledPackSpec> = bundledRepo?.listBundledPacks().orEmpty()

    fun listInstalledPacks(): List<InstalledPackInfo> = synchronized(references) {
        inventory().sortedByDescending { it.generation }.map { it.info() }
    }

    fun totalInstalledBytes(): Long = synchronized(references) { inventory().sumOf { it.entry.sizeBytes } }

    fun uninstallPack(packId: String): Boolean = synchronized(installLock) {
        synchronized(references) {
            val matches = inventory().filter { it.entry.id == packId }
            if (matches.isEmpty() || matches.any { it.file in references }) return false
            val ok = matches.all {
                installed.remove(it.dir)
                deletePackTree(it.dir)
            }
            if (ok) {
                publication++
                ModelHealthTracker.clearQuarantine(packId)
            }
            ok
        }
    }

    fun acquire(script: OcrScript): ModelLease? = synchronized(references) {
        when (val selected = findBestForScript(script)) {
            null -> null
            is SelectedPack.External -> {
                val item = selected.item
                val file = item.file
                val latest = installed.values.maxOfOrNull { it.file.lastModified() } ?: 0L
                file.setLastModified(maxOf(System.currentTimeMillis(), latest + 1))
                references[file] = (references[file] ?: 0) + 1
                ModelLease(item.entry, file, item.entry.source, null) {
                    synchronized(references) {
                        val remaining = references.getValue(file) - 1
                        if (remaining == 0) references.remove(file) else references[file] = remaining
                    }
                }
            }
            is SelectedPack.Bundled -> {
                val spec = selected.spec
                val entry = spec.toModelPackEntry()
                val file = File(File(root, "bundled"), "${spec.id}-${spec.version}")
                references[file] = (references[file] ?: 0) + 1
                ModelLease(entry, file, ModelSource.BUNDLED, spec) {
                    synchronized(references) {
                        val remaining = (references[file] ?: 1) - 1
                        if (remaining <= 0) references.remove(file) else references[file] = remaining
                    }
                }
            }
        }
    }

    fun acquireUnpackedBundle(lease: ModelLease): UnpackedModelBundle {
        if (lease.source == ModelSource.BUNDLED) {
            val repo = checkNotNull(bundledRepo) { "Bundled model repository unavailable for ${lease.entry.id}" }
            val spec = lease.bundledSpec
                ?: repo.listBundledPacks().firstOrNull { it.id == lease.entry.id && it.version == lease.entry.version }
                ?: error("Bundled pack spec not found: ${lease.entry.id} v${lease.entry.version}")
            return repo.ensureExtracted(spec)
        }
        return ModelPackBundleExtractor.extract(lease.file)
    }

    fun detectorFingerprintFor(script: OcrScript): String? = synchronized(references) {
        when (val selected = findBestForScript(script)) {
            null -> null
            is SelectedPack.Bundled -> selected.spec.detectorSha256.lowercase()
            is SelectedPack.External -> "ext:${selected.item.entry.sha256.lowercase()}"
        }
    }

    fun restoreBundledForScript(script: OcrScript): Boolean {
        val repo = bundledRepo ?: return false
        val bundledSpec = repo.listBundledPacks()
            .asSequence()
            .filter { script in it.scripts }
            .filter { ModelVersionPolicy.isCompatible(it.minEngineVersion, it.modelFormat) }
            .maxWithOrNull(Comparator { a, b -> ModelVersionPolicy.compareSemVer(a.version, b.version) })
            ?: return false
        return synchronized(installLock) {
            synchronized(references) {
                val matches = inventory().filter { script in it.entry.scripts }
                if (matches.any { it.file in references }) return false
                var removedAny = false
                for (match in matches) {
                    if (!deletePackTree(match.dir)) return false
                    installed.remove(match.dir)
                    ModelHealthTracker.clearQuarantine(match.entry.id)
                    removedAny = true
                }
                if (removedAny) publication++
                ModelHealthTracker.clearQuarantine(bundledSpec.id)
                true
            }
        }
    }

    fun storageStats(): ModelStorageStats =
        bundledRepo?.computeStorageStats() ?: computeModelStorageStats(root)

    fun clearTempCache(): Long = synchronized(installLock) {
        bundledRepo?.clearTempCache() ?: clearModelTempCache(root)
    }

    fun clearBundledExtractedCopies(): Long {
        val repo = bundledRepo ?: return 0L
        val bundledDir = File(root, "bundled").canonicalFile
        val hasActiveBundledLease = synchronized(references) {
            references.keys.any { ref ->
                val path = ref.canonicalFile.path
                path == bundledDir.path || path.startsWith(bundledDir.path + File.separator)
            }
        }
        if (hasActiveBundledLease) return 0L
        return repo.clearExtractedCopies()
    }

    fun trimToSize(maxBytes: Long = DEFAULT_MAX_CACHE_BYTES) = synchronized(references) {
        require(maxBytes >= 0)
        val items = inventory().sortedBy { it.file.lastModified() }
        var total = items.sumOf { it.entry.sizeBytes }
        for (item in items) {
            if (total <= maxBytes) break
            if (item.file in references || !item.file.delete()) continue
            total -= item.entry.sizeBytes
            deletePackTree(item.dir)
            installed.remove(item.dir)
        }
    }

    fun verifyFileSha256(file: File, expectedHex: String): Boolean {
        if (!digestPattern.matches(expectedHex) || !file.isFile) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().hex().equals(expectedHex, ignoreCase = true)
    }

    fun installPack(entry: ModelPackEntry, expectedSha256: String = entry.sha256): Result<File> =
        try {
            Result.success(synchronized(installLock) {
                entry.validate()
                require(ModelVersionPolicy.isCompatible(entry.minEngineVersion, entry.modelFormat)) {
                    "Incompatible model format=${entry.modelFormat} minEngineVersion=${entry.minEngineVersion}"
                }
                require(entry.sha256.equals(expectedSha256, ignoreCase = true))
                // A remote manifest cannot designate itself a user import or an APK asset.
                install(entry.copy(source = ModelSource.EXTERNAL))
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }

    fun importLocalPack(entry: ModelPackEntry, sourceFile: File): Result<File> =
        try {
            Result.success(synchronized(installLock) {
                entry.validate()
                require(ModelVersionPolicy.isCompatible(entry.minEngineVersion, entry.modelFormat)) {
                    "Incompatible model format=${entry.modelFormat} minEngineVersion=${entry.minEngineVersion}"
                }
                require(sourceFile.isFile && sourceFile.length() == entry.sizeBytes) { "Invalid model size" }
                require(verifyFileSha256(sourceFile, entry.sha256)) { "Model SHA-256 mismatch" }
                install(entry, sourceFile)
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun validateImportedZip(entry: ModelPackEntry, file: File) {
        if (entry.source != ModelSource.IMPORTED || !entry.fileName.endsWith(".zip", ignoreCase = true)) return
        try {
            ModelPackBundleExtractor.extract(file)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "模型包结构校验失败（需包含 detector.ort / recognizer.ort / vocab.txt / config.json）：${e.message}", e
            )
        }
    }

    private fun install(entry: ModelPackEntry, sourceFile: File? = null): File {
        val metadata = entry.json()
        val key = MessageDigest.getInstance("SHA-256").digest(metadata.toString().toByteArray()).hex()
        val target = File(root, "pack-$key")
        val finalFile = File(target, entry.fileName)
        if (target.exists()) {
            val existing = synchronized(references) { inventory().firstOrNull { it.dir == target } }
            val verified = existing != null && verifyFileSha256(finalFile, entry.sha256)
            if (verified) validateImportedZip(entry, finalFile)
            synchronized(references) {
                if (verified && finalFile.isFile) {
                    if (entry.source == ModelSource.IMPORTED) {
                        // Re-selecting A after importing B must promote A even if its ZIP is cached.
                        val next = (inventory().maxOfOrNull { it.generation } ?: 0L) + 1
                        val temp = Files.createTempFile(target.toPath(), ".entry-", ".tmp").toFile()
                        try {
                            temp.writeText(metadata.put("generation", next).toString())
                            Files.move(temp.toPath(), File(target, ".entry").toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                            publication++
                        } finally {
                            temp.delete()
                        }
                    }
                    return finalFile
                }
                if (target.exists()) {
                    check(finalFile !in references)
                    check(deletePackTree(target))
                    installed.remove(target)
                }
            }
        }

        // Keep resumable HTTP state separate from short-lived local copies.
        if (sourceFile != null) {
            Files.createDirectories(root.toPath())
            val local = Files.createTempDirectory(root.toPath(), "stage-local-").toFile()
            try {
                val copy = sourceFile.copyTo(File(local, entry.fileName))
                require(copy.length() == entry.sizeBytes && verifyFileSha256(copy, entry.sha256))
                // Reject malformed replacements before publishing. Earlier versions share the same ID.
                validateImportedZip(entry, copy)
                publish(local, target, metadata)
                return finalFile
            } finally {
                if (local.exists()) deletePackTree(local)
            }
        }

        val stage = File(root, "stage-$key")
        check(stage.mkdirs() || stage.isDirectory)
        val part = File(stage, ".part")
        val tag = File(stage, ".etag")
        val stagedFile = File(stage, entry.fileName)
        // Recover if the process stopped between the two renames.
        if (!part.exists() && stagedFile.isFile) {
            Files.move(stagedFile.toPath(), part.toPath(), ATOMIC_MOVE)
        }
        if (part.length() != entry.sizeBytes) download(entry, part, tag)
        check(part.length() == entry.sizeBytes) { "Incomplete model download" }
        if (!verifyFileSha256(part, entry.sha256)) {
            part.delete()
            tag.delete()
            error("Model SHA-256 mismatch")
        }
        tag.delete()
        Files.move(part.toPath(), stagedFile.toPath(), ATOMIC_MOVE)
        publish(stage, target, metadata)
        return finalFile
    }

    private fun publish(stage: File, target: File, metadata: JSONObject) {
        synchronized(references) {
            val generation = (inventory().maxOfOrNull { it.generation } ?: 0L) + 1
            File(stage, ".entry").writeText(metadata.put("generation", generation).toString())
            // Publish metadata and payload together. Previous versions keep their own paths.
            Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE)
            publication++
        }
    }

    private fun download(entry: ModelPackEntry, part: File, tag: File) {
        val etag = tag.takeIf { it.isFile }?.readText()?.takeIf { it.startsWith('"') && it.endsWith('"') }
        val offset = if (etag != null && part.length() in 1L until entry.sizeBytes) part.length() else 0L
        val request = Request.Builder().url(entry.downloadUrl).header("Accept-Encoding", "identity")
        if (offset > 0) {
            request.header("Range", "bytes=$offset-").header("If-Range", requireNotNull(etag))
        }
        client.newCall(request.build()).execute().use { response ->
            val append = response.code == 206
            val received = response.header("ETag")
            if (append) {
                val range = "bytes $offset-${entry.sizeBytes - 1}/${entry.sizeBytes}"
                if (offset == 0L || response.header("Content-Range") != range ||
                    (received != null && received != etag)
                ) {
                    tag.delete()
                    error("Invalid resume response")
                }
            } else {
                if (response.code == 416) tag.delete()
                check(response.code == 200) { "HTTP ${response.code}" }
            }
            val input = checkNotNull(response.body).byteStream()
            FileOutputStream(part, append).use { output ->
                if (!append) {
                    tag.delete()
                    if (received != null) tag.writeText(received)
                }
                var remaining = entry.sizeBytes - if (append) offset else 0L
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(n <= remaining) { "Model exceeds declared size" }
                    output.write(buffer, 0, n)
                    remaining -= n
                }
                output.fd.sync()
            }
        }
    }
}
