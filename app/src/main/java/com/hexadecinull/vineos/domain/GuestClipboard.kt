package com.hexadecinull.vineos.domain

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Called only by the physical user's display controls. Never a tool available to the guest. */
internal object GuestClipboard {
    private const val EMPTY = "剪贴板没有文字"
    private const val LARGE = "文字超过 64 KiB，未复制"
    private const val UNSUPPORTED = "只支持单条纯文本"
    private const val BLOCKED = "请先解锁并回到内嵌系统前台"
    private const val SENSITIVE = "已跳过标记为敏感的内容"
    private const val UNAVAILABLE = "请先同步更新容器内 AgentOS，并开启它的无障碍服务"
    private const val FAILED = "剪贴板传输失败，请重试"
    private const val TIMEOUT = "内嵌系统未及时响应，请检查剪贴板后重试"
    private const val LIMIT = 65536
    private val lock = Mutex()

    @Serializable
    private data class Request(val v: Int, val id: String, val instance: String,
                               val op: String, val expires: Long, val text: String? = null)

    @Serializable
    private data class Reply(val v: Int, val id: String, val instance: String,
                             val status: String, val text: String? = null)

    private fun Activity.canShare() = !isDestroyed && !isFinishing && hasWindowFocus() &&
        getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false

    private fun validate(value: String?): String? = when {
        value.isNullOrEmpty() -> EMPTY
        value.length > LIMIT || value.toByteArray(Charsets.UTF_8).size > LIMIT -> LARGE
        '\u0000' in value || !Charsets.UTF_8.newEncoder().canEncode(value) -> UNSUPPORTED
        else -> null
    }

    private class Rejected(message: String) : RuntimeException(message)

    private fun checkText(value: String?): String {
        validate(value)?.let { throw Rejected(it) }
        return requireNotNull(value)
    }

    private fun readPhone(activity: Activity): String {
        if (!activity.canShare()) throw Rejected(BLOCKED)
        val clipboard = activity.getSystemService(ClipboardManager::class.java) ?: throw Rejected(FAILED)
        val description = clipboard.primaryClipDescription ?: throw Rejected(EMPTY)
        if (description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) throw Rejected(SENSITIVE)
        val clip = clipboard.primaryClip ?: throw Rejected(EMPTY)
        if (clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) throw Rejected(SENSITIVE)
        if (clip.itemCount != 1) throw Rejected(UNSUPPORTED)
        val item = clip.getItemAt(0)
        if (item.intent != null) throw Rejected(UNSUPPORTED)
        item.uri?.let { uri ->
            if (uri.host.isNullOrBlank() || uri.scheme?.lowercase() !in setOf("http", "https")) throw Rejected(UNSUPPORTED)
            return checkText(uri.toString())
        }
        if (!clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) &&
            !clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)) throw Rejected(UNSUPPORTED)
        val text = item.text ?: throw Rejected(UNSUPPORTED)
        if (text.length > LIMIT) throw Rejected(LARGE)
        return checkText(text.toString())
    }

    private suspend fun exchange(activity: Activity, instance: String, content: String?): String {
        val box = withContext(Dispatchers.IO) { ClipboardMailbox(activity.filesDir, instance) }
        try {
            if (!withContext(Dispatchers.IO) { box.available() }) throw Rejected(UNAVAILABLE)
            if (!activity.canShare()) throw Rejected(BLOCKED)
            val request = Request(1, box.id, instance, if (content != null) "push" else "pull",
                System.currentTimeMillis() + 7000, content)
            val reply = withTimeoutOrNull(7000L) {
                withContext(Dispatchers.IO) {
                    box.send(Json.encodeToString(request))
                    var response = box.receive()
                    while (response == null) {
                        delay(70)
                        response = box.receive()
                    }
                    Json.decodeFromString<Reply>(response)
                }
            } ?: throw Rejected(TIMEOUT)
            if (reply.v != 1 || reply.id != box.id || reply.instance != instance) throw Rejected(FAILED)
            if (System.currentTimeMillis() > request.expires) throw Rejected(TIMEOUT)
            return when (reply.status) {
                "ok" -> if (content != null) "已复制到内嵌系统" else checkText(reply.text)
                "sensitive" -> throw Rejected(SENSITIVE)
                "large" -> throw Rejected(LARGE)
                "empty" -> throw Rejected(EMPTY)
                "unsupported" -> throw Rejected(UNSUPPORTED)
                "blocked" -> throw Rejected(BLOCKED)
                else -> throw Rejected(FAILED)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { box.close() }
        }
    }

    private suspend fun guarded(context: Context, action: suspend (Activity) -> String): Result<String> {
        val activity = context as? Activity ?: return Result.failure(Rejected(BLOCKED))
        if (!lock.tryLock()) return Result.failure(Rejected("剪贴板正在传输"))
        try {
            if (!activity.canShare()) throw Rejected(BLOCKED)
            val value = action(activity)
            currentCoroutineContext().ensureActive()
            if (!activity.canShare()) throw Rejected(BLOCKED)
            return Result.success(value)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (reason: Rejected) {
            return Result.failure(reason)
        } catch (_: IOException) {
            return Result.failure(Rejected(FAILED))
        } catch (_: RuntimeException) {
            return Result.failure(Rejected(FAILED))
        } finally {
            lock.unlock()
        }
    }

    private suspend fun put(activity: Activity, instance: String, toPhone: Boolean, text: String): String {
        currentCoroutineContext().ensureActive()
        if (!toPhone) return exchange(activity, instance, checkText(text))
        if (!activity.canShare()) throw Rejected(BLOCKED)
        val clipboard = activity.getSystemService(ClipboardManager::class.java) ?: throw Rejected(FAILED)
        clipboard.setPrimaryClip(ClipData.newPlainText("Wayondroid", checkText(text)))
        return "已复制到手机"
    }

    suspend fun collect(context: Context, instanceId: String, fromPhone: Boolean): Result<String> =
        guarded(context) { if (fromPhone) readPhone(it) else exchange(it, instanceId, null) }

    suspend fun deliver(context: Context, instanceId: String, toPhone: Boolean, text: String): String =
        guarded(context) { put(it, instanceId, toPhone, text) }.getOrElse { it.message ?: FAILED }

    suspend fun transfer(context: Context, instanceId: String, push: Boolean): String =
        guarded(context) {
            val text = if (push) readPhone(it) else exchange(it, instanceId, null)
            put(it, instanceId, !push, text)
        }.getOrElse { it.message ?: FAILED }
}
