package eu.kanade.tachiyomi.extension.es.kumanga

import keiyoushi.source.model.SChapter
import kotlinx.serialization.Serializable

@Serializable
class BookDto(
    val workExample: List<ChapterDto> = emptyList(),
)

@Serializable
class ChapterDto(
    private val name: String?,
    private val url: String,
) {
    fun toSChapter() = SChapter.create().apply {
        setUrlWithoutDomain(this@ChapterDto.url)
        name = buildString {
            append("Capítulo ", this@ChapterDto.url.substringAfterLast('/'))
            this@ChapterDto.name?.takeIf { it.isNotBlank() }?.let { append(": ", it) }
        }
    }
}

fun coverUrl(id: Int) = "https://static.kumanga.com/manga/${(id + 2499) / 2500}/$id.jpg"
