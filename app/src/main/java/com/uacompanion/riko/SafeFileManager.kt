package com.uacompanion.riko

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.Locale

data class ManagedFileMatch(
    val name: String,
    val sizeBytes: Long,
    val locationLabel: String,
    val docFile: DocumentFile? = null,
    val javaFile: File? = null
)

/**
 * Storage Access Framework (DocumentFile), MediaStore, and app-workspace file manager
 * supporting search, listing, rename, move, and strictly user-confirmed deletion.
 */
class SafeFileManager(
    private val context: Context,
    private val prefs: Prefs
) {
    fun listFiles(directoryHint: String = ""): AgentActionResult {
        val hint = directoryHint.trim()
        val matches = collectAccessibleFiles(query = "", directoryHint = hint, maxResults = 35)
        if (matches.isEmpty()) {
            return AgentActionResult(
                success = true,
                orbNodeKey = "NOTES",
                badgeText = "0 files",
                toolResponse = "No accessible files found${if (hint.isNotBlank()) " in '$hint'" else ""}. " +
                    "Tip: User can link any phone folder via Profile & Memory -> Select Memory Folder (SAF)."
            )
        }
        val lines = matches.mapIndexed { idx, m ->
            "${idx + 1}. ${m.name} (${formatSize(m.sizeBytes)}) [${m.locationLabel}]"
        }.joinToString("\n")
        return AgentActionResult(
            success = true,
            orbNodeKey = "NOTES",
            badgeText = "${matches.size} files",
            toolResponse = "Accessible files (${matches.size}):\n$lines"
        )
    }

    fun searchFiles(query: String, directoryHint: String = ""): AgentActionResult {
        val q = query.trim()
        if (q.isBlank()) return listFiles(directoryHint)
        val matches = collectAccessibleFiles(query = q, directoryHint = directoryHint, maxResults = 25)
        if (matches.isEmpty()) {
            return AgentActionResult(
                success = false,
                orbNodeKey = "NOTES",
                badgeText = "File not found",
                toolResponse = "No user-accessible file matched '$q'."
            )
        }
        val lines = matches.mapIndexed { idx, m ->
            "${idx + 1}. ${m.name} (${formatSize(m.sizeBytes)}) [${m.locationLabel}]"
        }.joinToString("\n")
        return AgentActionResult(
            success = true,
            orbNodeKey = "NOTES",
            badgeText = "Found ${matches.size} file(s)",
            toolResponse = "Matching files for '$q':\n$lines"
        )
    }

    fun renameFile(targetName: String, newName: String): AgentActionResult {
        val cleanTarget = targetName.trim()
        val cleanNew = sanitizeFilenamePreserveExt(newName.trim())
        if (cleanTarget.isBlank() || cleanNew.isBlank()) {
            return AgentActionResult(false, "NOTES", "Invalid name", "Both target_name and new_name are required.")
        }
        val match = findSingleWritableMatch(cleanTarget)
            ?: return AgentActionResult(
                false,
                "NOTES",
                "Cannot rename",
                "No writable file named '$cleanTarget' found in linked SAF folder or Yue notes storage. Ask the user to select that folder in Profile -> Select Memory Folder for SAF write access."
            )

        if (match.docFile != null) {
            val ok = try {
                match.docFile.renameTo(cleanNew)
            } catch (_: Exception) {
                false
            }
            return if (ok) {
                AgentActionResult(
                    true,
                    "NOTES",
                    "Renamed file",
                    "VERIFIED_RENAMED: Renamed '${match.name}' -> '$cleanNew' in ${match.locationLabel}."
                )
            } else {
                AgentActionResult(
                    false,
                    "NOTES",
                    "Rename rejected",
                    "Android SAF rejected renaming '${match.name}' to '$cleanNew'."
                )
            }
        }

        val src = match.javaFile ?: return AgentActionResult(false, "NOTES", "Rename failed", "File handle missing.")
        val dest = File(src.parentFile, cleanNew)
        val renamed = src.renameTo(dest)
        val verified = renamed && dest.exists() && !src.exists()
        return if (verified) {
            AgentActionResult(
                true,
                "NOTES",
                "Renamed $cleanNew",
                "VERIFIED_RENAMED: Renamed '${match.name}' -> '${dest.name}' in ${match.locationLabel}."
            )
        } else {
            AgentActionResult(false, "NOTES", "Rename failed", "Failed renaming '${match.name}' to '$cleanNew'.")
        }
    }

    fun moveFile(targetName: String, destinationFolder: String): AgentActionResult {
        val cleanTarget = targetName.trim()
        val cleanDest = destinationFolder.trim().replace(Regex("""[^A-Za-z0-9 _.-]"""), "_")
        if (cleanTarget.isBlank() || cleanDest.isBlank()) {
            return AgentActionResult(false, "NOTES", "Missing args", "Provide target_name and destination_folder.")
        }
        val match = findSingleWritableMatch(cleanTarget)
            ?: return AgentActionResult(
                false,
                "NOTES",
                "Move unavailable",
                "Could not locate writable file '$cleanTarget' in linked SAF folder or Yue workspace."
            )

        if (match.docFile != null) {
            return moveDocumentFile(match, cleanDest)
        }

        val src = match.javaFile ?: return AgentActionResult(false, "NOTES", "Move failed", "File handle missing.")
        val baseDir = File(context.filesDir, "yue_notes")
        val targetDir = File(baseDir, cleanDest).apply { mkdirs() }
        val dest = File(targetDir, src.name)
        return try {
            src.copyTo(dest, overwrite = false)
            if (dest.exists() && dest.length() == src.length() && src.delete()) {
                AgentActionResult(
                    true,
                    "NOTES",
                    "Moved ${src.name}",
                    "VERIFIED_MOVED: Moved '${src.name}' to subfolder '$cleanDest'."
                )
            } else {
                AgentActionResult(false, "NOTES", "Move incomplete", "Could not verify move of '${src.name}' cleanly.")
            }
        } catch (e: Exception) {
            AgentActionResult(false, "NOTES", "Move failed", "Move failed: ${e.message}")
        }
    }

    fun deleteFileConfirmed(
        targetName: String,
        confirmSensitiveAction: ((summary: String) -> Boolean)?
    ): AgentActionResult {
        val cleanTarget = targetName.trim()
        if (cleanTarget.isBlank()) {
            return AgentActionResult(false, "NOTES", "Missing file", "Specify which file name to delete.")
        }
        val match = findSingleWritableMatch(cleanTarget)
            ?: return AgentActionResult(
                false,
                "NOTES",
                "File not found",
                "No deletable file matching '$cleanTarget' was found in linked SAF folder or Yue storage. Android scoped storage protects other folders unless authorized via SAF."
            )

        if (confirmSensitiveAction == null) {
            return AgentActionResult(
                false,
                "NOTES",
                "Needs confirmation",
                "NEEDS_CONFIRMATION: Deleting '${match.name}' (${formatSize(match.sizeBytes)}, ${match.locationLabel}) requires explicit on-screen confirmation."
            )
        }

        val approved = confirmSensitiveAction.invoke(
            "Delete file permanently?\n\nFile: ${match.name}\nSize: ${formatSize(match.sizeBytes)}\nLocation: ${match.locationLabel}"
        )
        if (!approved) {
            return AgentActionResult(
                false,
                "NOTES",
                "Delete cancelled",
                "User declined deleting '${match.name}'. File was NOT deleted."
            )
        }

        if (match.docFile != null) {
            val deleted = try {
                match.docFile.delete()
            } catch (_: Exception) {
                false
            }
            val stillExists = try {
                match.docFile.exists()
            } catch (_: Exception) {
                false
            }
            return if (deleted && !stillExists) {
                AgentActionResult(
                    true,
                    "NOTES",
                    "Deleted ${match.name}",
                    "VERIFIED_DELETED: Deleted '${match.name}' from ${match.locationLabel} after user confirmation."
                )
            } else {
                AgentActionResult(
                    false,
                    "NOTES",
                    "Delete failed",
                    "Android did not allow deleting '${match.name}'."
                )
            }
        }

        val f = match.javaFile ?: return AgentActionResult(false, "NOTES", "Delete failed", "File handle missing.")
        val ok = f.delete() && !f.exists()
        return if (ok) {
            AgentActionResult(
                true,
                "NOTES",
                "Deleted ${match.name}",
                "VERIFIED_DELETED: Deleted '${match.name}' (${match.locationLabel}) after user confirmation."
            )
        } else {
            AgentActionResult(false, "NOTES", "Delete failed", "OS denied deletion of '${match.name}'.")
        }
    }

    private fun moveDocumentFile(match: ManagedFileMatch, cleanDest: String): AgentActionResult {
        val srcDoc = match.docFile ?: return AgentActionResult(false, "NOTES", "Move failed", "Missing document.")
        val treeUri = prefs.localMemoryFolderUri
        if (treeUri.isBlank()) return AgentActionResult(false, "NOTES", "No SAF tree", "Select a folder first.")
        return try {
            val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
                ?: return AgentActionResult(false, "NOTES", "Move failed", "Unable to access SAF root.")
            val destDir = root.findFile(cleanDest)?.takeIf { it.isDirectory }
                ?: root.createDirectory(cleanDest)
                ?: return AgentActionResult(false, "NOTES", "Dir failed", "Could not create folder '$cleanDest'.")
            val mime = srcDoc.type ?: "application/octet-stream"
            val destDoc = destDir.createFile(mime, match.name)
                ?: return AgentActionResult(false, "NOTES", "Move failed", "Could not create '${match.name}' in '$cleanDest'.")

            context.contentResolver.openInputStream(srcDoc.uri)?.use { input ->
                context.contentResolver.openOutputStream(destDoc.uri, "wt")?.use { output ->
                    input.copyTo(output)
                }
            }
            if (destDoc.exists() && srcDoc.delete()) {
                AgentActionResult(
                    true,
                    "NOTES",
                    "Moved ${match.name}",
                    "VERIFIED_MOVED: Moved '${match.name}' into SAF subfolder '$cleanDest'."
                )
            } else {
                AgentActionResult(false, "NOTES", "Move partial", "Copied '${match.name}' to '$cleanDest' but original delete failed.")
            }
        } catch (e: Exception) {
            AgentActionResult(false, "NOTES", "Move failed", "SAF move failed: ${e.message}")
        }
    }

    private fun findSingleWritableMatch(query: String): ManagedFileMatch? {
        val candidates = collectAccessibleFiles(query = query, directoryHint = "", maxResults = 15)
            .filter { it.docFile != null || it.javaFile != null }
        val exact = candidates.firstOrNull { it.name.equals(query, ignoreCase = true) }
        return exact ?: candidates.firstOrNull()
    }

    private fun collectAccessibleFiles(
        query: String,
        directoryHint: String,
        maxResults: Int
    ): List<ManagedFileMatch> {
        val q = query.trim().lowercase(Locale.US)
        val dirHint = directoryHint.trim().lowercase(Locale.US)
        val out = mutableListOf<ManagedFileMatch>()

        // 1. Authorized SAF tree folder
        val safUri = prefs.localMemoryFolderUri
        if (safUri.isNotBlank()) {
            try {
                val root = DocumentFile.fromTreeUri(context, Uri.parse(safUri))
                if (root != null) {
                    val scanDir = if (dirHint.isNotBlank() && !dirHint.contains("note")) {
                        root.findFile(directoryHint.trim())?.takeIf { it.isDirectory } ?: root
                    } else {
                        root
                    }
                    for (doc in scanDir.listFiles()) {
                        if (doc.isDirectory) continue
                        val name = doc.name ?: continue
                        if (q.isNotBlank() && !name.lowercase(Locale.US).contains(q)) continue
                        out.add(
                            ManagedFileMatch(
                                name = name,
                                sizeBytes = doc.length(),
                                locationLabel = "SAF/${prefs.localMemoryFolderLabel.ifBlank { "Folder" }}",
                                docFile = doc
                            )
                        )
                        if (out.size >= maxResults) return out
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 2. Internal Yue workspace files
        val notesRoot = File(context.filesDir, "yue_notes")
        if (notesRoot.exists()) {
            notesRoot.walkTopDown().filter { it.isFile }.forEach { f ->
                if (out.size >= maxResults) return@forEach
                val rel = f.relativeTo(notesRoot).path
                if (q.isNotBlank() && !f.name.lowercase(Locale.US).contains(q)) return@forEach
                if (dirHint.isNotBlank() && !rel.lowercase(Locale.US).contains(dirHint) && !dirHint.contains("note")) return@forEach
                out.add(
                    ManagedFileMatch(
                        name = f.name,
                        sizeBytes = f.length(),
                        locationLabel = "YueWorkspace/$rel",
                        javaFile = f
                    )
                )
            }
        }

        // 3. Shared MediaStore Files (Downloads / Documents visible under Android scoped storage)
        if (out.size < maxResults) {
            queryMediaStoreFiles(q, dirHint, maxResults - out.size, out)
        }
        return out
    }

    private fun queryMediaStoreFiles(
        q: String,
        dirHint: String,
        remaining: Int,
        out: MutableList<ManagedFileMatch>
    ) {
        if (remaining <= 0) return
        try {
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
            } else {
                MediaStore.Files.getContentUri("external")
            }
            val projection = arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATA
            )
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                var count = 0
                while (cursor.moveToNext() && count < remaining) {
                    val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                    if (name.isBlank()) continue
                    if (q.isNotBlank() && !name.lowercase(Locale.US).contains(q)) continue
                    val path = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                    if (dirHint.isNotBlank() && !path.lowercase(Locale.US).contains(dirHint)) continue
                    val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                    val javaF = if (path.isNotBlank()) File(path).takeIf { it.canWrite() } else null
                    val loc = when {
                        path.contains(Environment.DIRECTORY_DOWNLOADS, ignoreCase = true) -> "Downloads"
                        path.contains(Environment.DIRECTORY_DOCUMENTS, ignoreCase = true) -> "Documents"
                        else -> "SharedStorage"
                    }
                    out.add(ManagedFileMatch(name = name, sizeBytes = size, locationLabel = loc, javaFile = javaF))
                    count++
                }
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        fun sanitizeFilenamePreserveExt(raw: String): String {
            return raw.replace(Regex("""[/\\:*?"<>|]"""), "_").trim()
        }

        fun formatSize(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
                bytes >= 1024L -> "${bytes / 1024L} KB"
                else -> "$bytes B"
            }
        }
    }
}
