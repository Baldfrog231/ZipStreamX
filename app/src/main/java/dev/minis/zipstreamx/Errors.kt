package dev.minis.zipstreamx

import java.io.IOException

/** Why a download (or one file in it) failed — drives the error text the user sees. */
enum class ErrorKind(val label: String) {
    NETWORK("Network error"),
    HTTP("Server error"),
    RATE_LIMITED("Rate limited by server"),
    NOT_FOUND("Not found"),
    FORBIDDEN("Access denied"),
    CORRUPT("Corrupt data"),
    INCOMPLETE("Incomplete download"),
    NO_SPACE("Not enough storage"),
    CANCELLED("Cancelled"),
    PASSWORD("Password-protected"),
    /** Link serves a web page (landing/share page), not the archive file itself. */
    NOT_DIRECT("Not a direct download link"),
    UNSUPPORTED("Unsupported archive"),
    UNKNOWN("Error"),
}

/** IOException carrying its [ErrorKind] (and HTTP status when relevant) through the layers. */
class DownloadException(
    val kind: ErrorKind,
    message: String,
    val httpCode: Int = -1,
    cause: Throwable? = null,
) : IOException(message, cause)

data class EntryError(val file: String, val kind: ErrorKind, val detail: String) {
    /** One report line: "✗ name — Kind: <specific detail>". */
    fun display(): String = "✗ $file — ${kind.label}" + if (detail.isBlank()) "" else ": $detail"
}

object Errors {
    fun kindForHttp(code: Int): ErrorKind = when (code) {
        404, 410 -> ErrorKind.NOT_FOUND
        401, 403 -> ErrorKind.FORBIDDEN
        429 -> ErrorKind.RATE_LIMITED
        in 500..599 -> ErrorKind.HTTP
        else -> ErrorKind.HTTP
    }

    /** Best-effort kind for a legacy/plain exception message (walking the cause chain). */
    fun kindOf(e: Throwable?): ErrorKind {
        var cur = e
        while (cur != null) {
            if (cur is DownloadException) return cur.kind
            // Junrar's exception names are more reliable than their messages.
            val simple = cur.javaClass.simpleName
            if ("Crc" in simple) return ErrorKind.CORRUPT
            if ("WrongPassword" in simple) return ErrorKind.PASSWORD
            val m = cur.message ?: ""
            kindFromMessage(m)?.let { return it }
            cur = cur.cause
        }
        return ErrorKind.UNKNOWN
    }

    fun kindFromMessage(m: String): ErrorKind? {
        val l = m.lowercase()
        return when {
            "isn't a direct download" in l || "not a direct download" in l ||
                "serves a web page" in l -> ErrorKind.NOT_DIRECT
            "cancel" in l || "interrupt" in l -> ErrorKind.CANCELLED
            "crc mismatch" in l || "bad content-range" in l -> ErrorKind.CORRUPT
            "short block" in l || "short read" in l || "incomplete" in l -> ErrorKind.INCOMPLETE
            "not enough free space" in l || "no space" in l -> ErrorKind.NO_SPACE
            "password" in l || "encrypt" in l -> ErrorKind.PASSWORD
            "dictionary" in l -> ErrorKind.UNSUPPORTED
            "not a zip, 7z or rar" in l || "does not support ranges" in l ||
                "cannot open 7z" in l -> ErrorKind.UNSUPPORTED
            "http 404" in l || "http 410" in l -> ErrorKind.NOT_FOUND
            "http 401" in l || "http 403" in l -> ErrorKind.FORBIDDEN
            "http 429" in l || "503" in l -> ErrorKind.RATE_LIMITED
            "http " in l -> ErrorKind.HTTP
            "unable to resolve" in l || "failed to connect" in l || "timeout" in l ||
                "network" in l || "socket" in l || "reset by peer" in l -> ErrorKind.NETWORK
            else -> null
        }
    }

    /** Clear, actionable message for links that serve a page instead of a file. */
    fun notDirectMessage(detail: String): String =
        "This is not a direct download link — $detail, not a ZIP, 7z or RAR file. " +
            "To download from it: open this link in ZipStream's built-in browser, " +
            "open the page there and copy the file's direct download link " +
            "(usually ending in .zip or .7z), then paste that link here."

    /**
     * True when the response is a web page, not an archive: HTML content type,
     * or the body starts like HTML even if the server mislabels the type.
     */
    fun looksLikeHtml(contentType: String?, head: ByteArray): Boolean {
        if (contentType?.lowercase()?.contains("html") == true) return true
        val text = head.decodeToString().lowercase().trimStart('﻿', ' ', '\n', '\r', '\t')
        return text.startsWith("<!doctype") || text.startsWith("<html") ||
            text.startsWith("<head") || text.startsWith("<body") ||
            (text.startsWith("<") && "<html" in text.take(512))
    }

    /** HTTP code embedded in a message like "HTTP 404 …", or -1. */
    fun httpCodeOf(e: Throwable?): Int {
        var cur = e
        while (cur != null) {
            if (cur is DownloadException && cur.httpCode > 0) return cur.httpCode
            val m = Regex("""HTTP (\d{3})""").find(cur?.message ?: "")
            if (m != null) return m.groupValues[1].toInt()
            cur = cur?.cause
        }
        return -1
    }
}
