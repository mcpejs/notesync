package io.github.mcpejs.notesync.document

import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository

interface DocumentVersionRepository : JpaRepository<DocumentVersion, Long> {
    fun findByClientRequestId(clientRequestId: String): DocumentVersion?
    fun findTopByDocumentIdOrderByNumDesc(documentId: Long): DocumentVersion?
    fun findByIdAndDocumentId(id: Long, documentId: Long): DocumentVersion?
    fun findByDocumentIdOrderByNumDesc(documentId: Long, pageable: Pageable): List<DocumentVersion>
    fun findByDocumentIdAndNumLessThanOrderByNumDesc(
        documentId: Long,
        num: Int,
        pageable: Pageable,
    ): List<DocumentVersion>
}
