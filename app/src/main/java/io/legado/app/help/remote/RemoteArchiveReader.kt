package io.legado.app.help.remote

import android.net.Uri
import io.legado.app.constant.AppConst
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDav
import io.legado.app.lib.smb.SmbZipReader
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDavZipReader
import io.legado.app.model.analyzeRule.AnalyzeUrl
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.InputStream

/**
 * Remote archive (zip) access shared by WebDAV and SMB.
 * Remote archives are read on demand: WebDAV through Range requests and SMB through jcifs random access.
 * archive:// image URLs use [buildUrl] / [openArchiveImage].
 */
object RemoteArchiveReader {
    const val SCHEME = "archive://"

    // Limit concurrent remote zip reads so unstable servers / SMB sessions are not flooded by image pages.
    private val semaphore = Semaphore(4)

    fun isArchiveScheme(url: String?): Boolean = url?.startsWith(SCHEME) == true

    fun isRemoteArchiveUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.startsWith("smb://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("dav://", ignoreCase = true) ||
            url.startsWith("davs://", ignoreCase = true)
    }

    fun isSmbUrl(url: String): Boolean = url.startsWith("smb://", ignoreCase = true)

    private fun authorizationFor(url: String): Authorization {
        val serverID = AnalyzeUrl(url).serverID
        if (serverID != null && serverID != AppConst.DEFAULT_WEBDAV_ID) {
            return Authorization(serverID)
        }
        return AppWebDav.authorization ?: throw NoStackTraceException("webdav 服务器未配置")
    }

    fun listEntries(zipUrl: String): List<String> {
        return if (isSmbUrl(zipUrl)) {
            SmbZipReader.getEntries(zipUrl).map { it.name }
        } else {
            WebDavZipReader.getEntries(zipUrl, authorizationFor(zipUrl)).map { it.name }
        }
    }

    /** Open one entry. Caller owns the returned stream and must close it. */
    fun openEntry(zipUrl: String, entryName: String): InputStream {
        return if (isSmbUrl(zipUrl)) {
            val entry = SmbZipReader.getEntries(zipUrl).firstOrNull { it.name == entryName }
                ?: throw FileNotFoundException("压缩包内没有文件 $entryName")
            SmbZipReader.openEntryShared(zipUrl, entry)
        } else {
            val authorization = authorizationFor(zipUrl)
            val entry = WebDavZipReader.getEntries(zipUrl, authorization)
                .firstOrNull { it.name == entryName }
                ?: throw FileNotFoundException("压缩包内没有文件 $entryName")
            WebDavZipReader(zipUrl, authorization).openEntry(entry)
        }
    }

    fun buildUrl(zipUrl: String, entryName: String): String {
        return SCHEME + Uri.encode(zipUrl) + "|" + Uri.encode(entryName)
    }

    /** Open an image entry from a remote archive URL. */
    fun openArchiveImage(url: String): InputStream {
        val encoded = url.removePrefix(SCHEME)
        val zipUri = Uri.decode(encoded.substringBefore("|"))
        val entryName = Uri.decode(encoded.substringAfter("|"))
        val raw: InputStream = runBlocking {
            semaphore.acquire()
            try {
                openEntry(zipUri, entryName)
            } catch (e: Exception) {
                semaphore.release()
                throw e
            }
        }
        return object : FilterInputStream(raw) {
            private var released = false
            override fun close() {
                try {
                    super.close()
                } finally {
                    if (!released) {
                        released = true
                        semaphore.release()
                    }
                }
            }
        }
    }
}
