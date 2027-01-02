package com.phoneuse.capabilities

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Environment
import com.phoneuse.vision.OnDeviceVisionTools
import java.io.File

data class FileOpResult(val ok: Boolean, val path: String, val detail: String)

/**
 * Storage-confined File & Image utility hub:
 * - Lists, searches, creates folders, renames, soft-deletes (reversible `.luimas_trash/`), and restores files
 * - Removes image foreground background offline via ML Kit Subject Segmentation (`OnDeviceVisionTools.removeBackgroundPng`)
 */
object FileOpsHub {
    private const val TRASH_DIR = ".luimas_trash"

    private fun rootDir(): File = Environment.getExternalStorageDirectory()

    private fun resolveSafe(relativeOrPath: String): File? {
        val base = rootDir().canonicalFile
        val trimmed = relativeOrPath.trim()
        val candidate = if (trimmed.isEmpty()) {
            File(base, "Download")
        } else if (trimmed.startsWith("/")) {
            File(trimmed)
        } else {
            File(base, trimmed)
        }.canonicalFile
        return if (candidate.path.startsWith(base.path)) candidate else null
    }

    private fun trashDir(context: Context): File {
        val dir = File(rootDir(), TRASH_DIR)
        if (dir.exists() || dir.mkdirs()) return dir
        return File(context.filesDir, TRASH_DIR).apply { if (!exists()) mkdirs() }
    }

    fun list(path: String = "Download", limit: Int = 25): FileOpResult {
        val dir = resolveSafe(path) ?: return FileOpResult(false, path, "Path outside allowed storage.")
        if (!dir.exists() || !dir.isDirectory) return FileOpResult(false, dir.path, "Folder not found.")
        val items = dir.listFiles().orEmpty()
            .sortedByDescending { it.lastModified() }
            .take(limit.coerceIn(1, 50))
            .map { "${if (it.isDirectory) "[D]" else "[F]"} ${it.name}" }
        return FileOpResult(true, dir.path, if (items.isEmpty()) "Folder is empty." else items.joinToString("\n"))
    }

    fun search(query: String, subPath: String = "Download"): FileOpResult {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return FileOpResult(false, subPath, "Missing search query.")
        val dir = resolveSafe(subPath) ?: return FileOpResult(false, subPath, "Path outside allowed storage.")
        if (!dir.exists()) return FileOpResult(false, dir.path, "Folder not found.")
        val hits = ArrayList<String>()
        dir.walkTopDown().maxDepth(3).forEach { f ->
            if (hits.size < 20 && f != dir && f.name.lowercase().contains(q)) {
                hits.add(f.absolutePath)
            }
        }
        return FileOpResult(hits.isNotEmpty(), dir.path, if (hits.isEmpty()) "No files matched '$query'." else hits.joinToString("\n"))
    }

    fun mkdir(path: String): FileOpResult {
        val dir = resolveSafe(path) ?: return FileOpResult(false, path, "Path outside allowed storage.")
        val ok = dir.exists() || dir.mkdirs()
        return FileOpResult(ok, dir.path, if (ok) "Folder ready: ${dir.name}" else "Could not create folder.")
    }

    fun softDelete(context: Context, path: String): FileOpResult {
        val file = resolveSafe(path) ?: return FileOpResult(false, path, "Path outside allowed storage.")
        if (!file.exists()) return FileOpResult(false, file.path, "File not found.")
        val dst = File(trashDir(context), "${System.currentTimeMillis()}_${file.name}")
        val ok = file.renameTo(dst)
        return FileOpResult(ok, dst.path, if (ok) "Moved '${file.name}' to reversible trash." else "Could not move to trash.")
    }

    fun removeBackground(imagePath: String): FileOpResult {
        val src = resolveSafe(imagePath) ?: return FileOpResult(false, imagePath, "Path outside allowed storage.")
        if (!src.exists() || !src.isFile) return FileOpResult(false, src.path, "Image file not found.")
        return runCatching {
            val bmp = BitmapFactory.decodeFile(src.absolutePath) ?: error("Could not decode image.")
            val png = try {
                OnDeviceVisionTools.removeBackgroundPng(bmp)
            } finally {
                bmp.recycle()
            }
            val out = File(src.parentFile ?: rootDir(), "${src.nameWithoutExtension}_cutout.png")
            out.writeBytes(png)
            FileOpResult(true, out.absolutePath, "Saved transparent cutout: ${out.name}")
        }.getOrElse { e ->
            FileOpResult(false, src.path, e.message ?: "Background removal failed.")
        }
    }
}
