package eu.kanade.tachiyomi.extension.all.hentaipaw

import keiyoushi.source.model.SManga
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class MangaListPageDto(
    val page: Int,
    @SerialName("has_next_page") val hasNextPage: Boolean = false,
    val mangas: List<MangaDto> = emptyList(),
)

@Serializable
data class MangaDto(
    val id: Long,
    val title: String,
    val url: String = "",
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("cover_url") val coverUrl: String? = null,
    val artist: String? = null,
    val author: String? = null,
    val description: String? = null,
    val genre: List<String> = emptyList(),
    val status: Int = 2,
    @SerialName("date_upload") val dateUpload: Long = 0L,
    @SerialName("available_translations") val availableTranslations: List<String> = emptyList(),
) {
    fun toSManga(isDetails: Boolean = false, languageDisplayMode: String = "native"): SManga = SManga.create().apply {
        title = this@MangaDto.title
        url = "/api/manga/$id"
        val rawThumb = this@MangaDto.thumbnailUrl ?: this@MangaDto.coverUrl
        thumbnailUrl = when {
            rawThumb.isNullOrBlank() -> "https://cdn.imagedeliveries.com/$id/thumbnails/cover.webp"
            rawThumb.startsWith("/") -> "https://cdn.imagedeliveries.com$rawThumb"
            else -> rawThumb
        }
        artist = this@MangaDto.artist
        author = this@MangaDto.author
        description = if (languageDisplayMode == "native" || this@MangaDto.description == null) {
            this@MangaDto.description
        } else {
            this@MangaDto.description.lines().joinToString("\n") { line ->
                if (line.startsWith("Language: ")) {
                    val langs = line.removePrefix("Language: ")
                        .split(",")
                        .joinToString(", ") { formatLanguageName(it.trim(), languageDisplayMode) }
                    "Language: $langs"
                } else {
                    line
                }
            }
        }
        genres = if (languageDisplayMode == "native") {
            this@MangaDto.genre
        } else {
            this@MangaDto.genre.map { formatLanguageName(it, languageDisplayMode) }
        }
        // The API sends the app's own status codes
        status = when (this@MangaDto.status) {
            1 -> SManga.Status.ONGOING
            2 -> SManga.Status.COMPLETED
            3 -> SManga.Status.LICENSED
            4 -> SManga.Status.PUBLISHING_FINISHED
            5 -> SManga.Status.CANCELLED
            6 -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
        initialized = isDetails
    }
}

private fun formatLanguageName(raw: String, mode: String): String {
    if (mode == "native") return raw
    return when (raw.trim().lowercase()) {
        "日本語", "japanese", "jp", "ja" -> when (mode) {
            "fr" -> "Japonais"
            "en" -> "Japanese"
            "romanized" -> "Nihongo"
            else -> raw
        }
        "中文", "chinese", "cn", "zh" -> when (mode) {
            "fr" -> "Chinois"
            "en" -> "Chinese"
            "romanized" -> "Zhongwen"
            else -> raw
        }
        "한국어", "korean", "kr", "ko" -> when (mode) {
            "fr" -> "Coréen"
            "en" -> "Korean"
            "romanized" -> "Hangugeo"
            else -> raw
        }
        "русский", "russian", "ru" -> when (mode) {
            "fr" -> "Russe"
            "en" -> "Russian"
            "romanized" -> "Russkiy"
            else -> raw
        }
        "ไทย", "thai", "th" -> when (mode) {
            "fr" -> "Thaï"
            "en" -> "Thai"
            "romanized" -> "Phasa Thai"
            else -> raw
        }
        "tiếng việt", "vietnamese", "vi" -> when (mode) {
            "fr" -> "Vietnamien"
            "en" -> "Vietnamese"
            "romanized" -> "Tieng Viet"
            else -> raw
        }
        "english", "us", "en" -> when (mode) {
            "fr" -> "Anglais"
            "en" -> "English"
            "romanized" -> "English"
            else -> raw
        }
        "français", "french", "fr" -> when (mode) {
            "fr" -> "Français"
            "en" -> "French"
            "romanized" -> "Francais"
            else -> raw
        }
        "español", "spanish", "es" -> when (mode) {
            "fr" -> "Espagnol"
            "en" -> "Spanish"
            "romanized" -> "Espanol"
            else -> raw
        }
        "português", "portuguese", "pt" -> when (mode) {
            "fr" -> "Portugais"
            "en" -> "Portuguese"
            "romanized" -> "Portugues"
            else -> raw
        }
        "italiano", "italian", "it" -> when (mode) {
            "fr" -> "Italien"
            "en" -> "Italian"
            "romanized" -> "Italiano"
            else -> raw
        }
        "deutsch", "german", "de" -> when (mode) {
            "fr" -> "Allemand"
            "en" -> "German"
            "romanized" -> "Deutsch"
            else -> raw
        }
        else -> raw
    }
}

@Serializable
data class ChapterDto(
    val id: Long,
    val name: String = "Chapter 1",
    @SerialName("chapter_number") val chapterNumber: Float = 1.0f,
    val url: String = "",
    @SerialName("date_upload") val dateUpload: Long = 0L,
)

@Serializable
data class PageDto(
    val index: Int,
    val url: String = "",
    @SerialName("image_url") val imageUrl: String,
)

@Serializable
data class FilterItemDto(
    val id: Int,
    val name: String,
)

@Serializable
data class FilterOptionsDto(
    val tags: List<FilterItemDto> = emptyList(),
    val artists: List<FilterItemDto> = emptyList(),
    val characters: List<FilterItemDto> = emptyList(),
    val parodies: List<FilterItemDto> = emptyList(),
    val groups: List<FilterItemDto> = emptyList(),
    val languages: List<FilterItemDto> = emptyList(),
)
