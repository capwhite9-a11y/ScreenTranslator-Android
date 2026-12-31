package com.screentrans.app.ocr.model

import android.content.Context
import com.screentrans.app.model.OcrScript
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import org.json.JSONObject

data class BundledPackSpec(
    val id: String,
    val version: String,
    val family: String,
    val modelFormat: String,
    val minEngineVersion: Int,
    val scripts: Set<OcrScript>,
    val detectorAsset: String,
    val detectorSha256: String,
    val detectorSizeBytes: Long,
    val recognizerAsset: String,
    val recognizerSha256: String,
    val recognizerSizeBytes: Long,
    val vocabAsset: String,
    val vocabSha256: String,
    val vocabSizeBytes: Long,
    val configAsset: String,
    val configSha256: String,
    val configSizeBytes: Long,
    val sizeBytes: Long,
    val uniqueSizeBytes: Long
)

fun interface BundledAssetSource {
    fun open(relativePath: String): InputStream?
}

class AndroidBundledAssetSource(
    context: Context,
    private val rootPrefix: String = "mangaocr"
) : BundledAssetSource {
    private val assets = (context.applicationContext ?: context).assets

    override fun open(relativePath: String): InputStream? {
        val clean = relativePath.trim().trimStart('/')
        if (clean.isEmpty() || clean.contains('\\') ||
            clean.split('/').any { it == ".." || it == "." || it.isEmpty() }
        ) {
            return null
        }
        val prefix = rootPrefix.trim().trim('/')
        val fullPath = if (prefix.isEmpty()) clean else "$prefix/$clean"
        val manager = assets ?: return null
        return try {
            manager.open(fullPath)
        } catch (_: IOException) {
            null
        }
    }
}

private val bundledSha256Regex = Regex("[0-9a-fA-F]{64}")
private val safeBundledNameRegex = Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*")

