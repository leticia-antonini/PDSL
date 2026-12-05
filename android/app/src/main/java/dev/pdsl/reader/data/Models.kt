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
    /** Filtros e ordenações aceitos em `/catalog/search` (SPEC 2 e 4.3). Novo na 0.2. */
    val search: SearchInfo? = null,
    val limits: Limits? = null,
)

@Serializable
data class SearchInfo(val filters: List<String> = emptyList(), val sort: List<String> = emptyList())

@Serializable
data class Limits(val pageSize: Int? = null, val annotationNote: Int? = null, val annotationText: Int? = null)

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
data class PageInfo(val size: Int? = null, val next: String? = null, val total: Int? = null)

@Serializable
data class Contributor(val name: String, val role: String? = null)

@Serializable
data class SeriesInfo(val id: String? = null, val name: String, val position: Double? = null)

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
    /** Horário do servidor a usar como próximo `since` (SPEC 4.2.1). Novo na 0.2. */
    val until: String? = null,
    val page: PageInfo? = null,
)

// ---------------------------------------------------------------- Séries (SPEC 4.9)

/** Série completa, de `GET /series` e `GET /series/{id}`. */
@Serializable
data class Series(
    val id: String,
    val name: String,
    val description: String? = null,
    val authors: List<Contributor> = emptyList(),
    val language: String? = null,
    /** `ongoing`, `completed`, `hiatus` ou `cancelled`. */
    val status: String? = null,
    val totalVolumes: Int? = null,
    val publicationCount: Int? = null,
    val identifiers: List<Identifier> = emptyList(),
    val cover: Cover? = null,
    val addedAt: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class SeriesPage(val series: List<Series> = emptyList(), val page: PageInfo? = null)

// ---------------------------------------------------------------- Mudanças no catálogo (SPEC 4.11)

@Serializable
data class NewPart(val fileId: String, val mediaType: String? = null, val part: PartInfo? = null)

@Serializable
data class CatalogChange(
    val id: String,
    val at: String? = null,
    /** `publication.added`, `publication.updated` ou `publication.removed`. */
    val type: String,
    val publication: Publication? = null,
    val fields: List<String> = emptyList(),
    val newParts: List<NewPart> = emptyList(),
    val publicationId: String? = null,
) {
    val targetId: String? get() = publication?.id ?: publicationId

    companion object {
        const val ADDED = "publication.added"
        const val UPDATED = "publication.updated"
        const val REMOVED = "publication.removed"
    }
}

@Serializable
data class ChangesPage(
    val changes: List<CatalogChange> = emptyList(),
    val until: String? = null,
    val page: PageInfo? = null,
)

// ---------------------------------------------------------------- Anotações (SPEC 7)

/** Região de uma página, em frações de 0 a 1 da largura/altura (SPEC 7.2). */
@Serializable
data class Rect(val x: Double, val y: Double, val w: Double, val h: Double)

@Serializable
data class Annotation(
    val id: String,
    val publicationId: String,
    val kind: String,
    val createdAt: String,
    val updatedAt: String,
    val fileId: String? = null,
    val fileSha256: String? = null,
    val locator: Locator? = null,
    val end: Locator? = null,
    val rects: List<Rect>? = null,
    val color: String? = null,
    val style: String? = null,
    val note: String? = null,
    val deleted: Boolean = false,
    val deviceId: String? = null,
    val receivedAt: String? = null,
) {
    companion object {
        const val BOOKMARK = "bookmark"
        const val HIGHLIGHT = "highlight"
        const val NOTE = "note"

        val COLORS = listOf("yellow", "green", "blue", "pink", "purple", "orange")
    }
}

@Serializable
data class AnnotationPage(
    val annotations: List<Annotation> = emptyList(),
    val until: String? = null,
    val page: PageInfo? = null,
)

/** Problem Details (SPEC 10). */
@Serializable
data class Problem(
    val type: String? = null,
    val title: String? = null,
    val status: Int? = null,
    val detail: String? = null,
    val current: JsonObject? = null,
)
