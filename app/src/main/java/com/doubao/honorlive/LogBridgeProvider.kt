package com.doubao.honorlive

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import java.util.concurrent.ConcurrentHashMap

/**
 * SystemUI 钩子进程 → 模块 App 的日志快照桥。
 * 仅接受系统 UID / SystemUI 包 UID 的调用，避免第三方应用读取诊断日志。
 * 大日志按分片传输（单次 Binder 事务 < 1MB），收齐后交付给导出页。
 */
class LogBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun callerPackages(uid: Int, ctx: android.content.Context): List<String> {
        return try {
            ctx.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun callerName(uid: Int, ctx: android.content.Context): String? {
        return try {
            ctx.packageManager.getNameForUid(uid)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isSystemUiName(name: String?): Boolean {
        return name == "com.android.systemui" || name?.startsWith("com.android.systemui:") == true
    }

    private fun isTrustedCaller(): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID) return true
        val ctx = context ?: return false
        if (callerPackages(uid, ctx).any { isSystemUiName(it) }) return true
        // getNameForUid 兜底：部分版本包可见性过滤只影响 getPackagesForUid
        val name = callerName(uid, ctx)
        if (isSystemUiName(name)) return true
        // 最后兜底：直接按包名反查 SystemUI 的 uid（同样依赖 <queries> 中的 com.android.systemui）
        return try {
            val info = ctx.packageManager.getApplicationInfo("com.android.systemui", 0)
            info.uid == uid
        } catch (_: Throwable) {
            false
        }
    }

    private fun deniedBundle(): Bundle {
        val uid = Binder.getCallingUid()
        val ctx = context
        val detail = if (ctx != null) {
            "uid=$uid pkgs=${callerPackages(uid, ctx)} name=${callerName(uid, ctx)}"
        } else {
            "uid=$uid context=null"
        }
        return Bundle().apply {
            putBoolean("ok", false)
            putString("error", "permission denied: $detail")
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != "deliverLog" && method != "deliverLogChunk") {
            return super.call(method, arg, extras)
        }
        if (!isTrustedCaller()) return deniedBundle()

        if (method == "deliverLog") {
            val text = extras?.getString("text") ?: ""
            val at = extras?.getLong("at") ?: System.currentTimeMillis()
            if (text.isNotBlank()) LogExportBus.deliver(text, at)
            return Bundle().apply {
                putBoolean("ok", text.isNotBlank())
                if (text.isBlank()) putString("error", "empty log snapshot")
            }
        }

        // 分片路径：session 标识一次导出，index/total 标识分片，收齐后组装并投递
        val session = extras?.getLong("session") ?: 0L
        val index = extras?.getInt("index", -1) ?: -1
        val total = extras?.getInt("total", 0) ?: 0
        val chunk = extras?.getString("chunk") ?: ""
        val at = extras?.getLong("at") ?: System.currentTimeMillis()
        if (session == 0L || total <= 0 || index !in 0 until total) {
            return Bundle().apply {
                putBoolean("ok", false)
                putString("error", "bad chunk meta session=$session index=$index total=$total")
            }
        }
        val slots = synchronized(pendingChunks) {
            pendingChunks.getOrPut(session) { arrayOfNulls(total) }
        }
        if (slots.size != total) {
            return Bundle().apply {
                putBoolean("ok", false)
                putString("error", "chunk total mismatch")
            }
        }
        slots[index] = chunk
        val complete = slots.all { it != null }
        if (complete) {
            synchronized(pendingChunks) { pendingChunks.remove(session) }
            val full = buildString {
                for (slot in slots) append(slot ?: "")
            }
            LogExportBus.deliver(full, at)
        }
        return Bundle().apply {
            putBoolean("ok", true)
            putInt("index", index)
            putInt("total", total)
            putBoolean("complete", complete)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        private val pendingChunks = ConcurrentHashMap<Long, Array<String?>>()
    }
}