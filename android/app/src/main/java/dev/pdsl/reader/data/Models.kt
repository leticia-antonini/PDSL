package dev.pdsl.reader.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Documento de descoberta, `GET /.well-known/pdsl` (SPEC 2). */
@Serializable
data class Discovery(
    val pdsl: String,
    val name: String? = null,
    val api: String,
    val auth: AuthInfo,
    val formats: List<String> = emptyList(),
    val features: List<String> = emptyList(),
)

@Serializable
data class AuthInfo(
    val methods: List<String> = listOf("password"),
    val registration: String = "closed",
)

@Serializable
data class DeviceInfo(val name: String, val client: String)

@Serializable
data class LoginRequest(val username: String, val password: String, val device: DeviceInfo)

@Serializable
data class CreateAccountRequest(val username: String, val password: String, val invite: String? = null)

@Serializable
data class SessionResponse(val token: String, val deviceId: String, val expiresAt: String? = null)

/** Item de `GET /sessions` (SPEC 3.3). */
@Serializable
data class DeviceSession(
    val deviceId: String,
    val name: String? = null,
    val client: String? = null,
    val createdAt: String? = null,
    val lastSeenAt: String? = null,
    val expiresAt: String? = null,
    val current: Boolean = false,
)

// ---------------------------------------------------------------- Catálogo (SPEC 4)

@Serializable
data class Feed(
    val id: String? = null,
    val title: String = "",
    val navigation: List<NavLink> = emptyList(),
    val publications: List<Publication> = emptyList(),
    val page: PageInfo? = null,
)

@Serializable
data class NavLink(val title: String, val href: String, val count: Int? = null)

@Serializable
data class PageInfo(val size: Int? = null, val next: String? = null)

@Serializable
data class Contributor(val name: String, val role: String? = null)

@Serializable
data class SeriesInfo(val name: String, val position: Double? = null)

@Serializable
data class Identifier(val scheme: String, val value: String)

@Serializable
data class Cover(val href: String? = null, val thumbnail: String? = null)

@Serializable
data class Publication(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val authors: List<Contributor> = emptyList(),
    val series: SeriesInfo? = null,
    val language: String? = null,
    val publisher: String? = null,
    val published: String? = null,
    val description: String? = null,
    val subjects: List<String> = emptyList(),
    val identifiers: List<Identifier> = emptyList(),
    val addedAt: String? = null,
    val updatedAt: String? = null,
    val readingDirection: ReadingDirection = ReadingDirection.LTR,
    val layout: String? = null,
    val cover: Cover? = null,
    val files: List<PubFile> = emptyList(),
)

@Serializable
enum class ReadingDirection {
    @SerialName("ltr") LTR,
    @SerialName("rtl") RTL,
    @SerialName("ttb") TTB,
}

@Serializable
data class PubFile(
    val id: String,
    val mediaType: String,
    val size: Long? = null,
    val pages: Int? = null,
    val sha256: String? = null,
    val href: String,
    val part: PartInfo? = null,
    val chapters: List<Chapter> = emptyList(),
)

@Serializable
data class PartInfo(val index: Int, val number: Double? = null, val title: String? = null)

@Serializable
data class Chapter(
    val number: Double? = null,
    val title: String? = null,
    val page: Int? = null,
    val href: String? = null,
)

object MediaTypes {
    const val EPUB = "application/epub+zip"
    const val PDF = "application/pdf"
    const val CBZ = "application/vnd.comicbook+zip"
    const val CBR = "application/vnd.comicbook-rar"

    val supported = setOf(EPUB, PDF, CBZ, CBR)

    fun label(mediaType: String) = when (mediaType) {
        EPUB -> "EPUB"
        PDF -> "PDF"
        CBZ -> "CBZ"
        CBR -> "CBR"
        else -> mediaType.substringAfterLast('/').uppercase()
    }

    fun extension(mediaType: String) = when (mediaType) {
        EPUB -> "epub"
        PDF -> "pdf"
        CBZ -> "cbz"
        CBR -> "cbr"
        else -> "bin"
    }

    fun isPaged(mediaType: String) = mediaType == PDF || mediaType == CBZ || mediaType == CBR
}

// ---------------------------------------------------------------- Progresso (SPEC 6)

@Serializable
data class TextContext(val before: String? = null, val highlight: String? = null, val after: String? = null)

/**
 * Localizador (SPEC 6.2). Um único tipo cobre `epub` e `page`; os campos que não
 * se aplicam ao tipo ficam nulos e não são serializados.
 */
@Serializable
data class Locator(
    val type: String,
    val progression: Double,
    // epub
    val href: String? = null,
    val chapterProgression: Double? = null,
    val cfi: String? = null,
    val text: TextContext? = null,
    // page
    val page: Int? = null,
    val pages: Int? = null,
    val pageProgression: Double? = null,
) {
    companion object {
        const val TYPE_EPUB = "epub"
        const val TYPE_PAGE = "page"
    }
}

/** Objeto de progresso (SPEC 6.3). */
@Serializable
data class Progress(
    val publicationId: String,
    val fileId: String,
    val fileSha256: String? = null,
    val locator: Locator,
    val readAt: String,
    val deviceId: String? = null,
    val receivedAt: String? = null,
)

/** Corpo do `PUT /progress/{publicationId}` (SPEC 6.4). */
@Serializable
data class ProgressUpdate(
    val fileId: String,
    val fileSha256: String? = null,
    val locator: Locator,
    val readAt: String,
)

@Serializable
data class DeletedProgress(val publicationId: String, val deviceId: String? = null, val deletedAt: String? = null)

@Serializable
data class ProgressPage(
    val progress: List<Progress> = emptyList(),
    val deleted: List<DeletedProgress> = emptyList(),
    val page: PageInfo? = null,
)

/** Problem Details (SPEC 8). */
@Serializable
data class Problem(
    val type: String? = null,
    val title: String? = null,
    val status: Int? = null,
    val detail: String? = null,
    val current: JsonObject? = null,
)