class BundledModelRepository(
    private val modelsRootDir: File,
    private val assetSource: BundledAssetSource
) {
    companion object {
        const val MANIFEST_ASSET = "bundled-manifest.json"

        fun fromContext(context: Context, modelsRootDir: File): BundledModelRepository =
            BundledModelRepository(modelsRootDir, AndroidBundledAssetSource(context))
    }

    private val root = modelsRootDir.canonicalFile
    private val bundledRoot = File(root, "bundled")
    private val commonDir = File(bundledRoot, "common")
    private val rwLock = ReentrantReadWriteLock()
    private val extractionLocks = ConcurrentHashMap<String, Any>()

    private val parsedPacks: List<BundledPackSpec> by lazy { loadManifest() }

    private fun lockFor(key: String): Any = extractionLocks.computeIfAbsent(key) { Any() }

    private fun loadManifest(): List<BundledPackSpec> {
        val stream = assetSource.open(MANIFEST_ASSET) ?: return emptyList()
        return runCatching {
            val jsonText = stream.use { it.bufferedReader(Charsets.UTF_8).readText() }
            val obj = JSONObject(jsonText)
            val array = obj.optJSONArray("packs") ?: return@runCatching emptyList()
            val result = mutableListOf<BundledPackSpec>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                runCatching { parsePackSpec(item) }.getOrNull()?.let { result.add(it) }
            }
            result.toList()
        }.getOrDefault(emptyList())
    }

    private fun parsePackSpec(obj: JSONObject): BundledPackSpec {
        val scriptArray = obj.getJSONArray("scripts")
        val scripts = (0 until scriptArray.length()).mapNotNull { idx ->
            val raw = scriptArray.optString(idx, "").trim()
            OcrScript.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        }.toSet()
        val spec = BundledPackSpec(
            id = obj.getString("id").trim(),
            version = obj.getString("version").trim(),
            family = obj.optString("family", "").trim(),
            modelFormat = obj.optString("modelFormat", "ort").trim().ifBlank { "ort" },
            minEngineVersion = obj.optInt("minEngineVersion", 1),
            scripts = scripts,
            detectorAsset = obj.getString("detectorAsset").trim(),
            detectorSha256 = obj.getString("detectorSha256").trim(),
            detectorSizeBytes = obj.getLong("detectorSizeBytes"),
            recognizerAsset = obj.getString("recognizerAsset").trim(),
            recognizerSha256 = obj.getString("recognizerSha256").trim(),
            recognizerSizeBytes = obj.getLong("recognizerSizeBytes"),
            vocabAsset = obj.getString("vocabAsset").trim(),
            vocabSha256 = obj.getString("vocabSha256").trim(),
            vocabSizeBytes = obj.getLong("vocabSizeBytes"),
            configAsset = obj.getString("configAsset").trim(),
            configSha256 = obj.getString("configSha256").trim(),
            configSizeBytes = obj.getLong("configSizeBytes"),
            sizeBytes = obj.getLong("sizeBytes"),
            uniqueSizeBytes = obj.optLong(
                "uniqueSizeBytes",
                obj.getLong("recognizerSizeBytes") + obj.getLong("vocabSizeBytes") + obj.getLong("configSizeBytes")
            )
        )
        validateSpec(spec)
        return spec
    }

    private fun validateSpec(spec: BundledPackSpec) {
        require(safeBundledNameRegex.matches(spec.id) && !spec.id.endsWith('.')) { "Invalid bundled pack id" }
        require(safeBundledNameRegex.matches(spec.version) && !spec.version.endsWith('.')) { "Invalid bundled pack version" }
        require(spec.scripts.isNotEmpty()) { "Bundled pack has no valid scripts" }
        require(spec.minEngineVersion >= 1 && spec.modelFormat.isNotBlank()) { "Invalid engine version or format" }
        validateAssetRef(spec.detectorAsset, spec.detectorSha256, spec.detectorSizeBytes)
        validateAssetRef(spec.recognizerAsset, spec.recognizerSha256, spec.recognizerSizeBytes)
        validateAssetRef(spec.vocabAsset, spec.vocabSha256, spec.vocabSizeBytes)
        validateAssetRef(spec.configAsset, spec.configSha256, spec.configSizeBytes)
        require(spec.sizeBytes > 0L && spec.uniqueSizeBytes > 0L) { "Invalid bundled pack sizes" }
    }

    private fun validateAssetRef(asset: String, sha256: String, sizeBytes: Long) {
        require(asset.isNotBlank() && !asset.startsWith('/') && !asset.contains('\\') &&
            asset.split('/').none { it == ".." || it == "." || it.isEmpty() }) {
            "Invalid asset path: $asset"
        }
        require(bundledSha256Regex.matches(sha256)) { "Invalid SHA-256 for $asset" }
        require(sizeBytes > 0L) { "Invalid size for $asset" }
    }

    fun listBundledPacks(): List<BundledPackSpec> = parsedPacks

    fun findBundledPack(script: OcrScript): BundledPackSpec? = parsedPacks
        .filter { script in it.scripts }
        .maxWithOrNull(Comparator { a, b -> ModelVersionPolicy.compareSemVer(a.version, b.version) })

    private fun detectorFileFor(spec: BundledPackSpec): File {
        val sha8 = spec.detectorSha256.lowercase().take(8)
        return File(commonDir, "detector-$sha8.ort")
    }

    private fun detectorReadyFileFor(spec: BundledPackSpec): File {
        val sha8 = spec.detectorSha256.lowercase().take(8)
        return File(commonDir, "detector-$sha8.ort.ready")
    }

    private fun packDirFor(spec: BundledPackSpec): File =
        File(bundledRoot, "${spec.id}-${spec.version}")

    private fun isDetectorReady(spec: BundledPackSpec): Boolean {
        val file = detectorFileFor(spec)
        val ready = detectorReadyFileFor(spec)
        return isRegularNonLink(file) &&
            file.length() == spec.detectorSizeBytes &&
            isRegularNonLink(ready)
    }

    private fun isPackDirReady(packDir: File, spec: BundledPackSpec): Boolean {
        if (!packDir.isDirectory || Files.isSymbolicLink(packDir.toPath())) return false
        val ready = File(packDir, ".ready")
        val recognizer = File(packDir, "recognizer.ort")
        val vocab = File(packDir, "vocab.txt")
        val config = File(packDir, "config.json")
        return isRegularNonLink(ready) &&
            isRegularNonLink(recognizer) && recognizer.length() == spec.recognizerSizeBytes &&
            isRegularNonLink(vocab) && vocab.length() == spec.vocabSizeBytes &&
            isRegularNonLink(config) && config.length() == spec.configSizeBytes
    }

    private fun isRegularNonLink(file: File): Boolean =
        file.isFile && !Files.isSymbolicLink(file.toPath())

    fun isBundledExtracted(spec: BundledPackSpec): Boolean = rwLock.read {
        validateSpec(spec)
        isDetectorReady(spec) && isPackDirReady(packDirFor(spec), spec)
    }

    fun ensureExtracted(spec: BundledPackSpec): UnpackedModelBundle = rwLock.read {
        validateSpec(spec)
        val detectorFile = ensureDetectorExtracted(spec)
        val packDir = ensurePackDirExtracted(spec)
        UnpackedModelBundle(
            detectorModel = detectorFile,
            recognizerModel = File(packDir, "recognizer.ort"),
            vocabFile = File(packDir, "vocab.txt"),
            configFile = File(packDir, "config.json")
        )
    }

    private fun ensureDetectorExtracted(spec: BundledPackSpec): File {
        val detectorFile = detectorFileFor(spec)
        val readyFile = detectorReadyFileFor(spec)
        val lockKey = "detector:${spec.detectorSha256.lowercase()}"
        synchronized(lockFor(lockKey)) {
            if (isDetectorReady(spec)) return detectorFile
            Files.createDirectories(commonDir.toPath())
            require(!Files.isSymbolicLink(commonDir.toPath())) { "Refusing symlinked common dir" }
            val sha8 = spec.detectorSha256.lowercase().take(8)
            val tempFile = File(commonDir, ".tmp-detector-$sha8-${System.nanoTime()}.ort")
            try {
                streamVerifyAndWrite(
                    assetPath = spec.detectorAsset,
                    expectedSha256 = spec.detectorSha256,
                    expectedSizeBytes = spec.detectorSizeBytes,
                    destination = tempFile
                )
                if (readyFile.exists()) readyFile.delete()
                moveAtomicFile(tempFile, detectorFile)
                readyFile.writeText(spec.detectorSha256.lowercase())
                return detectorFile
            } finally {
                if (tempFile.exists()) tempFile.delete()
            }
        }
    }

    private fun ensurePackDirExtracted(spec: BundledPackSpec): File {
        val packDir = packDirFor(spec)
        val lockKey = "pack:${spec.id}:${spec.version}"
        synchronized(lockFor(lockKey)) {
            if (isPackDirReady(packDir, spec)) return packDir
            Files.createDirectories(bundledRoot.toPath())
            require(!Files.isSymbolicLink(bundledRoot.toPath())) { "Refusing symlinked bundled dir" }
            val tempDir = File(bundledRoot, ".tmp-${spec.id}-${spec.version}-${System.nanoTime()}")
            check(tempDir.mkdirs()) { "Failed to create temp extraction dir: ${tempDir.name}" }
            try {
                streamVerifyAndWrite(
                    assetPath = spec.recognizerAsset,
                    expectedSha256 = spec.recognizerSha256,
                    expectedSizeBytes = spec.recognizerSizeBytes,
                    destination = File(tempDir, "recognizer.ort")
                )
                streamVerifyAndWrite(
                    assetPath = spec.vocabAsset,
                    expectedSha256 = spec.vocabSha256,
                    expectedSizeBytes = spec.vocabSizeBytes,
                    destination = File(tempDir, "vocab.txt")
                )
                streamVerifyAndWrite(
                    assetPath = spec.configAsset,
                    expectedSha256 = spec.configSha256,
                    expectedSizeBytes = spec.configSizeBytes,
                    destination = File(tempDir, "config.json")
                )
                File(tempDir, ".ready").writeText("${spec.id}:${spec.version}:${spec.recognizerSha256.lowercase()}")
                moveAtomicDir(tempDir, packDir)
                return packDir
            } finally {
                if (tempDir.exists()) deletePackTree(tempDir)
            }
        }
    }

    private fun streamVerifyAndWrite(
        assetPath: String,
        expectedSha256: String,
        expectedSizeBytes: Long,
        destination: File
    ) {
        val input = assetSource.open(assetPath)
            ?: throw IllegalStateException("Missing bundled asset: $assetPath")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        input.use { stream ->
            FileOutputStream(destination).use { out ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > expectedSizeBytes) {
                        throw IllegalStateException(
                            "Bundled asset exceeds declared size: $assetPath (expected=$expectedSizeBytes)"
                        )
                    }
                    digest.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                }
                out.fd.sync()
            }
        }
        if (total != expectedSizeBytes) {
            throw IllegalStateException(
                "Bundled asset size mismatch: $assetPath (expected=$expectedSizeBytes, actual=$total)"
            )
        }
        val actualHex = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        if (!actualHex.equals(expectedSha256, ignoreCase = true)) {
            throw IllegalStateException(
                "Bundled asset SHA-256 mismatch: $assetPath (expected=$expectedSha256, actual=$actualHex)"
            )
        }
    }

    private fun moveAtomicFile(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            if (target.exists()) check(deletePackTree(target))
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun moveAtomicDir(source: File, target: File) {
        if (target.exists()) {
            check(deletePackTree(target)) { "Failed to remove stale bundled dir: ${target.name}" }
        }
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath())
        }
    }

    fun clearExtractedCopies(): Long = rwLock.write {
        if (!bundledRoot.exists() || Files.isSymbolicLink(bundledRoot.toPath())) return@write 0L
        val bytes = dirRegularBytes(bundledRoot)
        if (deletePackTree(bundledRoot)) bytes else 0L
    }

    fun computeStorageStats(): ModelStorageStats = rwLock.read {
        computeModelStorageStats(root)
    }

    fun clearTempCache(): Long = rwLock.write {
        clearModelTempCache(root)
    }
}

