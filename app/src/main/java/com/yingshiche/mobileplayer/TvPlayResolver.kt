package com.yingshiche.mobileplayer

import android.app.Activity
import android.os.Handler
import com.github.tvbox.osc.api.ApiConfig
import com.github.tvbox.osc.mobile.data.push.MobilePlayResolver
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
        stage?.onStage(if (parse) "sniff" else "json")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        token.job = scope.launch {
            try {
                val resolved = MobilePlayResolver.resolve(
                    response = result,
                    sourceKey = sourceKey,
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
}
