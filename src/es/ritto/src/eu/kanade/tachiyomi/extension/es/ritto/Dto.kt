package eu.kanade.tachiyomi.extension.es.ritto

import keiyoushi.source.model.SChapter
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

// The work's structured data, printed in its page as JSON-LD
@Serializable
class JsonLdDto(
    val genre: List<String> = emptyList(),
    val author: List<JsonLdPersonDto> = emptyList(),
    val illustrator: List<JsonLdPersonDto> = emptyList(),
)

@Serializable
class JsonLdPersonDto(
    val name: String?,
)

// One row per chapter number, one version per scan, as streamed in the work page's data
@Serializable
class ChapterRowDto(
    private val numero: Double,
    private val etiqueta: String,
    private val titulo: String?,
    val versiones: List<ChapterVersionDto>,
) {
    fun toSChapters() = versiones.map { version ->
        SChapter(
            url = version.href,
            name = listOfNotNull(etiqueta, titulo).joinToString(" - ")
                .let { if (version.bloqueo != null) "🔒 $it" else it },
            scanlators = listOf(version.scan) + version.colaboradores,
            number = numero,
            dateUpload = Instant.tryParse(version.publicado),
        )
    }
}

@Serializable
class ChapterVersionDto(
    val href: String,
    val scan: String,
    @SerialName("con") val colaboradores: List<String>,
    @SerialName("iso") val publicado: String,
    val bloqueo: String?,
)

@Serializable
class FilterDataDto(
    val generos: List<FilterOptionDto>,
    val categorias: List<FilterOptionDto>,
    private val etiquetas: List<FilterOptionDto>,
) {
    // "Novela Original" lists only text novels
    fun labels() = etiquetas.filter { it.slug != "novela-original" }
}

@Serializable
class FilterOptionDto(
    val slug: String,
    private val nombre: String,
) {
    fun toOption() = nombre to slug
}
