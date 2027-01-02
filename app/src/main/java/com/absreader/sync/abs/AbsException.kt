package com.absreader.sync.abs

sealed class AbsException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Unauthorized : AbsException("Your session expired. Sign in again.")
    class NotFound(what: String) : AbsException("$what not found on the server.")
    class Http(val status: Int, body: String) : AbsException("Server returned HTTP $status: ${body.take(200)}")
    class Network(cause: Throwable, message: String = networkMessage(cause)) : AbsException(message, cause)
    class InvalidServer(detail: String) : AbsException(detail)
    /** Writing to the device failed, usually because storage is full. */
    class Storage(cause: Throwable?) : AbsException("Not enough free space on this device to save the book.", cause)
    /** The server's certificate isn't trusted by Android; [info] describes it so the user can decide. */
    class UntrustedCertificate(val info: com.absreader.net.CertificateInfo, val changed: Boolean) :
        AbsException(if (changed) "The server's certificate has changed." else "The server's certificate isn't trusted.")
}

/** Says what went wrong without the addresses and ports in the exception's own message. */
private fun networkMessage(cause: Throwable): String = when (cause) {
    is java.net.UnknownHostException -> "Can't find the server. Check your connection and the server address."
    is java.net.SocketTimeoutException -> "The server took too long to answer. Try again in a moment."
    is javax.net.ssl.SSLException -> "Couldn't make a secure connection to the server."
    else -> "Can't reach the server. Check your connection and that the server is running."
}
