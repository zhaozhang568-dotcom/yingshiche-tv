package com.yingshiche.mobileplayer

import android.app.Activity
import android.os.Handler
import com.github.tvbox.osc.api.ApiConfig
import com.github.tvbox.osc.mobile.data.playHeaders
import com.github.tvbox.osc.mobile.data.push.MobilePlayResolver
import org.json.JSONArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TV 适配层：解析整套走手机端 MobilePlayResolver
 * （JSON/网页嗅探/聚合竞速/headers 合并/proxy 归一都在手机逻辑里），
 * 这里只做令牌取消、主线程回调与画质/字幕/弹幕字段承载。
 */
object TvPlayResolver {

    class Token {
        private val cancelled = AtomicBoolean(false)
        @Volatile var job: Job? = null
        fun cancelled(): Boolean = cancelled.get()
        fun cancel() {
            if (cancelled.compareAndSet(false, true)) job?.cancel()
        }
    }

    fun interface Callback {
        fun onDone(spec: TvPlaySpec?, error: String?, webPage: Boolean)
    }

    fun interface StageListener {
        fun onStage(stage: String)
    }

    @JvmStatic
    fun resolve(
        activity: Activity,
        main: Handler,
        token: Token,
        sourceKey: String,
        flag: String,
        result: JSONObject?,
        preferredQuality: String?,
        interactive: Boolean,
        stage: StageListener?,
        cb: Callback,
    ) {
        if (result == null) {
            main.post { if (!token.cancelled()) cb.onDone(null, "没拿到播放地址，换线路试试", false) }
            return
        }
        // 手机端同款：当前播放站源供 ApiConfig.proxyLocal 分发兜底
        try { ApiConfig.get().setCurrentPlaySourceKey(sourceKey) } catch (_: Throwable) {}
        val parse = result.optInt("parse", 0) == 1 || result.optInt("jx", 0) == 1
        stage?.onStage(if (parse) "parse" else "json")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        token.job = scope.launch {
            try {
                // 照手机端 DetailViewModel.resolveEpisodePayload 原样传参：
                // flag 显式传线路 flag（result.flag 为空时解析器靠它匹配
                // VIP flag / type3 jsonExtMix / 超级解析候选），url 先拆
                // 画质成对数组取选中档地址，headers 走 parseHeaders。
                // 旧适配层只传 response+sourceKey 三项全走默认值，
                // flag 空、url 是数组字符串时解析器就返回空地址。
                val (firstUrl, qualities) = parsePlayUrlAndQualities(result.optString("url"))
                val playUrl = qualities.firstOrNull { it.first == preferredQuality }?.second
                    ?: firstUrl
                val resolved = MobilePlayResolver.resolve(
                    result,
                    sourceKey,
                    flag,
                    playUrl,
                    parseHeaders(result),
                    allowInteractiveChallenge = interactive,
                )
                if (token.cancelled()) return@launch
                val spec = TvPlaySpec()
                spec.url = resolved.url
                spec.setHeaders(TvPlaySpec.checkUa(resolved.headers))
                spec.parsed = resolved.parsed
                spec.parseFrom = resolved.from
                spec.readQualities(result, preferredQuality)
                spec.readSubsAndDanmaku(result)
                main.post { if (!token.cancelled()) cb.onDone(spec, null, false) }
            } catch (e: CancellationException) {
                // 换集/退页取消：不回调
            } catch (e: Throwable) {
                if (token.cancelled()) return@launch
                val msg = e.message?.takeIf { it.isNotBlank() } ?: "没拿到播放地址，换线路试试"
                main.post { if (!token.cancelled()) cb.onDone(null, msg, parse) }
            }
        }
        if (token.cancelled()) token.job?.cancel()
    }

    /** 照手机端 DetailViewModel.parsePlayUrlAndQualities 原样。 */
    private fun parsePlayUrlAndQualities(rawUrl: String): Pair<String, List<Pair<String, String>>> {
        if (!rawUrl.startsWith("[") || !rawUrl.endsWith("]")) return rawUrl to emptyList()
        return try {
            val array = JSONArray(rawUrl)
            val items = ArrayList<Pair<String, String>>()
            var i = 0
            while (i + 1 < array.length()) {
                val name = array.optString(i).trim()
                val url = array.optString(i + 1).trim()
                if (name.isNotEmpty() && url.isNotEmpty()) items.add(name to url)
                i += 2
            }
            if (array.length() >= 4 && array.length() % 2 == 0 && items.size > 1) {
                items.first().second to items
            } else {
                val fallback = (0 until array.length())
                    .map { array.optString(it).trim() }
                    .firstOrNull { it.contains("http") }
                    ?: array.optString(0).trim()
                fallback to emptyList()
            }
        } catch (_: Throwable) {
            rawUrl to emptyList()
        }
    }

    /** 照手机端 DetailViewModel.parseHeaders 原样（format 转 TVBox-Format）。 */
    private fun parseHeaders(json: JSONObject): Map<String, String> {
        val headers = playHeaders(json).toMutableMap()
        val format = json.optString("format").trim()
        if (format.isNotEmpty()) headers[TvPlaySpec.HEADER_FORMAT] = format
        return headers
    }
}
