package com.meteorcam.session.storage

import com.meteorcam.session.analysis.measurementFromFrames
import com.meteorcam.session.model.BenchmarkReport
import com.meteorcam.session.model.FrameLog
import com.meteorcam.session.model.FrameMeasurement
import com.meteorcam.session.model.DarkRecord
import com.meteorcam.session.model.DeviceCapabilityReport
import com.meteorcam.session.model.SessionLayout
import com.meteorcam.session.model.StackRecord
import com.meteorcam.session.model.SessionManifest
import com.meteorcam.session.model.SessionStatus
import com.meteorcam.session.model.SessionSummary
import com.meteorcam.session.model.PhoneThroughput
import com.meteorcam.session.model.UserSettings
import com.meteorcam.session.analysis.sessionDirectoryName
import com.meteorcam.session.stack.writeFloatSamples
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.stream.Stream
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Android rejects [java.nio.file.Files.getFileStore] with [SecurityException].
 * [java.io.File.usableSpace] is the supported reading on that platform.
 */
internal fun queryUsableBytes(root: Path, nioUsableSpace: (Path) -> Long = ::nioUsableSpace): Long {
    return try {
        nioUsableSpace(root)
    } catch (_: SecurityException) {
        root.toFile().usableSpace
    } catch (_: UnsupportedOperationException) {
        root.toFile().usableSpace
    }
}

private fun nioUsableSpace(root: Path): Long = Files.getFileStore(root).usableSpace

/** Android 10 and 11 do not have Files.readString. */
private fun readUtf8(path: Path): String =
    Files.newBufferedReader(path, StandardCharsets.UTF_8).use { it.readText() }

/** Android 10 through 13 do not have Path.of. */
private fun pathOf(text: String): Path = Paths.get(text)

/** Android 10 through 13 do not have Stream.toList. */
private fun <T> Stream<T>.asList(): List<T> = iterator().asSequence().toList()

/** Android 10 through 13 do not have LocalDate.ofInstant. */
private fun localDate(now: Instant, zone: ZoneId): LocalDate = now.atZone(zone).toLocalDate()

