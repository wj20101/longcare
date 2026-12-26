package com.ytone.longcare.network.interceptor

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.RequestBody
import okio.BufferedSink

/** Local-only Retrofit tag. The OkHttp writer commits permission to send before touching the encrypted body. */
class SinglePostAttempt(
    val owner: String,
    val generation: Long,
    private val validateBeforeBytes: () -> Unit = {},
    private val recordSending: suspend () -> Unit,
) {
    private val gate = Mutex()
    private var closed = false
    private var started = false
    var recordedSending = false
        private set
    var writeFailure: Exception? = null
        private set

    /** Joins an in-progress Room commit without blocking the cancelling caller's thread. */
    suspend fun closeForWrites(): Boolean = gate.withLock {
        closed = true
        started
    }

    fun singleUse(body: RequestBody, validateSession: () -> Unit): RequestBody = object : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun isOneShot() = true

        override fun writeTo(sink: BufferedSink) {
            // RequestBody.writeTo is synchronous on OkHttp's worker. No Room transaction spans the network.
            runBlocking {
                gate.withLock {
                    if (closed) throw IOException("POST attempt already closed")
                    closed = true
                    try {
                        validateSession()
                        recordSending()
                        recordedSending = true
                        validateBeforeBytes()
                        validateSession()
                        started = true
                    } catch (failure: Exception) {
                        writeFailure = failure
                        throw IOException("POST stopped before writing", failure)
                    }
                }
            }
            body.writeTo(sink)
        }
    }
}
