package com.github.tvbox.osc.mobile.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class TextResponse(val code: Int, val body: String, val isSuccessful: Boolean)

suspend fun Call.awaitTextResponse(): TextResponse = withContext(Dispatchers.IO) {
    execute().use { response ->
        TextResponse(response.code(), response.body()?.string().orEmpty(), response.isSuccessful())
    }
}
