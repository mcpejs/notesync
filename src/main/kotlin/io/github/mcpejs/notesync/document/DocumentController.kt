package io.github.mcpejs.notesync.document

import io.github.mcpejs.notesync.common.CursorPageResponse
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import java.time.LocalDateTime
import java.util.UUID

data class CreateDocumentRequest(
    @Size(max = 100, message = "제목은 100자 이하여야 합니다")
    val title: String? = null,
)

data class UpdateDocumentRequest(
    @NotBlank(message = "제목은 비어 있을 수 없습니다")
    @Size(max = 100, message = "제목은 100자 이하여야 합니다")
    val title: String,
)

data class DocumentResponse(
    val id: Long,
    val title: String,
    val currentVersionId: Long? = null,
    val updatedAt: LocalDateTime,
) {
    companion object {
        fun from(doc: Document) = DocumentResponse(doc.id!!, doc.title, doc.currentVersionId, doc.updatedAt)
    }
}

data class SaveVersionRequest(
    val baseVersionId: Long? = null,
    val content: String,
)

data class VersionResponse(
    val id: Long,
    val documentId: Long,
    val num: Int,
    val createdAt: LocalDateTime,
) {
    companion object {
        fun from(version: DocumentVersion) =
            VersionResponse(version.id!!, version.document.id!!, version.num, version.createdAt)
    }
}

data class VersionContentResponse(
    val documentId: Long,
    val versionId: Long,
    val content: String,
)

@RestController
@RequestMapping("/documents")
class DocumentController(
    private val documentService: DocumentService,
    private val documentSaveFacade: DocumentSaveFacade,
) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(
        @Valid
        @RequestBody request: CreateDocumentRequest,
        @RequestAttribute userId: Long,
    ): DocumentResponse = DocumentResponse.from(documentService.create(userId, request.title))

    @GetMapping("/{id}")
    fun get(
        @PathVariable id: Long,
        @RequestAttribute userId: Long,
    ): DocumentResponse = DocumentResponse.from(documentService.findById(id, userId))

    @PatchMapping("/{id}")
    fun rename(
        @PathVariable id: Long,
        @Valid @RequestBody request: UpdateDocumentRequest,
        @RequestAttribute userId: Long,
    ): DocumentResponse = DocumentResponse.from(documentService.rename(id, userId, request.title))

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(
        @PathVariable id: Long,
        @RequestAttribute userId: Long,
    ) = documentService.delete(id, userId)

    @GetMapping
    fun list(
        @RequestAttribute userId: Long,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) size: Int?,
    ): CursorPageResponse<DocumentSummary> = documentService.findPageByUserId(userId, q, cursor, size)

    @GetMapping("/{id}/versions")
    fun listVersions(
        @PathVariable id: Long,
        @RequestAttribute userId: Long,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) size: Int?,
    ): CursorPageResponse<VersionResponse> = documentService.findVersions(id, userId, cursor, size)

    // 키를 UUID로 받아서 형식이 틀리면 400, CHAR(36)을 넘는 값은 DB까지 가지 않는다
    @PostMapping("/{id}/versions")
    @ResponseStatus(HttpStatus.CREATED)
    fun saveVersion(
        @PathVariable id: Long,
        @RequestHeader("Idempotency-Key") requestId: UUID,
        @RequestBody request: SaveVersionRequest,
        @RequestAttribute userId: Long,
    ): VersionResponse = VersionResponse.from(
        documentSaveFacade.save(id, request.baseVersionId, requestId.toString(), userId, request.content.toByteArray())
    )

    @GetMapping("/{id}/versions/{versionId}")
    fun getVersionContent(
        @PathVariable id: Long,
        @PathVariable versionId: Long,
        @RequestAttribute userId: Long,
    ): VersionContentResponse = VersionContentResponse(
        id,
        versionId,
        String(documentService.findVersionContent(id, versionId, userId))
    )
}
