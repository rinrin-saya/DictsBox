package box.dicts.app.data

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal object AppTemporaryFiles {
    private val inputName = Regex("[A-Za-z0-9-]+\\.(bin|tmp)")
    private val outputName = Regex("dict-out-[A-Za-z0-9-]+\\.(txt|zip)|dict-export-[A-Za-z0-9-]+\\.tmp")

    private val durableOutputName = Regex("[A-Za-z0-9-]+-[0-9]+(?:-v[0-9]+-[A-Za-z0-9-]+)?\\.bin(?:\\.new|\\.bak)?")
    private val editTemporaryName = Regex("[A-Za-z0-9-]+-[0-9]+-edit-[A-Za-z0-9-]+\\.tmp|dict-patch-[A-Za-z0-9-]+\\.tmp")
    private val detailName = Regex("dict-details-[A-Za-z0-9-]+\\.(jsonl|idx)")
    private val zipTemporaryName = Regex("dict-zip-(entry|patch)-[A-Za-z0-9-]+\\.tmp")
    private val migrationTemporaryName = Regex("[A-Za-z0-9-]+\\.(bin|jsonl|idx)\\.migrate-[A-Za-z0-9-]+\\.tmp")

    private fun root(directory: File): Path? {
        val path = directory.toPath().toAbsolutePath().normalize()
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        require(!Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
        return path.toRealPath()
    }

    private fun remove(root: Path, candidate: Path): Boolean {
        val path = candidate.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(path)) return false
        val parent = path.parent ?: return false
        if (runCatching { parent.toRealPath() }.getOrNull() != root) return false
        val owned = root.resolve(path.fileName.toString()).normalize()
        if (owned.parent != root || Files.isSymbolicLink(owned)) return false
        if (Files.notExists(owned, LinkOption.NOFOLLOW_LINKS)) return true
        if (!Files.isRegularFile(owned, LinkOption.NOFOLLOW_LINKS)) return false
        Files.deleteIfExists(owned)
        return Files.notExists(owned, LinkOption.NOFOLLOW_LINKS)
    }

    fun removeInput(directory: File, file: File): Boolean = runCatching {
        val root = root(directory) ?: return@runCatching true
        val path = file.toPath().toAbsolutePath().normalize()
        inputName.matches(path.fileName.toString()) && remove(root, path)
    }.getOrDefault(false)

    /** Startup only: no live import may still own an input file. */
    fun pruneInputs(directory: File, keepIds: Set<String>): Boolean = runCatching {
        val root = root(directory) ?: return@runCatching true
        var complete = true
        Files.newDirectoryStream(root).use { entries ->
            for (entry in entries) {
                val name = entry.fileName.toString()
                if (!inputName.matches(name) || (name.endsWith(".bin") && name.removeSuffix(".bin") in keepIds)) continue
                if (!remove(root, entry)) complete = false
            }
        }
        complete
    }.getOrDefault(false)

    /** Called only after complete session recovery, before any import or worker starts. */
    fun pruneSessionArtifacts(directory: File, keepNames: Set<String>, details: Boolean): Boolean = runCatching {
        val root = root(directory) ?: return@runCatching true
        var complete = true
        Files.newDirectoryStream(root).use { entries ->
            for (entry in entries) {
                val name = entry.fileName.toString()
                val owned = migrationTemporaryName.matches(name) || if (details) detailName.matches(name)
                    else durableOutputName.matches(name) || editTemporaryName.matches(name) || zipTemporaryName.matches(name)
                val base = name.removeSuffix(".new").removeSuffix(".bak")
                if (!owned || name in keepNames || base in keepNames) continue
                if (!remove(root, entry)) complete = false
            }
        }
        complete
    }.getOrDefault(false)

    /** Cold-process startup only: no live worker may still own a dict-out file. */
    fun pruneProcessingOutputs(directory: File): Boolean = runCatching {
        val root = root(directory) ?: return@runCatching true
        var complete = true
        Files.newDirectoryStream(root).use { entries ->
            for (entry in entries) {
                if (!outputName.matches(entry.fileName.toString())) continue
                if (!remove(root, entry)) complete = false
            }
        }
        complete
    }.getOrDefault(false)
}
