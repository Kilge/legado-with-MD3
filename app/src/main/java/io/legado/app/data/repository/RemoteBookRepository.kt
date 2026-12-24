package io.legado.app.data.repository

import androidx.room.invalidationTrackerFlow
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.Server
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDav
import io.legado.app.help.book.addType
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isRemoteMangaArchive
import io.legado.app.help.book.upKind
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.remote.RemoteArchiveReader
import io.legado.app.lib.webdav.Authorization
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.remote.RemoteBook
import io.legado.app.model.remote.RemoteBookManager
import io.legado.app.model.remote.RemoteBookSmb
import io.legado.app.model.remote.RemoteBookWebDav
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.isContentScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

class RemoteBookRepository(
    private val appDb: AppDatabase
) {

    private suspend fun createFromServer(server: Server): RemoteBookManager? =
        withContext(Dispatchers.IO) {
            val manager = when (server.type) {
            Server.TYPE.WEBDAV -> server.getWebDavConfig()?.let { config ->
                RemoteBookWebDav(server.getWebDavRootUrl(), Authorization(config), server.id)
            }
            Server.TYPE.SMB -> server.getSmbConfig()?.let { config ->
                RemoteBookSmb(server.getSmbRootUrl(), config, server.id)
            }
            } ?: return@withContext null
            // 目录探测/认证是阻塞网络 IO，不能放在主编排线程。
            manager.ensureRootDirectory()
            manager
        }

    private suspend fun getRemoteManagerByBook(book: Book): RemoteBookManager? {
        val remoteUrl = book.getRemoteUrl()
        val serverId = remoteUrl?.let { AnalyzeUrl(it).serverID }
        if (serverId != null && serverId != AppConst.DEFAULT_WEBDAV_ID) {
            appDb.serverDao.get(serverId)?.let { server ->
                createFromServer(server)?.let { return it }
            }
        }
        val currentServerId = AppConfigStore.getLong(PreferKey.remoteServerId) ?: AppConst.DEFAULT_WEBDAV_ID
        if (currentServerId != AppConst.DEFAULT_WEBDAV_ID) {
            appDb.serverDao.get(currentServerId)?.let { server ->
                createFromServer(server)?.let { return it }
            }
        }
        return AppWebDav.defaultBookWebDav
    }

    suspend fun refreshLocalBook(book: Book): Boolean {
        if (!book.isLocal) return false
        // 远程 ZIP 漫画按需直读，不存在需要下载刷新的本地文件。
        if (book.isRemoteMangaArchive) return false
        val remoteUrl = book.getRemoteUrl() ?: return false
        val remoteManager = getRemoteManagerByBook(book)
            ?: throw NoStackTraceException("webDav没有配置")
        val remoteBook = remoteManager.getRemoteBook(remoteUrl)
        if (remoteBook == null) {
            book.origin = BookType.localTag
            return true
        }
        if (remoteBook.lastModify > book.lastCheckTime) {
            val uri = remoteManager.downloadRemoteBook(remoteBook)
            book.bookUrl = if (uri.isContentScheme()) uri.toString() else uri.path!!
            book.lastCheckTime = remoteBook.lastModify
            return true
        }
        return false
    }

    suspend fun syncBookFromRemote(book: Book): Book {
        val remoteUrl = book.getRemoteUrl() ?: throw NoStackTraceException("不是远程书籍")
        val remoteManager = getRemoteManagerByBook(book)
            ?: throw NoStackTraceException("webDav没有配置")
        val remoteBook = remoteManager.getRemoteBook(remoteUrl)
            ?: throw NoStackTraceException("远程文件不存在")
        val downloadBookUri = remoteManager.downloadRemoteBook(remoteBook)
        val importedBooks = LocalBook.importFiles(downloadBookUri)
        val newBook = importedBooks.firstOrNull() ?: throw NoStackTraceException("导入失败")
        newBook.durChapterIndex = book.durChapterIndex
        newBook.durChapterPos = book.durChapterPos
        newBook.order = book.order
        newBook.group = book.group
        return newBook
    }

    suspend fun uploadBook(book: Book) {
        val remoteManager = getRemoteManagerByBook(book)
            ?: throw NoStackTraceException("未配置远程服务器")
        remoteManager.upload(book)
        book.lastCheckTime = System.currentTimeMillis()
    }

    suspend fun createRemoteBookManager(serverId: Long): RemoteBookManager? {
        if (serverId == AppConst.DEFAULT_WEBDAV_ID) return null
        val server = appDb.serverDao.get(serverId) ?: return null
        return createFromServer(server)
    }

    suspend fun createWebDav(serverId: Long): RemoteBookWebDav? {
        val server = appDb.serverDao.get(serverId) ?: return null
        val config = server.getWebDavConfig() ?: return null
        return withContext(Dispatchers.IO) {
            RemoteBookWebDav(server.getWebDavRootUrl(), Authorization(config), serverId).also {
                it.ensureRootDirectory()
            }
        }
    }

    fun getDefaultBookWebDav(): RemoteBookWebDav? = AppWebDav.defaultBookWebDav

    suspend fun loadBooks(remoteManager: RemoteBookManager, path: String?): List<RemoteBook> {
        return remoteManager.getRemoteBookList(path ?: remoteManager.rootBookUrl)
    }

    suspend fun downloadBook(remoteManager: RemoteBookManager, remoteBook: RemoteBook) =
        remoteManager.downloadRemoteBook(remoteBook)

    private fun archiveUrl(remoteManager: RemoteBookManager, remoteBook: RemoteBook): String {
        return CustomUrl(remoteBook.path)
            .putAttribute("serverID", remoteManager.serverID)
            .toString()
    }

    suspend fun isComicArchive(remoteManager: RemoteBookManager, remoteBook: RemoteBook): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = archiveUrl(remoteManager, remoteBook)
                RemoteArchiveReader.listEntries(url).any { it.matches(AppPattern.imageFileRegex) }
            }.onFailure {
                AppLog.put("检查远程漫画压缩包失败: ${remoteBook.filename}", it)
            }.getOrDefault(false)
        }

    /**
     * 远程 ZIP 漫画免下载加入书架：生成占位记录，真实 zip 地址保存在 origin 的 webDavTag 后。
     */
    suspend fun addRemoteArchiveDirect(remoteManager: RemoteBookManager, remoteBook: RemoteBook): Book =
        withContext(Dispatchers.IO) {
            val archiveUrl = archiveUrl(remoteManager, remoteBook)
            val entries = RemoteArchiveReader.listEntries(archiveUrl)
            if (entries.none { it.matches(AppPattern.imageFileRegex) }) {
                throw NoStackTraceException("压缩包内没有图片")
            }
            val origin = BookType.webDavTag + archiveUrl
            val remoteUrl = origin.substringAfter(BookType.webDavTag)
            val placeholder = LocalBook.REMOTE_PLACEHOLDER_PREFIX + MD5Utils.md5Encode16(remoteBook.path)
            val existing = appDb.bookDao.getBook(placeholder)
            if (existing != null) {
                existing.origin = origin
                existing.originName = remoteBook.filename
                existing.tocUrl = remoteUrl
                existing.addType(BookType.local, BookType.archive, BookType.image)
                existing.latestChapterTime = remoteBook.lastModify.takeIf { it > 0L }
                    ?: System.currentTimeMillis()
                existing.save()
                return@withContext existing
            }
            val nameAuthor = LocalBook.analyzeNameAuthor(remoteBook.filename)
            val book = Book(
                type = BookType.local or BookType.archive or BookType.image,
                bookUrl = placeholder,
                tocUrl = remoteUrl,
                origin = origin,
                originName = remoteBook.filename,
                name = nameAuthor.first,
                author = nameAuthor.second,
                latestChapterTitle = nameAuthor.first,
                latestChapterTime = remoteBook.lastModify.takeIf { it > 0L } ?: System.currentTimeMillis(),
                durChapterTitle = nameAuthor.first,
                order = appDb.bookDao.minOrder - 1,
            )
            book.upKind()
            book.save()
            book
        }

    suspend fun importRemoteBookToShelf(
        remoteManager: RemoteBookManager,
        remoteBook: RemoteBook
    ): Book? {
        val downloadBookUri = downloadBook(remoteManager, remoteBook)
        val books = LocalBook.importFiles(downloadBookUri)
        val book = books.firstOrNull()
        book?.apply {
            origin = BookType.webDavTag + CustomUrl(remoteBook.path)
                .putAttribute("serverID", remoteManager.serverID)
                .toString()
            save()
        }
        return book
    }

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    fun flowLocalBooks(): Flow<List<Book>> {
        return appDb.invalidationTrackerFlow("books")
            .onStart { emit(emptySet()) }
            .debounceSkippingFirst(SHELF_INVALIDATE_DEBOUNCE_MS)
            .mapLatest { appDb.bookDao.getLocal() }
    }

    fun flowServers(): Flow<List<Server>> = appDb.serverDao.observeAll()

    suspend fun getServer(id: Long): Server? = appDb.serverDao.get(id)

    suspend fun saveServer(server: Server) { appDb.serverDao.insert(server) }

    suspend fun deleteServer(server: Server) { appDb.serverDao.delete(server) }
}
