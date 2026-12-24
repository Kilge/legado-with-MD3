package io.legado.app.help.coil

import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import io.legado.app.help.remote.RemoteArchiveReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source

/** Coil fetcher for archive:// zip entries read directly from WebDAV/SMB. */
class RemoteArchiveFetcher(
    private val url: String,
    private val options: Options,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        var lastError: Throwable? = null
        repeat(3) { attempt ->
            val stream = try {
                withContext(Dispatchers.IO) { RemoteArchiveReader.openArchiveImage(url) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                if (attempt < 2) delay(500L * (attempt + 1))
                null
            }
            if (stream != null) {
                return SourceFetchResult(
                    source = ImageSource(
                        source = stream.source().buffer(),
                        fileSystem = options.fileSystem,
                    ),
                    mimeType = null,
                    dataSource = DataSource.NETWORK,
                )
            }
        }
        throw lastError ?: java.io.IOException("压缩包图片加载失败 $url")
    }

    class Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (!RemoteArchiveReader.isArchiveScheme(data.toString())) return null
            return RemoteArchiveFetcher(data.toString(), options)
        }
    }
}
