package eu.kanade.tachiyomi.extension.es.kumanga

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import kotlinx.serialization.Serializable

@Serializable
class SearchResponseDto(
    val contents: List<SearchMangaDto> = emptyList(),
    val totalContents: Int = 0,
)

@Serializable
class SearchMangaDto(
    private val id: Int,
    private val name: String,
    private val slug: String,
) {
    fun toSManga() = SManga.create().apply {
        url = "/manga/$id/$slug"
        title = name
        thumbnailUrl = coverUrl(id)
    }
}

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
