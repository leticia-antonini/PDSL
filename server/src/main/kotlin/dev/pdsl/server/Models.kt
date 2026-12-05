package dev.pdsl.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// ---- Discovery (spec 2) ----

@Serializable
data class Discovery(
    val pdsl: String,
    val name: String?,
    val api: String,
    val auth: AuthInfo,
    val formats: List<String>,
    val features: List<String>,
    val search: SearchInfo? = null,
    val limits: Limits? = null,
)

@Serializable
data class SearchInfo(val filters: List<String>, val sort: List<String>)

@Serializable
data class Limits(val pageSize: Int, val annotationNote: Int, val annotationText: Int)

@Serializable
data class AuthInfo(val methods: List<String>, val registration: String)

// ---- Accounts and sessions (spec 3) ----

@Serializable
data class CreateAccountRequest(val username: String? = null, val password: String? = null, val invite: String? = null)

@Serializable
data class AccountDto(val id: String, val username: String, val createdAt: String)

@Serializable
data class DeviceInfo(val name: String? = null, val client: String? = null)

@Serializable
data class CreateSessionRequest(val username: String? = null, val password: String? = null, val device: DeviceInfo? = null)

@Serializable
data class SessionCreated(val token: String, val deviceId: String, val expiresAt: String?)

@Serializable
data class DeviceDto(
    val deviceId: String,
    val name: String,
    val client: String?,
    val createdAt: String,
    val lastSeenAt: String,
    val expiresAt: String?,
    val current: Boolean,
)

@Serializable
data class DeviceList(val sessions: List<DeviceDto>)

// ---- Catalog (spec 4) ----

@Serializable
data class NavLink(val title: String, val href: String, val count: Int? = null)

@Serializable
data class PageInfo(val size: Int, val next: String?, val total: Int? = null)

@Serializable
data class Feed(
    val id: String,
    val title: String,
    val navigation: List<NavLink>,
    val publications: List<PublicationDto>,
    val page: PageInfo,
)

@Serializable
data class Author(val name: String, val role: String? = null)

@Serializable
data class SeriesDto(val id: String?, val name: String, val position: Double? = null)

@Serializable
data class Identifier(val scheme: String, val value: String)

@Serializable
data class CoverDto(val href: String, val thumbnail: String)

@Serializable
data class Chapter(val number: Double? = null, val title: String? = null, val page: Int? = null, val href: String? = null)

@Serializable
data class PartDto(val index: Int, val number: Double? = null, val title: String? = null)

@Serializable
data class FileDto(
    val id: String,
    val mediaType: String,
    val size: Long,
    val pages: Int?,
    val sha256: String,
    val href: String,
    val part: PartDto? = null,
    val chapters: List<Chapter>? = null,
)

@Serializable
data class PublicationDto(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val authors: List<Author> = emptyList(),
    val series: SeriesDto? = null,
    val language: String? = null,
    val publisher: String? = null,
    val published: String? = null,
    val description: String? = null,
    val subjects: List<String>? = null,
    val identifiers: List<Identifier>? = null,
    val addedAt: String,
    val updatedAt: String,
    val readingDirection: String,
    val layout: String,
    val cover: CoverDto?,
    val files: List<FileDto>,
)

// ---- Progress (spec 6) ----

@Serializable
data class ProgressDto(
    val publicationId: String,
    val fileId: String,
    val fileSha256: String? = null,
    val locator: JsonObject,
    val readAt: String,
    val deviceId: String,
    val receivedAt: String,
)

@Serializable
data class PutProgressRequest(
    val fileId: String? = null,
    val fileSha256: String? = null,
    val locator: JsonObject? = null,
    val readAt: String? = null,
)

@Serializable
data class ProgressDeletion(val publicationId: String, val deviceId: String, val deletedAt: String)

@Serializable
data class ProgressList(
    val progress: List<ProgressDto>,
    /** Server extension: progress deleted since `since`, so offline devices learn about "ler de novo". */
    val deleted: List<ProgressDeletion>,
    val until: String,
    val page: PageInfo,
)

@Serializable
data class SeriesFullDto(
    val id: String,
    val name: String,
    val description: String? = null,
    val authors: List<Author> = emptyList(),
    val language: String? = null,
    val status: String? = null,
    val totalVolumes: Int? = null,
    val publicationCount: Int,
    val identifiers: List<Identifier> = emptyList(),
    val cover: CoverDto? = null,
    val addedAt: String,
    val updatedAt: String,
)

@Serializable
data class SeriesList(val series: List<SeriesFullDto>, val page: PageInfo)

@Serializable
data class NewPart(val fileId: String, val mediaType: String, val part: PartDto)

@Serializable
data class ChangeDto(
    val id: String,
    val at: String,
    val type: String,
    val publication: PublicationDto? = null,
    val fields: List<String>? = null,
    val newParts: List<NewPart>? = null,
    val publicationId: String? = null,
)

@Serializable
data class ChangeList(val changes: List<ChangeDto>, val until: String, val page: PageInfo)

@Serializable
data class AnnotationList(val annotations: List<kotlinx.serialization.json.JsonObject>, val until: String? = null, val page: PageInfo)

object MediaTypes {
    const val EPUB = "application/epub+zip"
    const val PDF = "application/pdf"
    const val CBZ = "application/vnd.comicbook+zip"
    const val CBR = "application/vnd.comicbook-rar"
    val ALL = listOf(EPUB, PDF, CBZ, CBR)

    fun fromFileName(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        "epub" -> EPUB
        "pdf" -> PDF
        "cbz" -> CBZ
        "cbr" -> CBR
        else -> null
    }

    fun extension(mediaType: String) = when (mediaType) {
        EPUB -> "epub"
        PDF -> "pdf"
        CBZ -> "cbz"
        CBR -> "cbr"
        else -> "bin"
    }

    fun label(mediaType: String) = when (mediaType) {
        EPUB -> "EPUB"
        PDF -> "PDF"
        CBZ -> "CBZ"
        CBR -> "CBR"
        else -> mediaType
    }
}