class MeteorStore(val root: Path) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val sessionsDir: Path = root.resolve("Sessions")
    val reportsDir: Path = root.resolve("reports")
    val darksDir: Path = root.resolve("DarkLibrary")

    fun prepare() {
        Files.createDirectories(sessionsDir)
        Files.createDirectories(reportsDir)
        Files.createDirectories(darksDir)
    }

    fun usableBytes(): Long = try {
        Files.createDirectories(root)
        queryUsableBytes(root)
    } catch (_: Exception) {
        -1L
    }

    fun readSettings(): UserSettings {
        val path = root.resolve("settings.json")
        if (!Files.isRegularFile(path)) return UserSettings()
        return try {
            json.decodeFromString(UserSettings.serializer(), readUtf8(path))
        } catch (_: Exception) {
            UserSettings()
        }
    }

    fun writeSettings(settings: UserSettings) {
        prepare()
        writeTextAtomic(root.resolve("settings.json"), json.encodeToString(UserSettings.serializer(), settings))
    }

    fun readQuickPresets(): List<com.meteorcam.session.analysis.QuickPreset>? {
        val path = root.resolve("presets.json")
        if (!Files.isRegularFile(path)) return null
        return try {
            json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(com.meteorcam.session.analysis.QuickPreset.serializer()),
                readUtf8(path),
            ).takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    fun writeQuickPresets(presets: List<com.meteorcam.session.analysis.QuickPreset>) {
        prepare()
        writeTextAtomic(
            root.resolve("presets.json"),
            json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(com.meteorcam.session.analysis.QuickPreset.serializer()),
                presets,
            ),
        )
    }

    fun writeCapability(report: DeviceCapabilityReport, text: String) {
        prepare()
        writeTextAtomic(reportsDir.resolve("capability.json"), json.encodeToString(DeviceCapabilityReport.serializer(), report))
        writeTextAtomic(reportsDir.resolve("capability.txt"), text)
    }

    fun readCapabilityText(): String? = readIfExists(reportsDir.resolve("capability.txt"))

    fun readCapability(): DeviceCapabilityReport? {
        val path = reportsDir.resolve("capability.json")
        if (!Files.isRegularFile(path)) return null
        return try {
            json.decodeFromString(DeviceCapabilityReport.serializer(), readUtf8(path))
        } catch (_: Exception) {
            null
        }
    }

    fun readStackRecord(sessionDir: Path): StackRecord? {
        val path = sessionDir.resolve(SessionLayout.MASTER_DIR).resolve("stack.json")
        if (!Files.isRegularFile(path)) return null
        return try {
            json.decodeFromString(StackRecord.serializer(), readUtf8(path))
        } catch (_: Exception) {
            null
        }
    }

    fun readFrameMeasurement(): FrameMeasurement? {
        val path = reportsDir.resolve(SessionLayout.FRAME_MEASUREMENT)
        if (!Files.isRegularFile(path)) return null
        return try {
            json.decodeFromString(FrameMeasurement.serializer(), readUtf8(path))
        } catch (_: Exception) {
            null
        }
    }

    fun readPhoneThroughput(): PhoneThroughput? {
        val path = reportsDir.resolve(SessionLayout.PHONE_THROUGHPUT)
        if (!Files.isRegularFile(path)) return null
        return try {
            json.decodeFromString(PhoneThroughput.serializer(), readUtf8(path))
        } catch (_: Exception) {
            null
        }
    }

    fun writePhoneThroughput(throughput: PhoneThroughput) {
        prepare()
        writeTextAtomic(
            reportsDir.resolve(SessionLayout.PHONE_THROUGHPUT),
            json.encodeToString(PhoneThroughput.serializer(), throughput),
        )
    }

    fun writeFrameMeasurement(measurement: FrameMeasurement) {
        prepare()
        writeTextAtomic(
            reportsDir.resolve(SessionLayout.FRAME_MEASUREMENT),
            json.encodeToString(FrameMeasurement.serializer(), measurement),
        )
    }

    /** Uses the newest session that saved a DNG when no measurement file exists yet. */
    fun measurementFromSavedSessions(): FrameMeasurement? {
        val sessions = listSessions()
        for (session in sessions) {
            val path = pathOf(session.directoryPath).resolve(SessionLayout.FRAMES_JSON)
            if (!Files.isRegularFile(path)) continue
            val log = try {
                json.decodeFromString(FrameLog.serializer(), readUtf8(path))
            } catch (_: Exception) {
                continue
            }
            val measured = measurementFromFrames(log.frames, intervalNs = null, writeNs = null) ?: continue
            return measured
        }
        return null
    }

    fun allocateSession(now: Instant, zone: ZoneId, label: String = "Session"): Path {
        prepare()
        val date = localDate(now, zone)
        val existing = if (Files.isDirectory(sessionsDir)) {
            Files.list(sessionsDir).use { stream -> stream.map { it.name }.asList().toSet() }
        } else {
            emptySet()
        }
        val name = sessionDirectoryName(date, existing, label)
        val dir = sessionsDir.resolve(name)
        Files.createDirectories(dir.resolve(SessionLayout.RAW_DIR))
        Files.createDirectories(dir.resolve(SessionLayout.METADATA_DIR))
        Files.createDirectories(dir.resolve(SessionLayout.MASTER_DIR))
        Files.createDirectories(dir.resolve(SessionLayout.TIMELAPSE_DIR))
        Files.createDirectories(dir.resolve(SessionLayout.CANDIDATES_DIR))
        return dir
    }

    fun allocateDark(now: java.time.Instant, zone: java.time.ZoneId): Path {
        prepare()
        val date = localDate(now, zone)
        val existing = if (Files.isDirectory(darksDir)) {
            Files.list(darksDir).use { stream -> stream.map { it.fileName.toString() }.asList().toSet() }
        } else {
            emptySet()
        }
        val prefix = "Dark_%04d_%02d_%02d_".format(date.year, date.monthValue, date.dayOfMonth)
        val next = existing.mapNotNull { name ->
            if (!name.startsWith(prefix)) null else name.removePrefix(prefix).toIntOrNull()
        }.maxOrNull() ?: 0
        val dir = darksDir.resolve(prefix + "%03d".format(next + 1))
        Files.createDirectories(dir)
        return dir
    }

    fun writeDarkRecord(dir: Path, record: DarkRecord) {
        writeTextAtomic(dir.resolve("dark.json"), json.encodeToString(DarkRecord.serializer(), record))
    }

    fun writeStackRecord(sessionDir: Path, record: StackRecord) {
        val dir = sessionDir.resolve(SessionLayout.MASTER_DIR)
        Files.createDirectories(dir)
        writeTextAtomic(dir.resolve("stack.json"), json.encodeToString(StackRecord.serializer(), record))
    }

    fun listDarks(): List<DarkRecord> {
        if (!Files.isDirectory(darksDir)) return emptyList()
        return Files.list(darksDir).use { stream -> stream.filter { Files.isDirectory(it) }.asList() }
            .mapNotNull { dir ->
                val path = dir.resolve("dark.json")
                if (!Files.isRegularFile(path)) return@mapNotNull null
                try {
                    json.decodeFromString(DarkRecord.serializer(), readUtf8(path))
                } catch (_: Exception) {
                    null
                }
            }
            .sortedByDescending { it.createdAtEpochMs }
    }

    fun writeFloatFile(path: Path, samples: FloatArray) {
        writeAtomically(path) { output -> writeFloatSamples(output, samples) }
    }

    fun writeGalleryLocation(sessionDir: Path, location: String) {
        val dir = sessionDir.resolve(SessionLayout.MASTER_DIR)
        Files.createDirectories(dir)
        writeTextAtomic(dir.resolve("gallery.txt"), location)
    }

    fun readGalleryLocation(sessionDir: Path): String? = readIfExists(sessionDir.resolve(SessionLayout.MASTER_DIR).resolve("gallery.txt"))

    fun readFloatFile(path: Path, expected: Int): FloatArray? {
        if (!Files.isRegularFile(path) || expected <= 0) return null
        return try {
            Files.newInputStream(path).use { input ->
                val samples = FloatArray(expected)
                val chunk = ByteArray(16 * 1024)
                val buffer = java.nio.ByteBuffer.wrap(chunk).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                var index = 0
                while (index < expected) {
                    val want = minOf(chunk.size, (expected - index) * 4)
                    var got = 0
                    while (got < want) {
                        val n = input.read(chunk, got, want - got)
                        if (n < 0) return null
                        got += n
                    }
                    buffer.clear()
                    buffer.limit(want)
                    val floats = want / 4
                    buffer.asFloatBuffer().get(samples, index, floats)
                    index += floats
                }
                samples
            }
        } catch (_: Exception) {
            null
        }
    }

    fun writeManifest(sessionDir: Path, manifest: SessionManifest) {
        writeTextAtomic(
            sessionDir.resolve(SessionLayout.SESSION_JSON),
            json.encodeToString(SessionManifest.serializer(), manifest),
        )
    }

    fun writeFrames(sessionDir: Path, log: FrameLog) {
        writeTextAtomic(
            sessionDir.resolve(SessionLayout.FRAMES_JSON),
            json.encodeToString(FrameLog.serializer(), log),
        )
    }

    fun writeBenchmark(sessionDir: Path, report: BenchmarkReport, text: String) {
        writeTextAtomic(
            sessionDir.resolve(SessionLayout.BENCHMARK_JSON),
            json.encodeToString(BenchmarkReport.serializer(), report),
        )
        writeTextAtomic(sessionDir.resolve(SessionLayout.BENCHMARK_TXT), text)
    }

    fun readBenchmarkText(sessionDir: Path): String? =
        readIfExists(sessionDir.resolve(SessionLayout.BENCHMARK_TXT))

    fun writeAtomically(target: Path, write: (OutputStream) -> Unit) {
        Files.createDirectories(target.parent)
        val tmp = target.resolveSibling(target.fileName.toString() + ".tmp")
        try {
            java.io.FileOutputStream(tmp.toFile()).use { out ->
                write(out)
                out.flush()
                try {
                    out.fd.sync()
                } catch (_: IOException) {
                    // A filesystem that cannot sync still receives the rename below.
                }
            }
            moveReplacing(tmp, target)
        } catch (error: Throwable) {
            Files.deleteIfExists(tmp)
            throw error
        }
    }

    fun deleteSession(name: String): Boolean {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name == "." || name == "..") return false
        val dir = sessionsDir.resolve(name).normalize()
        val root = sessionsDir.normalize()
        if (!dir.startsWith(root) || dir == root || !Files.isDirectory(dir)) return false
        return dir.toFile().deleteRecursively()
    }

    fun deleteDark(id: String): Boolean {
        if (id.isEmpty() || id.contains('/') || id.contains('\\') || id == "." || id == "..") return false
        val dir = darksDir.resolve(id).normalize()
        val root = darksDir.normalize()
        if (!dir.startsWith(root) || dir == root || !Files.isDirectory(dir)) return false
        return dir.toFile().deleteRecursively()
    }

    fun listSessions(): List<SessionSummary> {
        if (!Files.isDirectory(sessionsDir)) return emptyList()
        return Files.list(sessionsDir).use { stream ->
            stream.filter { Files.isDirectory(it) }.asList()
        }.mapNotNull { dir -> summaryOrNull(dir) }
            .sortedByDescending { it.manifest.startedAtEpochMs }
    }

    fun latestBenchmarkText(): String? =
        listSessions().firstOrNull { it.hasBenchmark }?.let { readBenchmarkText(pathOf(it.directoryPath)) }

    data class RecoveryResult(
        val interruptedIds: List<String>,
        val removedTemporaryFiles: List<String>,
        val unreadable: List<String>,
    )

    fun recoverInterrupted(nowEpochMs: Long): RecoveryResult {
        if (!Files.isDirectory(sessionsDir)) {
            return RecoveryResult(emptyList(), emptyList(), emptyList())
        }
        val interrupted = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val unreadable = mutableListOf<String>()
        Files.list(sessionsDir).use { stream -> stream.filter { Files.isDirectory(it) }.asList() }
            .forEach { dir ->
                val manifest = readManifest(dir)
                if (manifest == null) {
                    if (Files.isRegularFile(dir.resolve(SessionLayout.SESSION_JSON))) {
                        unreadable += dir.name
                    }
                    return@forEach
                }
                val temps = deleteTemporaryFiles(dir)
                removed += temps
                val notes = manifest.notes.toMutableList()
                temps.forEach { notes += "Removed incomplete temporary file $it." }
                val wasRunning = manifest.status == SessionStatus.RUNNING
                if (wasRunning) {
                    notes += "Marked interrupted on next launch. RAW files were kept."
                    interrupted += manifest.id
                }
                if (wasRunning || temps.isNotEmpty()) {
                    writeManifest(
                        dir,
                        manifest.copy(
                            status = if (wasRunning) SessionStatus.INTERRUPTED else manifest.status,
                            endedAtEpochMs = manifest.endedAtEpochMs ?: nowEpochMs,
                            notes = notes,
                        ),
                    )
                }
            }
        return RecoveryResult(interrupted, removed, unreadable)
    }

    private fun summaryOrNull(dir: Path): SessionSummary? {
        val manifest = readManifest(dir) ?: return null
        val rawDir = dir.resolve(SessionLayout.RAW_DIR)
        val rawCount = if (Files.isDirectory(rawDir)) {
            rawDir.listDirectoryEntries("*.dng").size
        } else {
            0
        }
        return SessionSummary(
            manifest = manifest,
            rawFileCount = rawCount,
            hasBenchmark = Files.isRegularFile(dir.resolve(SessionLayout.BENCHMARK_TXT)),
            directoryPath = dir.toAbsolutePath().toString(),
        )
    }

    fun readManifest(dir: Path): SessionManifest? {
        val path = dir.resolve(SessionLayout.SESSION_JSON)
        if (!Files.isRegularFile(path)) return null
        return try {
            json.decodeFromString(SessionManifest.serializer(), readUtf8(path))
        } catch (_: Exception) {
            null
        }
    }

    private fun deleteTemporaryFiles(dir: Path): List<String> {
        if (!Files.isDirectory(dir)) return emptyList()
        val removed = mutableListOf<String>()
        Files.walk(dir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.name.endsWith(".tmp") }.asList()
        }.forEach { tmp ->
            val relative = dir.relativize(tmp).toString()
            Files.deleteIfExists(tmp)
            removed += relative
        }
        return removed
    }

    private fun readIfExists(path: Path): String? =
        if (Files.isRegularFile(path)) readUtf8(path) else null

    private fun writeTextAtomic(target: Path, text: String) {
        writeAtomically(target) { out -> out.write(text.toByteArray(Charsets.UTF_8)) }
    }

    private fun moveReplacing(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        } catch (first: IOException) {
            if (!Files.exists(from)) throw first
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