internal fun dirRegularBytes(file: File): Long {
    if (!file.exists() || Files.isSymbolicLink(file.toPath())) return 0L
    if (file.isFile) return file.length()
    if (!file.isDirectory) return 0L
    val children = file.listFiles() ?: return 0L
    var sum = 0L
    for (child in children) {
        sum += dirRegularBytes(child)
    }
    return sum
}

internal fun computeModelStorageStats(root: File): ModelStorageStats {
    val canonical = root.canonicalFile
    val entries = canonical.listFiles() ?: return ModelStorageStats(0L, 0L, 0L)
    var bundledBytes = 0L
    var externalBytes = 0L
    var tempBytes = 0L

    for (entry in entries) {
        if (Files.isSymbolicLink(entry.toPath())) continue
        val name = entry.name
        when {
            name == "bundled" && entry.isDirectory -> {
                for (child in entry.listFiles().orEmpty()) {
                    if (Files.isSymbolicLink(child.toPath())) continue
                    if (child.name.startsWith(".tmp") || child.name.endsWith(".tmp")) {
                        tempBytes += dirRegularBytes(child)
                    } else if (child.name == "common" && child.isDirectory) {
                        for (c in child.listFiles().orEmpty()) {
                            if (Files.isSymbolicLink(c.toPath())) continue
                            if (c.name.startsWith(".tmp") || c.name.endsWith(".tmp")) {
                                tempBytes += dirRegularBytes(c)
                            } else {
                                bundledBytes += dirRegularBytes(c)
                            }
                        }
                    } else {
                        bundledBytes += dirRegularBytes(child)
                    }
                }
            }
            name.startsWith("pack-") && entry.isDirectory -> {
                for (child in entry.listFiles().orEmpty()) {
                    if (Files.isSymbolicLink(child.toPath())) continue
                    if (child.name == "unpacked-tmp" || child.name.startsWith(".tmp") || child.name.endsWith(".tmp")) {
                        tempBytes += dirRegularBytes(child)
                    } else {
                        externalBytes += dirRegularBytes(child)
                    }
                }
            }
            name.startsWith("stage-") || name.startsWith("tmp") || name.startsWith(".tmp") || name.endsWith(".tmp") -> {
                tempBytes += dirRegularBytes(entry)
            }
        }
    }
    return ModelStorageStats(
        bundledExtractedBytes = bundledBytes,
        externalInstalledBytes = externalBytes,
        tempCacheBytes = tempBytes
    )
}

