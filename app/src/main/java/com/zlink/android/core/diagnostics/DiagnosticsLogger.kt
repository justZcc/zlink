package com.zlink.android.core.diagnostics

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class DiagnosticsLogger private constructor(context: Context) {
    private val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "logs").apply { mkdirs() }
    private val lock = Any()
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun event(name: String, meta: Map<String, Any?> = emptyMap()) {
        write("INFO", name, meta)
    }

    fun error(name: String, error: Throwable? = null, meta: Map<String, Any?> = emptyMap()) {
        val merged = if (error == null) meta else {
            meta + mapOf(
                "error" to error.javaClass.simpleName,
                "message" to error.message
            )
        }
        write("ERROR", name, merged)
    }

    private fun write(level: String, name: String, meta: Map<String, Any?>) {
        val line = buildString {
            append(timestampFormat.format(Date()))
            append(' ')
            append(level)
            append(' ')
            append(name)
            if (meta.isNotEmpty()) {
                append(' ')
                append(JSONObject(meta.mapValues { it.value?.toString() }).toString())
            }
        }
        synchronized(lock) {
            runCatching {
                val file = currentFile()
                if (file.length() > MAX_BYTES) {
                    file.renameTo(File(root, "zlink-${System.currentTimeMillis()}.log.old"))
                    pruneOld()
                }
                file.appendText(line + "\n")
            }
        }
    }

    private fun currentFile(): File {
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        return File(root, "zlink-$day.log")
    }

    /** 只保留最近 3 个滚动文件，避免长期运行把存储撑大。 */
    private fun pruneOld() {
        runCatching {
            root.listFiles()
                ?.filter { it.name.endsWith(".log.old") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_OLD_FILES)
                ?.forEach { it.delete() }
        }
    }

    fun logFilePath(): String = currentFile().absolutePath

    fun export(context: Context): File {
        val source = currentFile()
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val target = File(exportDir, "zlink-diagnostics-${System.currentTimeMillis()}.log")
        synchronized(lock) {
            if (source.exists()) source.copyTo(target, overwrite = true) else target.writeText("no logs yet\n")
        }
        return target
    }

    fun share(context: Context) {
        val file = export(context)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "ZLink diagnostics")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "导出诊断日志"))
    }

    companion object {
        private const val MAX_BYTES = 2L * 1024 * 1024
        private const val MAX_OLD_FILES = 3

        @Volatile
        private var instance: DiagnosticsLogger? = null

        fun init(context: Context): DiagnosticsLogger {
            return instance ?: synchronized(this) {
                instance ?: DiagnosticsLogger(context.applicationContext).also { instance = it }
            }
        }

        fun get(): DiagnosticsLogger? = instance
    }
}
