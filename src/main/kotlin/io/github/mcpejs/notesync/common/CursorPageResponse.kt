package io.github.mcpejs.notesync.common

const val DEFAULT_PAGE_SIZE = 20
const val MAX_PAGE_SIZE = 100

data class CursorPageResponse<T>(
    val items: List<T>,
    val nextCursor: String?,
    val hasNext: Boolean,
) {
    companion object {
        fun <T> of(rows: List<T>, size: Int, cursorOf: (T) -> String): CursorPageResponse<T> {
            val hasNext = rows.size > size
            val items = if (hasNext) rows.subList(0, size) else rows
            val nextCursor = if (hasNext) cursorOf(items.last()) else null
            return CursorPageResponse(items, nextCursor, hasNext)
        }
    }
}

fun normalizePageSize(size: Int?, defaultSize: Int = DEFAULT_PAGE_SIZE, maxSize: Int = MAX_PAGE_SIZE): Int {
    val resolved = size ?: defaultSize
    if (resolved !in 1..maxSize) {
        throw InvalidQueryParamException("size는 1 이상 ${maxSize} 이하여야 합니다")
    }
    return resolved
}