internal fun clearModelTempCache(root: File): Long {
    val canonical = root.canonicalFile
    val entries = canonical.listFiles() ?: return 0L
    var freed = 0L

    fun removeCounting(target: File) {
        if (!target.exists() || Files.isSymbolicLink(target.toPath())) return
        val bytes = dirRegularBytes(target)
        if (deletePackTree(target)) {
            freed += bytes
        }
    }

    for (entry in entries) {
        if (Files.isSymbolicLink(entry.toPath())) continue
        val name = entry.name
        when {
            name.startsWith("stage-") || name.startsWith("tmp") || name.startsWith(".tmp") || name.endsWith(".tmp") -> {
                removeCounting(entry)
            }
            name == "bundled" && entry.isDirectory -> {
                for (child in entry.listFiles().orEmpty()) {
                    if (Files.isSymbolicLink(child.toPath())) continue
                    if (child.name.startsWith(".tmp") || child.name.endsWith(".tmp")) {
                        removeCounting(child)
                    } else if (child.name == "common" && child.isDirectory) {
                        for (c in child.listFiles().orEmpty()) {
                            if (Files.isSymbolicLink(c.toPath())) continue
                            if (c.name.startsWith(".tmp") || c.name.endsWith(".tmp")) {
                                removeCounting(c)
                            }
                        }
                    }
                }
            }
            name.startsWith("pack-") && entry.isDirectory -> {
                for (child in entry.listFiles().orEmpty()) {
                    if (Files.isSymbolicLink(child.toPath())) continue
                    if (child.name == "unpacked-tmp" || child.name.startsWith(".tmp") || child.name.endsWith(".tmp")) {
                        removeCounting(child)
                    }
                }
            }
        }
    }
    return freed
}
