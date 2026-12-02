package io.github.mcpejs.notesync.document

import com.jayway.jsonpath.JsonPath
import io.github.mcpejs.notesync.auth.JwtProvider
import io.github.mcpejs.notesync.user.UserService
import jakarta.persistence.EntityManagerFactory
import org.hibernate.SessionFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.time.LocalDateTime
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DocumentQueryApiTest {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwtProvider: JwtProvider
    @Autowired lateinit var userService: UserService
    @Autowired lateinit var documentService: DocumentService
    @Autowired lateinit var documentSaveFacade: DocumentSaveFacade
    @Autowired lateinit var documentRepository: DocumentRepository
    @Autowired lateinit var documentVersionRepository: DocumentVersionRepository
    @Autowired lateinit var entityManagerFactory: EntityManagerFactory

    private fun newUserId(): Long =
        userService.create("tester", "test-${UUID.randomUUID()}@example.com", "password123").id!!

    private fun token(userId: Long) = "Bearer ${jwtProvider.createToken(userId)}"

    private fun save(documentId: Long, baseVersionId: Long?, userId: Long, content: String): DocumentVersion =
        documentSaveFacade.save(documentId, baseVersionId, UUID.randomUUID().toString(), userId, content.toByteArray())

    // ===== updated_at 반정규화 정합성 테스트 =====

    @Test
    fun updatedAtMatchesCreatedAtOnCreateAndMatchesLatestVersionOnSave() {
        val userId = newUserId()
        val past = LocalDateTime.of(2025, 1, 1, 12, 0, 0)
        val doc = documentService.create(userId, "정합성 문서", past)

        val reloadedBeforeSave = documentService.findById(doc.id!!, userId)
        assertEquals(past, reloadedBeforeSave.createdAt)
        assertEquals(past, reloadedBeforeSave.updatedAt)

        val v1 = save(doc.id!!, null, userId, "첫 버전")
        val reloadedAfterV1 = documentService.findById(doc.id!!, userId)
        assertEquals(past, reloadedAfterV1.createdAt)
        assertEquals(v1.createdAt, reloadedAfterV1.updatedAt)
        assertTrue(reloadedAfterV1.updatedAt.isAfter(past))
    }

    @Test
    fun conflictCopyUpdatesCopyTimestampWithoutChangingOriginalUpdatedAt() {
        val userId = newUserId()
        val doc = documentService.create(userId, "원본", LocalDateTime.of(2025, 1, 1, 0, 0, 0))
        val v1 = save(doc.id!!, null, userId, "v1")
        val v2 = save(doc.id!!, v1.id, userId, "v2")
        val originalUpdatedAtBeforeConflict = documentService.findById(doc.id!!, userId).updatedAt

        val conflict = try {
            save(doc.id!!, v1.id, userId, "충돌 내용")
            error("충돌이 나야 합니다")
        } catch (e: ConflictCopyCreatedException) {
            e
        }

        val originalAfter = documentService.findById(doc.id!!, userId)
        val copyDoc = documentService.findById(conflict.copyId, userId)
        val copyVer = documentVersionRepository.findByIdOrNull(conflict.copyVersionId)!!

        assertEquals(v2.createdAt, originalUpdatedAtBeforeConflict)
        assertEquals(originalUpdatedAtBeforeConflict, originalAfter.updatedAt)
        assertEquals(copyVer.createdAt, copyDoc.updatedAt)
        assertEquals(copyVer.createdAt, copyDoc.createdAt)
    }

    @Test
    fun editingOlderDocumentMovesItToTopOfList() {
        val userId = newUserId()
        val oldDoc = documentService.create(userId, "옛날 문서", LocalDateTime.of(2025, 1, 1, 10, 0, 0))
        val newerDoc = documentService.create(userId, "최근 문서", LocalDateTime.of(2025, 6, 1, 10, 0, 0))

        // 수정 전에는 newerDoc이 먼저
        val beforeIds = documentService.findPageByUserId(userId).items.map { it.id }
        assertEquals(listOf(newerDoc.id!!, oldDoc.id!!), beforeIds)

        // oldDoc에 새 버전 저장 -> updatedAt이 현재 시각으로 올라가 맨 위로 이동
        save(oldDoc.id!!, null, userId, "방금 수정")
        val afterPage = documentService.findPageByUserId(userId)
        assertEquals(listOf(oldDoc.id!!, newerDoc.id!!), afterPage.items.map { it.id })
        assertEquals(1, afterPage.items[0].latestVersionNum)
        assertNull(afterPage.items[1].latestVersionNum)
    }

    // ===== GET /documents 커서 페이징 + 검색 + 빈 문서 포함 =====

    @Test
    fun cursorPaginationTraversesAllDocumentsWithoutGapsEvenWithSameUpdatedAt() {
        val userId = newUserId()
        val sameTime = LocalDateTime.of(2025, 5, 1, 12, 0, 0)
        // 같은 초에 5개 + 다른 초에 2개 (버전 없는 빈 문서 포함)
        val createdIds = mutableListOf<Long>()
        repeat(5) { idx ->
            val doc = documentService.create(userId, "동일시각-$idx", sameTime)
            createdIds.add(doc.id!!)
        }
        val olderDoc = documentService.create(userId, "더 오래된 문서", sameTime.minusSeconds(10))
        val newestDoc = documentService.create(userId, "가장 최신 문서", sameTime.plusSeconds(10))
        val expectedOrder = listOf(newestDoc.id!!) + createdIds.reversed() + listOf(olderDoc.id!!)

        val collected = mutableListOf<Long>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            val result = mockMvc.get("/documents") {
                header("Authorization", token(userId))
                param("size", "2")
                if (cursor != null) param("cursor", cursor!!)
            }.andExpect {
                status { isOk() }
            }.andReturn().response.contentAsString

            val ids: List<Int> = JsonPath.read(result, "$.items[*].id")
            collected.addAll(ids.map { it.toLong() })
            val hasNext: Boolean = JsonPath.read(result, "$.hasNext")
            val nextCursor: String? = JsonPath.read(result, "$.nextCursor")
            pages++
            if (!hasNext) {
                assertNull(nextCursor)
                break
            }
            cursor = nextCursor
        }

        assertEquals(expectedOrder, collected)
        assertEquals(4, pages) // 7건, size=2 -> 2, 2, 2, 1
    }

    @Test
    fun searchFiltersByTitleWithLikeEscapingAndSupportsCursorPaging() {
        val userId = newUserId()
        val base = LocalDateTime.of(2025, 3, 1, 0, 0, 0)
        val m1 = documentService.create(userId, "회의록 1", base.plusSeconds(1))
        documentService.create(userId, "일반 노트", base.plusSeconds(2))
        val m2 = documentService.create(userId, "주간 회의록 2", base.plusSeconds(3))
        val m3 = documentService.create(userId, "긴급 회의록 3", base.plusSeconds(4))
        val percentDoc = documentService.create(userId, "할인 50% 정리", base.plusSeconds(5))

        // 검색 + 커서 페이징 (size=2 -> 2건 + 1건)
        val firstBody = mockMvc.get("/documents") {
            header("Authorization", token(userId))
            param("q", "회의록")
            param("size", "2")
        }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(2) }
            jsonPath("$.items[0].id") { value(m3.id!!) }
            jsonPath("$.items[1].id") { value(m2.id!!) }
            jsonPath("$.hasNext") { value(true) }
        }.andReturn().response.contentAsString

        val nextCursor: String = JsonPath.read(firstBody, "$.nextCursor")
        mockMvc.get("/documents") {
            header("Authorization", token(userId))
            param("q", "회의록")
            param("size", "2")
            param("cursor", nextCursor)
        }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].id") { value(m1.id!!) }
            jsonPath("$.hasNext") { value(false) }
        }

        // '%' 문자 검색 시 와일드카드가 아닌 리터럴 '%'로 매칭
        mockMvc.get("/documents") {
            header("Authorization", token(userId))
            param("q", "%")
        }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].id") { value(percentDoc.id!!) }
        }
    }

    @Test
    fun invalidDocumentListQueryParamsReturn400() {
        val userId = newUserId()
        mockMvc.get("/documents") {
            header("Authorization", token(userId))
            param("size", "0")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_INPUT") }
        }

        mockMvc.get("/documents") {
            header("Authorization", token(userId))
            param("size", "101")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_INPUT") }
        }

        mockMvc.get("/documents") {
            header("Authorization", token(userId))
            param("cursor", "broken-cursor")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_INPUT") }
        }
    }

    // ===== GET /documents/{id}/versions =====

    @Test
    fun listVersionsReturnsNewestFirstWithCursorPaginationAndHidesOthers() {
        val ownerId = newUserId()
        val otherId = newUserId()
        val doc = documentService.create(ownerId, "버전 히스토리")
        val v1 = save(doc.id!!, null, ownerId, "1")
        val v2 = save(doc.id!!, v1.id, ownerId, "2")
        val v3 = save(doc.id!!, v2.id, ownerId, "3")
        val v4 = save(doc.id!!, v3.id, ownerId, "4")
        val v5 = save(doc.id!!, v4.id, ownerId, "5")

        val page1 = mockMvc.get("/documents/${doc.id}/versions") {
            header("Authorization", token(ownerId))
            param("size", "2")
        }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(2) }
            jsonPath("$.items[0].num") { value(5) }
            jsonPath("$.items[0].id") { value(v5.id!!) }
            jsonPath("$.items[0].createdAt") { exists() }
            jsonPath("$.items[1].num") { value(4) }
            jsonPath("$.hasNext") { value(true) }
            jsonPath("$.nextCursor") { value("4") }
        }.andReturn().response.contentAsString

        val cursor1: String = JsonPath.read(page1, "$.nextCursor")
        val page2 = mockMvc.get("/documents/${doc.id}/versions") {
            header("Authorization", token(ownerId))
            param("size", "2")
            param("cursor", cursor1)
        }.andExpect {
            status { isOk() }
            jsonPath("$.items[0].num") { value(3) }
            jsonPath("$.items[1].num") { value(2) }
            jsonPath("$.hasNext") { value(true) }
            jsonPath("$.nextCursor") { value("2") }
        }.andReturn().response.contentAsString

        val cursor2: String = JsonPath.read(page2, "$.nextCursor")
        mockMvc.get("/documents/${doc.id}/versions") {
            header("Authorization", token(ownerId))
            param("size", "2")
            param("cursor", cursor2)
        }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].num") { value(1) }
            jsonPath("$.hasNext") { value(false) }
            jsonPath("$.nextCursor") { doesNotExist() }
        }

        // 남의 문서, 없는 문서는 404
        mockMvc.get("/documents/${doc.id}/versions") {
            header("Authorization", token(otherId))
        }.andExpect { status { isNotFound() } }

        mockMvc.get("/documents/99999999/versions") {
            header("Authorization", token(ownerId))
        }.andExpect { status { isNotFound() } }

        // 잘못된 커서 -> 400
        mockMvc.get("/documents/${doc.id}/versions") {
            header("Authorization", token(ownerId))
            param("cursor", "abc")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_INPUT") }
        }
    }

    @Test
    fun emptyDocumentHasEmptyVersionHistory() {
        val userId = newUserId()
        val emptyDoc = documentService.create(userId, "빈 문서")

        mockMvc.get("/documents/${emptyDoc.id}/versions") {
            header("Authorization", token(userId))
        }.andExpect {
            status { isOk() }
            jsonPath("$.items") { isEmpty() }
            jsonPath("$.hasNext") { value(false) }
        }
    }

    // ===== N+1 실측 검증 (Hibernate Statistics) =====

    @Test
    fun documentListProjectionExecutesSingleQueryInsteadOfNPlusOne() {
        val stats = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        val prevEnabled = stats.isStatisticsEnabled
        stats.isStatisticsEnabled = true
        try {
            for (n in listOf(20, 100)) {
                val userId = newUserId()
                repeat(n) { idx ->
                    val doc = documentService.create(userId, "N+1 테스트 $idx")
                    save(doc.id!!, null, userId, "내용 $idx")
                }

                // Before: 문서 목록(1회) + 각 문서의 최신 버전 개별 조회(N회) = N + 1회
                stats.clear()
                val startBefore = System.nanoTime()
                val docs = documentRepository.findByUserIdAndDeletedAtIsNull(userId)
                val beforeItems = docs.map { doc ->
                    val ver = doc.currentVersionId?.let { documentVersionRepository.findByIdOrNull(it) }
                    DocumentSummary(doc.id!!, doc.title, doc.currentVersionId, ver?.num, doc.updatedAt)
                }
                val beforeMs = (System.nanoTime() - startBefore) / 1_000_000.0
                val beforeQueries = stats.prepareStatementCount

                // After: LEFT JOIN DTO 프로젝션 = 1회
                stats.clear()
                val startAfter = System.nanoTime()
                val afterPage = documentService.findPageByUserId(userId, size = n)
                val afterMs = (System.nanoTime() - startAfter) / 1_000_000.0
                val afterQueries = stats.prepareStatementCount

                println(
                    "N+1 실측 (N=$n): Before=${beforeQueries}회 (${String.format("%.2f", beforeMs)}ms) " +
                        "-> After=${afterQueries}회 (${String.format("%.2f", afterMs)}ms)"
                )

                assertEquals(n, beforeItems.size)
                assertEquals(n, afterPage.items.size)
                assertFalse(afterPage.hasNext)
                assertEquals((n + 1).toLong(), beforeQueries)
                assertEquals(1L, afterQueries)
            }
        } finally {
            stats.isStatisticsEnabled = prevEnabled
        }
    }

    // ===== PATCH /documents/{id} 제목 수정 & DELETE /documents/{id} 소프트 삭제 =====

    @Test
    fun renameDocumentUpdatesTitleAndUpdatedAtAndRejectsInvalidOrOtherUser() {
        val ownerId = newUserId()
        val otherId = newUserId()
        val past = LocalDateTime.of(2025, 1, 1, 0, 0, 0)
        val doc = documentService.create(ownerId, "원래 제목", past)

        mockMvc.patch("/documents/${doc.id}") {
            header("Authorization", token(ownerId))
            contentType = MediaType.APPLICATION_JSON
            content = """{"title": "  바뀐 제목  "}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.title") { value("바뀐 제목") }
        }

        val reloaded = documentService.findById(doc.id!!, ownerId)
        assertEquals("바뀐 제목", reloaded.title)
        assertTrue(reloaded.updatedAt.isAfter(past))

        // 빈 제목 / 101자 -> 400
        mockMvc.patch("/documents/${doc.id}") {
            header("Authorization", token(ownerId))
            contentType = MediaType.APPLICATION_JSON
            content = """{"title": "   "}"""
        }.andExpect { status { isBadRequest() } }

        // 남의 문서 -> 404
        mockMvc.patch("/documents/${doc.id}") {
            header("Authorization", token(otherId))
            contentType = MediaType.APPLICATION_JSON
            content = """{"title": "해킹"}"""
        }.andExpect { status { isNotFound() } }
    }

    @Test
    fun softDeleteHidesDocumentFromListGetVersionsAndSave() {
        val ownerId = newUserId()
        val otherId = newUserId()
        val doc = documentService.create(ownerId, "지울 문서")
        val v1 = save(doc.id!!, null, ownerId, "내용")

        // 남의 문서 삭제 시도 -> 404
        mockMvc.delete("/documents/${doc.id}") {
            header("Authorization", token(otherId))
        }.andExpect { status { isNotFound() } }

        // 소유자 삭제 -> 204
        mockMvc.delete("/documents/${doc.id}") {
            header("Authorization", token(ownerId))
        }.andExpect { status { isNoContent() } }

        // 목록, 단건, 버전 목록, 버전 본문, 새 버전 저장, 재삭제 모두 차단
        mockMvc.get("/documents") {
            header("Authorization", token(ownerId))
        }.andExpect {
            status { isOk() }
            jsonPath("$.items") { isEmpty() }
        }

        mockMvc.get("/documents/${doc.id}") {
            header("Authorization", token(ownerId))
        }.andExpect { status { isNotFound() } }

        mockMvc.get("/documents/${doc.id}/versions") {
            header("Authorization", token(ownerId))
        }.andExpect { status { isNotFound() } }

        mockMvc.get("/documents/${doc.id}/versions/${v1.id}") {
            header("Authorization", token(ownerId))
        }.andExpect { status { isNotFound() } }

        mockMvc.post("/documents/${doc.id}/versions") {
            header("Authorization", token(ownerId))
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"baseVersionId": ${v1.id}, "content": "삭제 후 저장"}"""
        }.andExpect { status { isNotFound() } }

        mockMvc.delete("/documents/${doc.id}") {
            header("Authorization", token(ownerId))
        }.andExpect { status { isNotFound() } }
    }

    @Test
    fun demoLoginCreatesIsolatedAccountWithSampleNotes() {
        val res1 = mockMvc.post("/auth/demo")
            .andExpect {
                status { isOk() }
                jsonPath("$.accessToken") { exists() }
            }.andReturn().response.contentAsString
        val token1: String = JsonPath.read(res1, "$.accessToken")

        val res2 = mockMvc.post("/auth/demo")
            .andExpect { status { isOk() } }
            .andReturn().response.contentAsString
        val token2: String = JsonPath.read(res2, "$.accessToken")

        val me1 = mockMvc.get("/users/me") {
            header("Authorization", "Bearer $token1")
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString
        val me2 = mockMvc.get("/users/me") {
            header("Authorization", "Bearer $token2")
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString

        val id1: Int = JsonPath.read(me1, "$.id")
        val id2: Int = JsonPath.read(me2, "$.id")
        assertTrue(id1 != id2)

        mockMvc.get("/documents") {
            header("Authorization", "Bearer $token1")
        }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(3) }
        }
    }
}
