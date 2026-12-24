package com.serverus.core

/** 일괄 이름 바꾸기 계산 */
object BatchRename {
    /** pattern 의 {n} 은 번호, {name} 은 원래 이름(확장자 제외) */
    fun number(names: List<String>, pattern: String, start: Int): List<String> {
        val width = (start + names.size - 1).toString().length
        return names.mapIndexed { i, n ->
            val dot = n.lastIndexOf('.').takeIf { it > 0 } ?: n.length
            val p = if ("{n}" in pattern || "{name}" in pattern) pattern else "$pattern {n}"
            p.replace("{n}", (start + i).toString().padStart(width, '0')).replace("{name}", n.substring(0, dot)) + n.substring(dot)
        }
    }

    fun replace(names: List<String>, find: String, with: String) = if (find.isEmpty()) names else names.map { it.replace(find, with) }

    /** 문제가 없으면 null. others 는 같은 폴더에서 고르지 않은 이름들. */
    fun problem(new: List<String>, others: Collection<String>): String? {
        new.firstOrNull { it.isBlank() || it == "." || it == ".." || it.any { c -> c in "/\\:*?\"<>|" || c.code < 32 } }?.let { return "쓸 수 없는 이름: $it" }
        val low = new.map { it.lowercase() }
        if (low.toSet().size != low.size) return "바꾼 이름끼리 겹칩니다"
        val o = others.mapTo(HashSet()) { it.lowercase() }
        return new.firstOrNull { it.lowercase() in o }?.let { "이미 있는 이름: $it" }
    }
}
