package io.github.mcpejs.notesync.document

import io.github.mcpejs.notesync.common.CursorPageResponse
import io.github.mcpejs.notesync.common.InvalidQueryParamException
import io.github.mcpejs.notesync.common.normalizePageSize
import io.github.mcpejs.notesync.user.User
import io.github.mcpejs.notesync.user.UserService
import org.springframework.data.domain.PageRequest
import org.springframework.data.repository.findByIdOrNull

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.HexFormat

@Service
class DocumentService(
    private val documentRepository: DocumentRepository,
    private val userService: UserService,
    private val documentVersionRepository: DocumentVersionRepository,
    private val chunkRepository: ChunkRepository,
    private val versionChunkRepository: VersionChunkRepository
) {
    companion object{
        const val DEFAULT_TITLE = "제목없음"
        const val DEFAULT_COPY_TITLE_SUFFIX = "(충돌 사본)"
    }

    // 트랜잭션의 첫 쿼리로 불러야 한다. 먼저 읽은 문서나 스냅샷이 있으면 기다린 뒤에도 낡은 값을 본다
    private fun findOwnedForUpdate(documentId: Long, requesterId: Long): Document {
        userService.findByIdForUpdate(requesterId)
        val document=documentRepository.findByIdForUpdate(documentId) ?: throw DocumentNotFoundException(documentId)
        if(document.user.id != requesterId || document.deletedAt != null){
            throw DocumentNotFoundException(documentId)
        }
        return document
    }

    private fun conflictCopyOf(copyVersion: DocumentVersion, originalDocument: Document) = ConflictCopyCreatedException(
        copyVersion.document.id!!,
        copyVersion.document.title,
        copyVersion.id!!,
        originalDocument.currentVersionId,
    )

    private fun nowSeconds(): LocalDateTime = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)

    fun create(userId: Long, title: String?, now: LocalDateTime = nowSeconds()): Document {
        val user = userService.findById(userId)
        val document = Document(
            if (title.isNullOrBlank()) DEFAULT_TITLE else title,
            user,
            createdAt = now,
            updatedAt = now,
        )
        return documentRepository.save(document)
    }

    // 주인이 아니면 없는 문서와 똑같이 404 (존재 여부를 숨긴다)
    fun findById(documentId: Long, requesterId: Long): Document {
        val document = documentRepository.findByIdOrNull(documentId) ?: throw DocumentNotFoundException(documentId)
        val documentOwnerId = document.user.id
        if(documentOwnerId != requesterId || document.deletedAt != null) throw DocumentNotFoundException(documentId)
        return document
    }

    @Transactional
    fun rename(documentId: Long, requesterId: Long, title: String): Document {
        val document = findOwnedForUpdate(documentId, requesterId)
        document.title = title.trim()
        document.updatedAt = nowSeconds()
        return document
    }

    @Transactional
    fun delete(documentId: Long, requesterId: Long) {
        val document = findOwnedForUpdate(documentId, requesterId)
        document.deletedAt = nowSeconds()
    }

    fun findByUserId(userId: Long): List<Document> {
        userService.findById(userId)
        return documentRepository.findByUserIdAndDeletedAtIsNull(userId)
    }

    @Transactional(readOnly = true)
    fun findPageByUserId(
        userId: Long,
        query: String? = null,
        cursor: String? = null,
        size: Int? = null,
    ): CursorPageResponse<DocumentSummary> {
        val pageSize = normalizePageSize(size)
        val pageable = PageRequest.of(0, pageSize + 1)
        val trimmedQuery = query?.trim()?.takeIf { it.isNotEmpty() }
        val parsedCursor = cursor?.let { parseDocumentCursor(it) }

        val rows = when {
            trimmedQuery == null && parsedCursor == null ->
                documentRepository.findFirstPage(userId, pageable)
            trimmedQuery == null && parsedCursor != null ->
                documentRepository.findNextPage(userId, parsedCursor.first, parsedCursor.second, pageable)
            trimmedQuery != null && parsedCursor == null ->
                documentRepository.searchFirstPage(userId, toLikePattern(trimmedQuery), pageable)
            else ->
                documentRepository.searchNextPage(
                    userId,
                    toLikePattern(trimmedQuery!!),
                    parsedCursor!!.first,
                    parsedCursor.second,
                    pageable,
                )
        }

        return CursorPageResponse.of(rows, pageSize) { formatDocumentCursor(it.updatedAt, it.id) }
    }

    @Transactional(readOnly = true)
    fun findVersions(
        documentId: Long,
        requesterId: Long,
        cursor: String? = null,
        size: Int? = null,
    ): CursorPageResponse<VersionResponse> {
        findById(documentId, requesterId)
        val pageSize = normalizePageSize(size)
        val pageable = PageRequest.of(0, pageSize + 1)
        val beforeNum = cursor?.let { parseVersionCursor(it) }

        val versions = if (beforeNum == null) {
            documentVersionRepository.findByDocumentIdOrderByNumDesc(documentId, pageable)
        } else {
            documentVersionRepository.findByDocumentIdAndNumLessThanOrderByNumDesc(documentId, beforeNum, pageable)
        }

        val responses = versions.map { VersionResponse(it.id!!, documentId, it.num, it.createdAt) }
        return CursorPageResponse.of(responses, pageSize) { it.num.toString() }
    }

    private fun formatDocumentCursor(updatedAt: LocalDateTime, id: Long): String =
        "${updatedAt.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)}_$id"

    private fun parseDocumentCursor(cursor: String): Pair<LocalDateTime, Long> {
        val sep = cursor.lastIndexOf('_')
        if (sep <= 0 || sep == cursor.lastIndex) {
            throw InvalidQueryParamException("cursor 형식이 올바르지 않습니다")
        }
        val updatedAt = runCatching {
            LocalDateTime.parse(cursor.substring(0, sep), DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        }.getOrElse { throw InvalidQueryParamException("cursor 형식이 올바르지 않습니다") }
        val id = cursor.substring(sep + 1).toLongOrNull()
            ?: throw InvalidQueryParamException("cursor 형식이 올바르지 않습니다")
        return updatedAt to id
    }

    private fun parseVersionCursor(cursor: String): Int =
        cursor.toIntOrNull()?.takeIf { it > 0 }
            ?: throw InvalidQueryParamException("cursor 형식이 올바르지 않습니다")

    private fun toLikePattern(keyword: String): String {
        val escaped = keyword
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        return "%$escaped%"
    }

    fun findVersionContent(documentId: Long, versionId: Long, requesterId: Long): ByteArray {
        findById(documentId, requesterId)
        documentVersionRepository.findByIdAndDocumentId(versionId, documentId) ?: throw DocumentNotFoundException(documentId)

        val output= ByteArrayOutputStream()
        versionChunkRepository.findContentsInOrder(versionId).forEach { output.write(it) }
        return output.toByteArray()
    }

    @Transactional
    fun saveVersion(documentId: Long, baseVersionId: Long?, requestId: String, requesterId: Long, chunks: List<PreparedChunk>): DocumentVersion {
        val document = findOwnedForUpdate(documentId, requesterId)

        val existDocumentVersion = documentVersionRepository.findByClientRequestId(requestId)
        if(existDocumentVersion != null) {
//            권한 없음
            if(existDocumentVersion.document.user.id != requesterId)
                throw DocumentNotFoundException(documentId)
//            문서는 있지만 사본임
            if(existDocumentVersion.document.id != documentId)
                throw conflictCopyOf(existDocumentVersion, document)

            return existDocumentVersion
        }

        if(document.currentVersionId != baseVersionId){
            throw VersionConflictException()
        }

        val latestVersionNum = documentVersionRepository.findTopByDocumentIdOrderByNumDesc(documentId)?.num ?: 0
        val nextVersionNum = latestVersionNum + 1

        val now = nowSeconds()
        val documentVersion = documentVersionRepository.save(DocumentVersion(document, nextVersionNum, requestId, now))
        document.currentVersionId = documentVersion.id
        document.updatedAt = now
        saveVersionChunks(documentVersion, document.user, chunks)
        return documentVersion
    }

    @Transactional
    fun createConflictCopy(documentId: Long, requestId: String, requesterId: Long, chunks: List<PreparedChunk>): ConflictCopyCreatedException {
        val originalDocument = findOwnedForUpdate(documentId, requesterId)

//        같은 키가 동시에 와서 잠금을 기다리는 사이 사본이 이미 만들어졌을 수 있다
        val existCopyVersion = documentVersionRepository.findByClientRequestId(requestId)
        if(existCopyVersion != null) {
            if(existCopyVersion.document.user.id != requesterId)
                throw DocumentNotFoundException(documentId)
            return conflictCopyOf(existCopyVersion, originalDocument)
        }

        val now = nowSeconds()
        val copyTitle= originalDocument.title.take(100-DEFAULT_COPY_TITLE_SUFFIX.length) + DEFAULT_COPY_TITLE_SUFFIX
        val copyDocument=create(requesterId, copyTitle, now)

        val copyDocumentVersion = documentVersionRepository.save(DocumentVersion(copyDocument, 1, requestId, now))
        copyDocument.currentVersionId = copyDocumentVersion.id
        copyDocument.updatedAt = now
        saveVersionChunks(copyDocumentVersion, copyDocument.user, chunks)
        return ConflictCopyCreatedException(copyDocument.id!!, copyTitle, copyDocumentVersion.id!!, originalDocument.currentVersionId)
    }

    private fun saveVersionChunks(version: DocumentVersion, user: User, chunks: List<PreparedChunk>) {
        if(chunks.isEmpty()) return

        val byKey = mutableMapOf<String, Chunk>()
        val hashes=chunks.distinctBy { it.hashKey }.map { it.hash }
        for(chunk in chunkRepository.findByUserIdAndContentHashIn(user.id!!, hashes)) {
            byKey[HexFormat.of().formatHex(chunk.contentHash)] = chunk
        }
        chunks.forEachIndexed { pos, chunk ->
            val saved=byKey[chunk.hashKey]
                ?: chunkRepository.save(Chunk(user, chunk.hash, chunk.content))
                    .also { byKey[chunk.hashKey] = it }
            versionChunkRepository.save(VersionChunk(VersionChunkId(version.id!!, pos),saved))
        }
    }
}
