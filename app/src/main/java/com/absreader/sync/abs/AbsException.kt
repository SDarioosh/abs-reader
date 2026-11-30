package com.absreader.sync.abs

sealed class AbsException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Unauthorized : AbsException("Your session expired. Sign in again.")
    class NotFound(what: String) : AbsException("$what not found on the server.")
    class Http(val status: Int, body: String) : AbsException("Server returned HTTP $status: ${body.take(200)}")
    class Network(cause: Throwable) : AbsException("Can't reach the server: ${cause.message}", cause)
    class InvalidServer(detail: String) : AbsException(detail)
}
