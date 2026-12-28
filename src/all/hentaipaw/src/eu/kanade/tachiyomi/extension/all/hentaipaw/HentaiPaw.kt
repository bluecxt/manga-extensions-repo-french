package eu.kanade.tachiyomi.extension.all.hentaipaw

import android.content.SharedPreferences
import android.util.Log
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

@Source
class HentaiPaw(
    override val name: String,
    override val lang: String,
    baseUrl: String,
    override val id: Long,
) : KeiSource(),
    ConfigurableSource {

    override val baseUrl: String
        get() = apiUrl

    private val preferences by getPreferencesLazy()

    private val globalPrefs: SharedPreferences by lazy {
        applicationContext.getSharedPreferences("hentaipaw_global_prefs", 0)
    }

    private val apiUrl: String
        get() {
            cachedApiUrl?.let { return it }
            val global = globalPrefs.getString(API_URL_PREF, "")?.trim().orEmpty().removeSuffix("/")
            if (global.isNotEmpty()) {
                cachedApiUrl = global
                cachedApiHost = global.toHttpUrlOrNull()?.host
                return global
            }

            // Fallback: search source-specific preferences and migrate to global
            val fromSource = preferences.getString(API_URL_PREF, "")?.trim().orEmpty().removeSuffix("/")
            if (fromSource.isNotEmpty()) {
                Log.d(TAG, "[$lang] Migrating API URL from source pref to global: $fromSource")
                globalPrefs.edit().putString(API_URL_PREF, fromSource).apply()
                cachedApiUrl = fromSource
                cachedApiHost = fromSource.toHttpUrlOrNull()?.host
                return fromSource
            }
            return ""
        }

    private val apiHost: String?
        get() {
            if (cachedApiUrl == null) apiUrl
            return cachedApiHost
        }

    private val apiSecret: String
        get() {
            cachedApiSecret?.let { return it }
            val global = globalPrefs.getString(API_SECRET_PREF, "")?.trim().orEmpty()
            if (global.isNotEmpty()) {
                cachedApiSecret = global
                return global
            }

            // Fallback: search source-specific preferences and migrate to global
            val fromSource = preferences.getString(API_SECRET_PREF, "")?.trim().orEmpty()
            if (fromSource.isNotEmpty()) {
                Log.d(TAG, "[$lang] Migrating secret from source pref to global (len=${fromSource.length})")
                globalPrefs.edit().putString(API_SECRET_PREF, fromSource).apply()
                cachedApiSecret = fromSource
                return fromSource
            }
            return ""
        }

    private val languageDisplayMode: String
        get() = globalPrefs.getString(LANG_DISPLAY_PREF, "native") ?: "native"

    private val preferredTranslateLang: String
        get() = globalPrefs.getString(TRANSLATE_LANG_PREF, "")?.trim().orEmpty().lowercase()

    private val apiLang: String?
        get() = when (lang) {
            "en" -> "us"
            "fr" -> "fr"
            "ja" -> "jp"
            "zh" -> "cn"
            "es" -> "es"
            "ko" -> "kr"
            "pt" -> "pt"
            "ru" -> "ru"
            "it" -> "it"
            "de" -> "de"
            else -> null
        }

    private fun ensureConfigured() {
        val url = apiUrl
        if (url.isBlank()) {
            throw Exception("API URL not configured: this extension is designed to work with a self-hosted proxy, contact the developer for more info.")
        }
        val secret = apiSecret
        if (secret.isBlank()) {
            throw Exception("Missing API secret: please enter your 'API Secret Key' in the extension settings.")
        }
    }

    override fun Headers.Builder.configureHeaders(): Headers.Builder {
        add("Referer", "https://hentaipaw.com/")
        return this
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder {
        addInterceptor { chain ->
            val request = chain.request()
            val requestHost = request.url.host
            val currentApiHost = apiHost

            if (currentApiHost != null && requestHost == currentApiHost) {
                val secret = apiSecret
                Log.d(TAG, "[$lang] API request: ${request.method} ${request.url.encodedPath} (hasSecret=${secret.isNotBlank()})")
                if (secret.isBlank()) {
                    throw Exception("Missing API secret: please enter your 'API Secret Key' in the extension settings.")
                }
                val authenticatedRequest = request.newBuilder()
                    .header("X-Paw-Secret", secret)
                    .header("Authorization", "Bearer $secret")
                    .build()

                val response = chain.proceed(authenticatedRequest)
                Log.d(TAG, "[$lang] API response for ${request.url.encodedPath}: HTTP ${response.code}")
                if (response.code == 401) {
                    response.close()
                    throw Exception("Invalid API secret: verify your 'API Secret Key' in the extension settings.")
                }
                return@addInterceptor response
            }

            Log.d(TAG, "[$lang] Media request: ${request.url}")
            chain.proceed(request)
        }
        return this
    }

    private val jsonSerializer by lazy {
        kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }
    }

    init {
        loadCachedFilters()
        scope.launch {
            fetchPopularFiltersAsync()
        }
    }

    private fun loadCachedFilters() {
        if (inMemoryFilters != null && inMemoryFilters!!.tags.isNotEmpty()) return
        try {
            val raw = globalPrefs.getString(CACHED_FILTERS_PREF, null)
            if (!raw.isNullOrBlank()) {
                val parsed = jsonSerializer.decodeFromString<FilterOptionsDto>(raw)
                if (parsed.tags.isNotEmpty()) {
                    inMemoryFilters = parsed
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error loading cached filters: ${e.message}")
        }
    }

    private fun fetchPopularFiltersAsync(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val lastFetch = globalPrefs.getLong(FILTERS_LAST_FETCH_PREF, 0L)
        if (!force && inMemoryFilters != null && inMemoryFilters!!.tags.isNotEmpty() && (now - lastFetch) < 24 * 60 * 60 * 1000L) {
            return
        }

        val url = apiUrl
        if (url.isBlank()) return
        val secret = apiSecret

        if (!isFetchingFilters.compareAndSet(false, true)) return

        try {
            val req = okhttp3.Request.Builder()
                .url("$url/api/manga/filters/popular?limit=25")
                .apply {
                    if (secret.isNotBlank()) {
                        header("X-Paw-Secret", secret)
                        header("Authorization", "Bearer $secret")
                    }
                }
                .build()

            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body.string()
                    if (body.isNotBlank()) {
                        val parsed = jsonSerializer.decodeFromString<FilterOptionsDto>(body)
                        if (parsed.tags.isNotEmpty()) {
                            inMemoryFilters = parsed
                            globalPrefs.edit()
                                .putString(CACHED_FILTERS_PREF, body)
                                .putLong(FILTERS_LAST_FETCH_PREF, now)
                                .apply()
                            Log.d(TAG, "[$lang] Popular filters cache updated (tags=${parsed.tags.size})")
                        }
                    }
                } else {
                    Log.w(TAG, "[$lang] Popular filters fetch HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh popular filters in background: ${e.message}")
        } finally {
            isFetchingFilters.set(false)
        }
    }

    private fun getFilterOptionsSafe(): FilterOptionsDto {
        val current = inMemoryFilters
        if (current != null && current.tags.isNotEmpty()) return current
        loadCachedFilters()
        val loaded = inMemoryFilters
        return if (loaded != null && loaded.tags.isNotEmpty()) loaded else DEFAULT_FILTER_OPTIONS
    }

    // Popular Manga
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        ensureConfigured()
        val targetLang = apiLang
        val url = if (targetLang != null) {
            "$baseUrl/api/manga/popular?page=$page&lang=$targetLang"
        } else {
            "$baseUrl/api/manga/popular?page=$page"
        }
        val dto = client.get(url, Fetch.XHR).parseAs<MangaListPageDto>()
        val mode = languageDisplayMode
        return MangasPage(dto.mangas.map { it.toSManga(languageDisplayMode = mode) }, dto.hasNextPage)
    }

    // Latest Updates
    override suspend fun getLatestMangaList(page: Int): MangasPage {
        ensureConfigured()
        val targetLang = apiLang
        val url = if (targetLang != null) {
            "$baseUrl/api/manga/latest?page=$page&lang=$targetLang"
        } else {
            "$baseUrl/api/manga/latest?page=$page"
        }
        val dto = client.get(url, Fetch.XHR).parseAs<MangaListPageDto>()
        val mode = languageDisplayMode
        return MangasPage(dto.mangas.map { it.toSManga(languageDisplayMode = mode) }, dto.hasNextPage)
    }

    // Search Manga
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        ensureConfigured()
        val allFilters = buildList {
            filters.forEach { filter ->
                add(filter)
                if (filter is Filter.Group<*>) {
                    filter.state.forEach { child ->
                        if (child is Filter<*>) add(child)
                    }
                }
            }
        }

        val url = "$baseUrl/api/manga/search".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())

            if (query.isNotBlank()) {
                addQueryParameter("q", query.trim())
            }

            val tagInc = mutableListOf<String>()
            val tagExc = mutableListOf<String>()
            val artistInc = mutableListOf<String>()
            val artistExc = mutableListOf<String>()
            val charInc = mutableListOf<String>()
            val charExc = mutableListOf<String>()
            val parodyInc = mutableListOf<String>()
            val parodyExc = mutableListOf<String>()
            val groupInc = mutableListOf<String>()
            val groupExc = mutableListOf<String>()
            var multiLang: MultiLanguageFilter? = null
            var minPages: Int? = null
            var maxPages: Int? = null
            var downloadedOnly = false
            var translatedOnly = false
            var sortFilter: SortFilter? = null

            fun addCsv(target: MutableList<String>, raw: String) {
                if (raw.isEmpty()) return
                raw.splitToSequence(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { target.add(it) }
            }

            // Single pass over all filters (no reflection, no intermediate lists)
            for (filter in allFilters) {
                when (filter) {
                    is MultiLanguageFilter -> if (multiLang == null) multiLang = filter
                    is TagCheckBox -> if (filter.isIncluded()) {
                        tagInc.add(filter.id.toString())
                    } else if (filter.isExcluded()) {
                        tagExc.add(filter.id.toString())
                    }
                    is TagIncludeFilter -> addCsv(tagInc, filter.state.trim())
                    is TagExcludeFilter -> addCsv(tagExc, filter.state.trim())
                    is ArtistCheckBox -> if (filter.isIncluded()) {
                        artistInc.add(filter.id.toString())
                    } else if (filter.isExcluded()) {
                        artistExc.add(filter.id.toString())
                    }
                    is ArtistIncludeFilter -> addCsv(artistInc, filter.state.trim())
                    is ArtistExcludeFilter -> addCsv(artistExc, filter.state.trim())
                    is CharacterCheckBox -> if (filter.isIncluded()) {
                        charInc.add(filter.id.toString())
                    } else if (filter.isExcluded()) {
                        charExc.add(filter.id.toString())
                    }
                    is CharacterIncludeFilter -> addCsv(charInc, filter.state.trim())
                    is CharacterExcludeFilter -> addCsv(charExc, filter.state.trim())
                    is ParodyCheckBox -> if (filter.isIncluded()) {
                        parodyInc.add(filter.id.toString())
                    } else if (filter.isExcluded()) {
                        parodyExc.add(filter.id.toString())
                    }
                    is ParodyIncludeFilter -> addCsv(parodyInc, filter.state.trim())
                    is ParodyExcludeFilter -> addCsv(parodyExc, filter.state.trim())
                    is GroupCheckBox -> if (filter.isIncluded()) {
                        groupInc.add(filter.id.toString())
                    } else if (filter.isExcluded()) {
                        groupExc.add(filter.id.toString())
                    }
                    is GroupIncludeFilter -> addCsv(groupInc, filter.state.trim())
                    is GroupExcludeFilter -> addCsv(groupExc, filter.state.trim())
                    is MinPagesFilter -> if (minPages == null) minPages = filter.state.trim().toIntOrNull()
                    is MaxPagesFilter -> if (maxPages == null) maxPages = filter.state.trim().toIntOrNull()
                    is DownloadedOnlyFilter -> if (filter.state) downloadedOnly = true
                    is TranslatedOnlyFilter -> if (filter.state) translatedOnly = true
                    is SortFilter -> if (sortFilter == null) sortFilter = filter
                    else -> {}
                }
            }

            // Language filtering
            if (apiLang != null) {
                addQueryParameter("lang", apiLang!!)
            } else {
                val selectedLangs = multiLang?.state?.filter { it.state }?.map { it.code }.orEmpty()
                if (selectedLangs.isNotEmpty()) {
                    addQueryParameter("langs", selectedLangs.joinToString(","))
                }
            }

            if (tagInc.isNotEmpty()) addQueryParameter("tag", tagInc.distinct().joinToString(","))
            if (tagExc.isNotEmpty()) addQueryParameter("exclude_tag", tagExc.distinct().joinToString(","))
            if (artistInc.isNotEmpty()) addQueryParameter("artist", artistInc.distinct().joinToString(","))
            if (artistExc.isNotEmpty()) addQueryParameter("exclude_artist", artistExc.distinct().joinToString(","))
            if (charInc.isNotEmpty()) addQueryParameter("character", charInc.distinct().joinToString(","))
            if (charExc.isNotEmpty()) addQueryParameter("exclude_character", charExc.distinct().joinToString(","))
            if (parodyInc.isNotEmpty()) addQueryParameter("parody", parodyInc.distinct().joinToString(","))
            if (parodyExc.isNotEmpty()) addQueryParameter("exclude_parody", parodyExc.distinct().joinToString(","))
            if (groupInc.isNotEmpty()) addQueryParameter("group", groupInc.distinct().joinToString(","))
            if (groupExc.isNotEmpty()) addQueryParameter("exclude_group", groupExc.distinct().joinToString(","))

            minPages?.let { addQueryParameter("min_pages", it.toString()) }
            maxPages?.let { addQueryParameter("max_pages", it.toString()) }
            if (downloadedOnly) addQueryParameter("downloaded", "true")
            if (translatedOnly) addQueryParameter("translated", "true")

            // Sorting & Seed
            val sort = sortFilter?.selectedSort.orEmpty()
            if (sort.isNotEmpty()) {
                addQueryParameter("sort", sort)
                if (sort == "random") {
                    if (page == 1) {
                        currentSearchSeed = (System.currentTimeMillis() xor kotlin.random.Random.nextLong()) and 0x7FFFFFFF
                    }
                    addQueryParameter("seed", currentSearchSeed.toString())
                }
            }
        }.build()

        val dto = client.get(url.toString(), Fetch.XHR).parseAs<MangaListPageDto>()
        val mode = languageDisplayMode
        return MangasPage(dto.mangas.map { it.toSManga(languageDisplayMode = mode) }, dto.hasNextPage)
    }

    // Manga Details & Chapters Update
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        ensureConfigured()
        Log.d(TAG, "[$lang] fetchMangaUpdate for ${manga.url} (fetchDetails=$fetchDetails, fetchChapters=$fetchChapters)")
        val detailsUrl = if (apiLang != null) {
            "$baseUrl${manga.url}?lang=$apiLang"
        } else {
            "$baseUrl${manga.url}"
        }
        val fetchedDto = if (fetchDetails) {
            client.get(detailsUrl, Fetch.XHR).parseAs<MangaDto>()
        } else {
            null
        }
        val updatedManga = fetchedDto?.toSManga(isDetails = true, languageDisplayMode = languageDisplayMode) ?: manga

        val updatedChapters = if (fetchChapters) {
            val mangaId = manga.url.substringAfterLast("/").substringBefore("?")
            val baseDate = fetchedDto?.dateUpload?.takeIf { it > 0L }
                ?: chapters.firstOrNull()?.dateUpload
                ?: 0L
            val dtoForChapters = fetchedDto ?: try {
                client.get(detailsUrl, Fetch.XHR).parseAs<MangaDto>()
            } catch (_: Exception) {
                null
            }
            val prefLang = preferredTranslateLang
            val sortedTranslations = dtoForChapters?.availableTranslations.orEmpty()
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sortedBy { if (prefLang.isNotBlank() && it == prefLang) 0 else 1 }
            val translatedChapters = sortedTranslations.map { norm ->
                SChapter(
                    url = "/api/manga/$mangaId/pages?lang=$norm",
                    name = "Chapter 1",
                    number = 1.0,
                    scanlators = listOf(translateLangLabel(norm)),
                    dateUpload = baseDate,
                )
            }
            val originalChapter = SChapter(
                url = "/api/manga/$mangaId/pages",
                name = "Chapter 1",
                number = 1.0,
                scanlators = listOf("Original"),
                dateUpload = baseDate,
            )
            translatedChapters + originalChapter
        } else {
            chapters
        }

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun translateLangLabel(code: String): String = when (code) {
        "fr" -> "Français (AI)"
        "en" -> "English (AI)"
        "es" -> "Español (AI)"
        "de" -> "Deutsch (AI)"
        "it" -> "Italiano (AI)"
        "pt" -> "Português (AI)"
        "ru" -> "Русский (AI)"
        "jp", "ja" -> "日本語 (AI)"
        "cn", "zh" -> "中文 (AI)"
        "kr", "ko" -> "한국어 (AI)"
        else -> "${code.uppercase()} (AI)"
    }

    override fun getHomeUrl(): String {
        val currentApiUrl = apiUrl
        if (currentApiUrl.isNotBlank()) {
            val builder = "$currentApiUrl/api/manga/translate-ui".toHttpUrlOrNull()?.newBuilder()
            if (builder != null) {
                val prefLang = preferredTranslateLang
                if (prefLang.isNotBlank()) {
                    builder.addQueryParameter("lang", prefLang)
                }
                val secret = apiSecret
                if (secret.isNotBlank()) {
                    builder.addQueryParameter("secret", secret)
                }
                return builder.build().toString()
            }
        }
        return "https://hentaipaw.com"
    }

    override fun getMangaUrl(manga: SManga): String {
        val id = manga.url.substringAfterLast("/").substringBefore("?")
        val currentApiUrl = apiUrl
        if (currentApiUrl.isNotBlank()) {
            val builder = "$currentApiUrl/api/manga/$id/translate-ui".toHttpUrlOrNull()?.newBuilder()
            if (builder != null) {
                val prefLang = preferredTranslateLang
                if (prefLang.isNotBlank()) {
                    builder.addQueryParameter("lang", prefLang)
                }
                val secret = apiSecret
                if (secret.isNotBlank()) {
                    builder.addQueryParameter("secret", secret)
                }
                return builder.build().toString()
            }
        }
        return "https://hentaipaw.com/articles/$id"
    }

    override fun getChapterUrl(chapter: SChapter): String {
        val id = chapter.url.substringAfter("/api/manga/").substringBefore("/")
        return "https://hentaipaw.com/viewer?articleId=$id&page=1"
    }

    // Page List
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        ensureConfigured()
        val pages = client.get("$baseUrl${chapter.url}", Fetch.XHR).parseAs<List<PageDto>>()
        return pages.map { page ->
            val absoluteImageUrl = when {
                page.imageUrl.startsWith("http://") || page.imageUrl.startsWith("https://") -> page.imageUrl
                page.imageUrl.startsWith("/") -> "$baseUrl${page.imageUrl}"
                else -> "$baseUrl/${page.imageUrl}"
            }
            Page(page.index, "", absoluteImageUrl)
        }
    }

    override fun getImageRequest(page: Page): Request {
        val imageUrl = page.imageUrl ?: return super.getImageRequest(page)
        val fullUrl = when {
            imageUrl.startsWith("http://") || imageUrl.startsWith("https://") -> imageUrl
            imageUrl.startsWith("/") -> "$baseUrl$imageUrl"
            else -> "$baseUrl/$imageUrl"
        }

        val builder = Request.Builder().url(fullUrl)
        val requestHost = fullUrl.toHttpUrlOrNull()?.host
        val currentApiHost = apiHost

        if (currentApiHost != null && requestHost == currentApiHost) {
            val secret = apiSecret
            if (secret.isNotBlank()) {
                builder.header("X-Paw-Secret", secret)
                builder.header("Authorization", "Bearer $secret")
            }
        } else {
            builder.header("Referer", "https://hentaipaw.com/")
        }

        return builder.build()
    }

    // Filters UI
    override fun getFilterList(data: JsonElement?): FilterList {
        val opts = getFilterOptionsSafe()
        if (inMemoryFilters == null || inMemoryFilters?.tags?.isEmpty() == true) {
            scope.launch { fetchPopularFiltersAsync(force = true) }
        }

        val filters = mutableListOf<Filter<*>>()

        // 1. Languages ('all' source only)
        if (lang == "all") {
            filters.add(MultiLanguageFilter())
        }

        // 2. Sort
        filters.add(SortFilter())

        // 2b. Offline & translation filters
        filters.add(DownloadedOnlyFilter())
        filters.add(TranslatedOnlyFilter())

        // 3. Pages
        filters.add(PageFoldable())

        // 4. Tags
        filters.add(TagFoldable(opts.tags))

        // 5. Artists
        filters.add(ArtistFoldable(opts.artists))

        // 6. Characters
        filters.add(CharacterFoldable(opts.characters))

        // 7. Parodies
        filters.add(ParodyFoldable(opts.parodies))

        // 8. Groups
        filters.add(GroupFoldable(opts.groups))

        return FilterList(filters)
    }

    // Filter Models
    open class FoldableFilter(name: String, filters: List<Filter<*>>) : Filter.Group<Filter<*>>(name, filters)
    open class FacetTriState(name: String, val id: Int) : Filter.TriState(name)

    // Tags
    class TagCheckBox(name: String, id: Int) : FacetTriState(name, id)
    class TagIncludeFilter : Filter.Text("Include tag (+, ; separated)")
    class TagExcludeFilter : Filter.Text("Exclude tag (-, ; separated)")
    class TagFoldable(tags: List<FilterItemDto>) :
        FoldableFilter(
            "Tags",
            tags.map { TagCheckBox(it.name, it.id) } + listOf(TagIncludeFilter(), TagExcludeFilter()),
        )

    // Artists
    class ArtistCheckBox(name: String, id: Int) : FacetTriState(name, id)
    class ArtistIncludeFilter : Filter.Text("Include artist (+, ; separated)")
    class ArtistExcludeFilter : Filter.Text("Exclude artist (-, ; separated)")
    class ArtistFoldable(artists: List<FilterItemDto>) :
        FoldableFilter(
            "Artists",
            artists.map { ArtistCheckBox(it.name, it.id) } + listOf(ArtistIncludeFilter(), ArtistExcludeFilter()),
        )

    // Characters
    class CharacterCheckBox(name: String, id: Int) : FacetTriState(name, id)
    class CharacterIncludeFilter : Filter.Text("Include character (+, ; separated)")
    class CharacterExcludeFilter : Filter.Text("Exclude character (-, ; separated)")
    class CharacterFoldable(characters: List<FilterItemDto>) :
        FoldableFilter(
            "Characters",
            characters.map { CharacterCheckBox(it.name, it.id) } + listOf(CharacterIncludeFilter(), CharacterExcludeFilter()),
        )

    // Parodies
    class ParodyCheckBox(name: String, id: Int) : FacetTriState(name, id)
    class ParodyIncludeFilter : Filter.Text("Include parody (+, ; separated)")
    class ParodyExcludeFilter : Filter.Text("Exclude parody (-, ; separated)")
    class ParodyFoldable(parodies: List<FilterItemDto>) :
        FoldableFilter(
            "Parodies",
            parodies.map { ParodyCheckBox(it.name, it.id) } + listOf(ParodyIncludeFilter(), ParodyExcludeFilter()),
        )

    // Groups
    class GroupCheckBox(name: String, id: Int) : FacetTriState(name, id)
    class GroupIncludeFilter : Filter.Text("Include group (+, ; separated)")
    class GroupExcludeFilter : Filter.Text("Exclude group (-, ; separated)")
    class GroupFoldable(groups: List<FilterItemDto>) :
        FoldableFilter(
            "Groups",
            groups.map { GroupCheckBox(it.name, it.id) } + listOf(GroupIncludeFilter(), GroupExcludeFilter()),
        )

    // Pages
    class MinPagesFilter : Filter.Text("Minimum")
    class MaxPagesFilter : Filter.Text("Maximum")
    class PageFoldable :
        FoldableFilter(
            "Pages",
            listOf(MinPagesFilter(), MaxPagesFilter()),
        )

    class LanguageCheckBox(name: String, val code: String) : Filter.CheckBox(name)

    class MultiLanguageFilter :
        Filter.Group<LanguageCheckBox>(
            "Languages",
            LANGUAGES.map { LanguageCheckBox(it.first, it.second) },
        ) {
        companion object {
            private val LANGUAGES = listOf(
                Pair("English (US)", "us"),
                Pair("Japanese (JP)", "jp"),
                Pair("French (FR)", "fr"),
                Pair("Chinese (CN)", "cn"),
                Pair("Spanish (ES)", "es"),
                Pair("Korean (KR)", "kr"),
                Pair("Portuguese (PT)", "pt"),
                Pair("Russian (RU)", "ru"),
                Pair("Italian (IT)", "it"),
                Pair("German (DE)", "de"),
            )
        }
    }

    class DownloadedOnlyFilter : Filter.CheckBox("Downloaded only (Offline)")

    class TranslatedOnlyFilter : Filter.CheckBox("Translated only (AI)")

    class SortFilter :
        Filter.Select<String>(
            "Sort by",
            arrayOf("Latest", "Oldest", "Popular", "Most pages", "Fewest pages", "Random"),
        ) {
        val selectedSort: String
            get() = when (state) {
                1 -> "oldest"
                2 -> "popular"
                3 -> "pages"
                4 -> "pages_asc"
                5 -> "random"
                else -> ""
            }
    }

    // Preferences
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = API_URL_PREF
            title = "Paw Bridge API Address"
            summary = apiUrl.ifBlank { "Not configured" }
            dialogTitle = "Paw Bridge Server URL"
            dialogMessage = "Enter your Paw Bridge server URL (contact the developer for more info)"
            text = apiUrl
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                val newUrl = newValue.toString().trim().removeSuffix("/")
                Log.d(TAG, "[$lang] Setting new API URL: $newUrl")
                globalPrefs.edit().putString(API_URL_PREF, newUrl).apply()
                preferences.edit().putString(API_URL_PREF, newUrl).apply()
                cachedApiUrl = newUrl.ifEmpty { null }
                cachedApiHost = newUrl.takeIf { it.isNotEmpty() }?.toHttpUrlOrNull()?.host
                summary = newUrl.ifBlank { "Not configured" }
                if (newUrl.isNotBlank() && apiSecret.isNotBlank()) {
                    scope.launch { fetchPopularFiltersAsync(force = true) }
                }
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = API_SECRET_PREF
            title = "API Secret Key"
            summary = if (apiSecret.isNotBlank()) "••••••••" else "Not configured"
            dialogTitle = "Paw Bridge API Secret Key"
            text = apiSecret
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                val secret = newValue.toString().trim()
                Log.d(TAG, "[$lang] Setting new API secret (len=${secret.length})")
                globalPrefs.edit().putString(API_SECRET_PREF, secret).apply()
                preferences.edit().putString(API_SECRET_PREF, secret).apply()
                cachedApiSecret = secret.ifEmpty { null }
                summary = if (secret.isNotBlank()) "••••••••" else "Not configured"
                if (apiUrl.isNotBlank() && secret.isNotBlank()) {
                    scope.launch { fetchPopularFiltersAsync(force = true) }
                }
                true
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = LANG_DISPLAY_PREF
            title = "Language Names Display"
            entries = arrayOf(
                "Native (日本語, 中文, 한국어...)",
                "Français (Japonais, Chinois, Coréen...)",
                "English (Japanese, Chinese, Korean...)",
                "Romanized (Nihongo, Zhongwen, Hangugeo...)",
            )
            entryValues = arrayOf("native", "fr", "en", "romanized")
            setDefaultValue("native")
            value = languageDisplayMode
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val mode = newValue.toString()
                globalPrefs.edit().putString(LANG_DISPLAY_PREF, mode).apply()
                preferences.edit().putString(LANG_DISPLAY_PREF, mode).apply()
                true
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = TRANSLATE_LANG_PREF
            title = "Preferred Translation Language"
            entries = arrayOf(
                "Disabled",
                "Français (FR)",
                "English (EN)",
                "Español (ES)",
                "Deutsch (DE)",
            )
            entryValues = arrayOf("", "fr", "en", "es", "de")
            setDefaultValue("")
            value = preferredTranslateLang
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue.toString().trim().lowercase()
                globalPrefs.edit().putString(TRANSLATE_LANG_PREF, selected).apply()
                preferences.edit().putString(TRANSLATE_LANG_PREF, selected).apply()
                true
            }
        }.also(screen::addPreference)
    }

    companion object {
        private const val TAG = "HentaiPaw"
        private const val API_URL_PREF = "paw_api_url"
        private const val API_SECRET_PREF = "paw_api_secret"
        private const val LANG_DISPLAY_PREF = "paw_lang_display"
        private const val TRANSLATE_LANG_PREF = "paw_translate_lang"
        private const val CACHED_FILTERS_PREF = "hentaipaw_cached_filters_json"
        private const val FILTERS_LAST_FETCH_PREF = "hentaipaw_filters_last_fetch"

        private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

        @Volatile
        private var cachedApiUrl: String? = null

        @Volatile
        private var cachedApiHost: String? = null

        @Volatile
        private var cachedApiSecret: String? = null

        @Volatile
        private var inMemoryFilters: FilterOptionsDto? = null

        @Volatile
        private var currentSearchSeed: Long = 12345L

        private val isFetchingFilters = java.util.concurrent.atomic.AtomicBoolean(false)

        private val DEFAULT_FILTER_OPTIONS = FilterOptionsDto(
            tags = listOf(
                FilterItemDto(5744, "sole female"),
                FilterItemDto(186, "big breasts"),
                FilterItemDto(5745, "sole male"),
                FilterItemDto(4170, "nakadashi"),
                FilterItemDto(7497, "rough translation"),
                FilterItemDto(447, "blowjob"),
                FilterItemDto(5275, "schoolgirl uniform"),
                FilterItemDto(1400, "full color"),
                FilterItemDto(2577, "mosaic censorship"),
                FilterItemDto(752, "defloration"),
                FilterItemDto(12053, "dilf"),
                FilterItemDto(1581, "glasses"),
                FilterItemDto(5440, "shotacon"),
                FilterItemDto(10328, "aunt"),
                FilterItemDto(2496, "milf"),
                FilterItemDto(7268, "x-ray"),
                FilterItemDto(639, "collar"),
                FilterItemDto(80, "anal"),
                FilterItemDto(6296, "sweating"),
                FilterItemDto(730, "dark skin"),
                FilterItemDto(6005, "stockings"),
                FilterItemDto(2412, "masturbation"),
                FilterItemDto(1094, "femdom"),
                FilterItemDto(1836, "impregnation"),
                FilterItemDto(1033, "exhibitionism"),
            ),
            artists = listOf(
                FilterItemDto(4540, "dikk0"),
                FilterItemDto(45077, "kanamirubon"),
                FilterItemDto(40938, "shiroi yoru"),
                FilterItemDto(42398, "osuwaani"),
                FilterItemDto(40535, "eggutarto"),
                FilterItemDto(41618, "a-da-ko"),
                FilterItemDto(42749, "tanashi takashi"),
                FilterItemDto(44770, "matsubara toori"),
                FilterItemDto(44962, "yamashiro oki"),
                FilterItemDto(44510, "usukuchi"),
                FilterItemDto(45367, "m hakase"),
                FilterItemDto(30668, "yu-ji"),
                FilterItemDto(44096, "aoi oni"),
                FilterItemDto(40564, "inukai mofu"),
                FilterItemDto(45396, "gamarenji"),
                FilterItemDto(30496, "yoshikawa hideaki"),
                FilterItemDto(15992, "mimonel"),
                FilterItemDto(10369, "kageusu gokuto"),
                FilterItemDto(14645, "mahouya"),
                FilterItemDto(4882, "ebifurya"),
                FilterItemDto(26520, "takeda hiromitsu"),
                FilterItemDto(27041, "tatsuya"),
                FilterItemDto(14863, "mana"),
                FilterItemDto(39904, "sonao"),
                FilterItemDto(44372, "tefuru"),
            ),
            characters = listOf(
                FilterItemDto(19219, "sensei"),
                FilterItemDto(4699, "gudao"),
                FilterItemDto(25811, "kei tendou"),
                FilterItemDto(14871, "shirakami fubuki"),
                FilterItemDto(12479, "producer"),
                FilterItemDto(11195, "nami"),
                FilterItemDto(24008, "kisaki ryuuge"),
                FilterItemDto(21417, "wise"),
                FilterItemDto(19410, "rio tsukatsuki"),
                FilterItemDto(16144, "teitoku"),
                FilterItemDto(18061, "yuuka hayase"),
                FilterItemDto(25790, "cure arcana shadow"),
                FilterItemDto(18654, "mika misono"),
                FilterItemDto(11363, "naruto uzumaki"),
                FilterItemDto(1266, "asuna ichinose"),
                FilterItemDto(19183, "fern"),
                FilterItemDto(5648, "hoshimachi suisei"),
                FilterItemDto(19116, "noa ushio"),
                FilterItemDto(5395, "hina sorasaki"),
                FilterItemDto(24100, "nozomi tachibana"),
                FilterItemDto(567, "alice tendou"),
                FilterItemDto(14655, "shielder"),
                FilterItemDto(12896, "reimu hakurei"),
                FilterItemDto(11587, "nico robin"),
                FilterItemDto(4056, "france"),
            ),
            parodies = listOf(
                FilterItemDto(2807, "original"),
                FilterItemDto(443, "blue archive"),
                FilterItemDto(1584, "hololive"),
                FilterItemDto(1069, "fate grand order"),
                FilterItemDto(3802, "the idolmaster"),
                FilterItemDto(2954, "pokemon"),
                FilterItemDto(3955, "touhou project"),
                FilterItemDto(4552, "zenless zone zero"),
                FilterItemDto(1265, "genshin impact"),
                FilterItemDto(2668, "nijisanji"),
                FilterItemDto(1886, "kantai collection"),
                FilterItemDto(231, "arknights"),
                FilterItemDto(5260, "honkai star rail"),
                FilterItemDto(303, "azur lane"),
                FilterItemDto(2763, "one piece"),
                FilterItemDto(4049, "uma musume pretty derby"),
                FilterItemDto(2620, "naruto"),
                FilterItemDto(2586, "my hero academia"),
                FilterItemDto(4593, "goddess of victory nikke"),
                FilterItemDto(5749, "meitantei precure"),
                FilterItemDto(432, "bleach"),
                FilterItemDto(4588, "sousou no frieren"),
                FilterItemDto(2990, "princess connect"),
                FilterItemDto(295, "axis powers hetalia"),
                FilterItemDto(1784, "jujutsu kaisen"),
            ),
            groups = listOf(
                FilterItemDto(29882, "seisui bar"),
                FilterItemDto(16050, "yuujikouji"),
                FilterItemDto(11691, "rere"),
                FilterItemDto(22330, "misaki"),
                FilterItemDto(32479, "muru no honbako"),
                FilterItemDto(865, "fatalpulse"),
                FilterItemDto(6666, "squeeze candy heaven"),
                FilterItemDto(324, "naruho-dou"),
                FilterItemDto(25991, "owakari itadaketa darou ka"),
                FilterItemDto(26121, "hyoui lover"),
                FilterItemDto(12472, "amuai okashi seisakusho"),
                FilterItemDto(31116, "philia"),
                FilterItemDto(125, "karakishi youhei-dan"),
                FilterItemDto(8974, "nyuu koubou"),
                FilterItemDto(23618, "mofumofuen"),
                FilterItemDto(26339, "sakura no tomoru hie"),
                FilterItemDto(5868, "marked-two"),
                FilterItemDto(4586, "noraneko-no-tama"),
                FilterItemDto(21501, "hokyuun"),
                FilterItemDto(32168, "yama danchi"),
                FilterItemDto(15584, "pecan"),
                FilterItemDto(268, "nekomataya"),
                FilterItemDto(31879, "line out"),
                FilterItemDto(1074, "acid-head"),
                FilterItemDto(26656, "seika kairaku shoten"),
            ),
        )
    }
}
