package io.github.mcpejs.notesync.auth

import io.github.mcpejs.notesync.document.DocumentSaveFacade
import io.github.mcpejs.notesync.document.DocumentService
import io.github.mcpejs.notesync.user.User
import io.github.mcpejs.notesync.user.UserService
import org.springframework.stereotype.Service
import java.util.UUID

// 원클릭 데모 로그인 시 방문자마다 격리된 임시 계정과 샘플 노트를 생성한다
@Service
class DemoService(
    private val userService: UserService,
    private val documentService: DocumentService,
    private val documentSaveFacade: DocumentSaveFacade,
) {
    fun createDemoAccount(): User {
        val tag = UUID.randomUUID().toString().substring(0, 8)
        val user = userService.create(
            name = "체험 사용자",
            email = "demo-$tag@demo.notesync.local",
            password = UUID.randomUUID().toString(),
        )
        val userId = user.id!!

        val guide = documentService.create(userId, "노트싱크 사용 가이드")
        val v1 = save(
            guide.id!!,
            null,
            userId,
            """
            # 노트싱크에 오신 것을 환영합니다

            이 계정은 방금 생성된 격리된 체험 계정입니다.
            편집, 검색, 버전 히스토리, 충돌 사본 시연을 자유롭게 눌러 볼 수 있습니다.
            """.trimIndent(),
        )
        save(
            guide.id!!,
            v1.id,
            userId,
            """
            # 노트싱크에 오신 것을 환영합니다

            이 계정은 방금 생성된 격리된 체험 계정입니다.
            편집, 검색, 버전 히스토리, 충돌 사본 시연을 자유롭게 눌러 볼 수 있습니다.

            ## 주요 체험 포인트
            - **버전 히스토리:** 오른쪽 히스토리에서 v1을 열어 내용을 확인하고 복원할 수 있습니다.
            - **충돌 사본 시연:** 상단의 "동시 수정 충돌 시연" 버튼을 누르면 낡은 기준 버전으로 저장해 409 충돌 사본이 생성되는 과정을 바로 확인할 수 있습니다.
            """.trimIndent(),
        )

        val meeting = documentService.create(userId, "주간 회의록")
        save(
            meeting.id!!,
            null,
            userId,
            """
            # 주간 회의록

            ## 논의 사항
            1. 문서 목록 커서 페이징 및 복합 인덱스 적용 확인
            2. 동시 수정 충돌 시 409 충돌 사본 자동 보존 흐름 점검

            ## 다음 할 일
            - 제목 검색창에 "회의록"을 입력해 필터링 테스트
            """.trimIndent(),
        )

        val arch = documentService.create(userId, "아키텍처 메모")
        save(
            arch.id!!,
            null,
            userId,
            """
            # 핵심 설계 요약

            - **동시 수정 충돌:** 기준 버전이 다르면 덮어쓰지 않고 409와 함께 충돌 사본을 생성합니다.
            - **교착 방지:** 저장 경로에서 사용자 행 -> 문서 행 순으로 잠가 교착과 청크 UNIQUE 경합을 막습니다.
            - **문단 청크 중복 제거:** 빈 줄 기준 문단 SHA-256 해시로 사용자별 중복 저장을 줄입니다.
            - **조회 최적화:** updated_at 반정규화 + 복합 인덱스 + 커서 페이징 + LEFT JOIN DTO 프로젝션.
            """.trimIndent(),
        )

        return user
    }

    private fun save(documentId: Long, baseVersionId: Long?, userId: Long, content: String) =
        documentSaveFacade.save(
            documentId,
            baseVersionId,
            UUID.randomUUID().toString(),
            userId,
            content.toByteArray(),
        )
}
