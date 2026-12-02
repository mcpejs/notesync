package io.github.mcpejs.notesync.document

import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.LocalDateTime

data class DocumentSummary(
    val id: Long,
    val title: String,
    val currentVersionId: Long?,
    val latestVersionNum: Int?,
    val updatedAt: LocalDateTime,
)

interface DocumentRepository : JpaRepository<Document, Long> {
    fun findByUserIdAndDeletedAtIsNull(userId: Long): List<Document>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from Document d where d.id = :id")
    fun findByIdForUpdate(id: Long): Document?

    @Query(
        """
        select new io.github.mcpejs.notesync.document.DocumentSummary(
            d.id, d.title, d.currentVersionId, v.num, d.updatedAt
        )
        from Document d
        left join DocumentVersion v on d.currentVersionId = v.id
        where d.user.id = :userId
          and d.deletedAt is null
        order by d.updatedAt desc, d.id desc
        """
    )
    fun findFirstPage(userId: Long, pageable: Pageable): List<DocumentSummary>

    @Query(
        """
        select new io.github.mcpejs.notesync.document.DocumentSummary(
            d.id, d.title, d.currentVersionId, v.num, d.updatedAt
        )
        from Document d
        left join DocumentVersion v on d.currentVersionId = v.id
        where d.user.id = :userId
          and d.deletedAt is null
          and (d.updatedAt < :cursorUpdatedAt or (d.updatedAt = :cursorUpdatedAt and d.id < :cursorId))
        order by d.updatedAt desc, d.id desc
        """
    )
    fun findNextPage(
        userId: Long,
        cursorUpdatedAt: LocalDateTime,
        cursorId: Long,
        pageable: Pageable,
    ): List<DocumentSummary>

    @Query(
        """
        select new io.github.mcpejs.notesync.document.DocumentSummary(
            d.id, d.title, d.currentVersionId, v.num, d.updatedAt
        )
        from Document d
        left join DocumentVersion v on d.currentVersionId = v.id
        where d.user.id = :userId
          and d.deletedAt is null
          and d.title like :pattern escape '\'
        order by d.updatedAt desc, d.id desc
        """
    )
    fun searchFirstPage(userId: Long, pattern: String, pageable: Pageable): List<DocumentSummary>

    @Query(
        """
        select new io.github.mcpejs.notesync.document.DocumentSummary(
            d.id, d.title, d.currentVersionId, v.num, d.updatedAt
        )
        from Document d
        left join DocumentVersion v on d.currentVersionId = v.id
        where d.user.id = :userId
          and d.deletedAt is null
          and d.title like :pattern escape '\'
          and (d.updatedAt < :cursorUpdatedAt or (d.updatedAt = :cursorUpdatedAt and d.id < :cursorId))
        order by d.updatedAt desc, d.id desc
        """
    )
    fun searchNextPage(
        userId: Long,
        pattern: String,
        cursorUpdatedAt: LocalDateTime,
        cursorId: Long,
        pageable: Pageable,
    ): List<DocumentSummary>
}
