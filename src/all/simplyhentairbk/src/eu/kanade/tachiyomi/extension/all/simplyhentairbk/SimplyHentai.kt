package eu.kanade.tachiyomi.extension.all.simplyhentairbk

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class SimplyHentai : KeiSource() {

    private val apiUrl = "https://api-v3.simply-hentai.com/v3"

    override suspend fun getPopularManga(page: Int): MangasPage = getListing(
        path = "/language/$languageSlug/page-$page",
    )

    override suspend fun getLatestUpdates(page: Int): MangasPage = getListing(
        path = "/language/$languageSlug/sort-newest/page-$page",
    )

    private suspend fun getListing(path: String): MangasPage {
        val document = client
            .get("$baseUrl$path")
            .asJsoup()

        val mangas = document
            .select("article.object-container.manga-container")
            .mapNotNull(::mangaFromElement)

        val hasNextPage = document.selectFirst("link[rel=next][href]") != null ||
            document.select("nav[data-testid=pagination] a[href]")
                .any { it.text().trim().equals("Next", ignoreCase = true) }

        return MangasPage(
            mangas = mangas,
            hasNextPage = hasNextPage,
        )
    }

    private fun mangaFromElement(element: Element): SManga? {
        val link = element.selectFirst("a.with-fade.content-link[href]")
            ?: return null

        val title = element
            .selectFirst("h3.title")
            ?.text()
            ?.trim()
            .orEmpty()

        if (title.isBlank()) return null

        val image = element.selectFirst("img")

        return SManga.create().apply {
            this.title = title
            setUrlWithoutDomain(link.attr("abs:href"))
            thumbnail_url = image?.imageUrl()
        }
    }

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        if (query.isBlank()) {
            return MangasPage(
                mangas = emptyList(),
                hasNextPage = false,
            )
        }

        val url = "$apiUrl/search/complex"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("filter[language][0]", languageName)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("query", query.trim())
            .build()

        val data = client
            .get(url)
            .parseAs<SearchResponseDto>()

        return MangasPage(
            mangas = data.data.map { it.toSManga() },
            hasNextPage = data.pagination.current < data.pagination.pages,
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val sourceHost = baseUrl.toHttpUrl().host
        if (url.host != sourceHost || url.pathSegments.size != 2) return null

        val document = client.get(url).asJsoup()
        if (document.selectFirst("a[href$=/all-pages]") == null) return null
        if (!document.matchesLanguage()) return null
        return document.toDetailManga(url.encodedPath)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) return SMangaUpdate(manga, chapters)

        val document = client.get(getMangaUrl(manga)).asJsoup()
        val chapterLink = document.selectFirst("a[href$=/all-pages]")
        val updatedManga = if (fetchDetails && chapterLink != null) {
            document.toDetailManga(manga.url)
        } else {
            manga
        }
        val updatedChapters = if (fetchChapters && chapterLink != null) {
            val chapterUrl = chapterLink.attr("href").substringBefore('?')
            val pageCount = Regex("\\d+").find(chapterLink.text())?.value?.toIntOrNull()
                ?: document.select("a[href*=/page/]").map { it.attr("href") }.distinct().size
            listOf(
                SChapter.create().apply {
                    url = chapterUrl
                    name = chapterName
                    chapter_number = 1f
                    scanlator = localizedPages(pageCount)
                    date_upload = document.uploadDate()
                },
            )
        } else {
            chapters
        }

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter)).asJsoup()
        val pages = document.select("a[href*=/page/] img[alt*=Page]")
            .mapNotNull { img ->
                val number = Regex("(?i)Page\\s*#\\s*(\\d+)")
                    .find(img.attr("alt"))?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                val imageUrl = img.imageUrl() ?: return@mapNotNull null
                number to imageUrl.replace("/small_thumb_", "/")
            }
            .distinctBy { it.first }
            .sortedBy { it.first }

        return pages.mapIndexed { index, (_, url) -> Page(index = index, imageUrl = url) }
    }

    private fun Document.matchesLanguage(): Boolean {
        val title = selectFirst("meta[property=og:title]")?.attr("content")
            ?: title()
        val expected = languageName
        // Language is exposed in the page title: "... - Spanish - ...".
        // Do not reject pages whose language is not exposed in that format.
        val detected = title.split(" - ").drop(1).firstOrNull()
        return detected == null || detected.equals(expected, ignoreCase = true)
    }

    private fun Document.toDetailManga(path: String): SManga = SManga.create().apply {
        url = path
        title = this@toDetailManga.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank { this@toDetailManga.title().substringBefore(" - ") }
        thumbnail_url = this@toDetailManga.selectFirst("meta[property=og:image]")
            ?.attr("content")?.takeIf(String::isNotBlank)
            ?.replace("/small_thumb_", "/giant_thumb_")
        description = this@toDetailManga.selectFirst("article .description, .manga-description, .description-content")
            ?.text()?.trim()?.takeIf(String::isNotBlank)
        val artists = this@toDetailManga.creditNames("artists", "/artist/")
        val groups = this@toDetailManga.creditNames("groups", "/group/")
        if (artists.isNotEmpty()) {
            author = artists.joinToString(", ")
            artist = groups.filterNot { group ->
                artists.any { it.equals(group, ignoreCase = true) }
            }.joinToString(", ")
        } else {
            author = groups.joinToString(", ")
            artist = ""
        }
        genre = this@toDetailManga
            .select("[data-testid=label-group-tags] a[href^=/tag/]")
            .map { it.text().trim() }
            .filter(String::isNotBlank)
            .distinct()
            .joinToString(", ")
        status = SManga.COMPLETED
        initialized = true
    }

    private fun Document.creditNames(group: String, pathPrefix: String): List<String> = select("[data-testid=label-group-$group] a[href^=$pathPrefix]")
        .map { it.text().replace("#", "").capitalizeName() }
        .filter(String::isNotBlank)
        .distinctBy { it.lowercase(Locale.ROOT) }

    private fun Document.uploadDate(): Long {
        val raw = selectFirst("[data-testid=manga-uploaded] .font-bold")
            ?.text()?.trim().orEmpty()
        if (raw.isBlank()) return 0L
        return runCatching {
            SimpleDateFormat("MM/dd/yyyy", Locale.US).apply {
                isLenient = false
            }.parse(raw)?.time ?: 0L
        }.getOrDefault(0L)
    }

    private fun SearchObjectDto.toSManga(): SManga = SManga.create().apply {
        url = "/${objectData.series.slug}/${objectData.slug}"
        title = objectData.title
        thumbnail_url = objectData.preview.sizes.giantThumb
            .ifBlank { objectData.preview.sizes.thumb }
    }

    private val languageSlug: String
        get() = when (lang) {
            "en" -> "english"
            "fr" -> "french"
            "it" -> "italian"
            "es" -> "spanish"
            "pl" -> "polish"
            "ja" -> "japanese"
            "de" -> "german"
            "ru" -> "russian"
            "ko" -> "korean"
            "zh" -> "chinese"
            else -> error("Unsupported language: $lang")
        }

    private val languageName: String
        get() = when (lang) {
            "en" -> "English"
            "fr" -> "French"
            "it" -> "Italian"
            "es" -> "Spanish"
            "pl" -> "Polish"
            "ja" -> "Japanese"
            "de" -> "German"
            "ru" -> "Russian"
            "ko" -> "Korean"
            "zh" -> "Chinese"
            else -> error("Unsupported language: $lang")
        }

    private val chapterName: String
        get() = when (lang) {
            "en" -> "Chapter"
            "fr" -> "Chapitre"
            "it" -> "Capitolo"
            "es" -> "Capítulo"
            "pl" -> "Rozdział"
            "ja" -> "章"
            "de" -> "Kapitel"
            "ru" -> "Глава"
            "ko" -> "챕터"
            "zh" -> "章节"
            else -> "Chapter"
        }

    private fun localizedPages(count: Int): String = when (lang) {
        "en" -> "$count pages"
        "fr" -> "$count pages"
        "it" -> "$count pagine"
        "es" -> "$count páginas"
        "pl" -> "$count stron"
        "ja" -> "$count ページ"
        "de" -> "$count Seiten"
        "ru" -> "$count страниц"
        "ko" -> "$count 페이지"
        "zh" -> "$count 页"
        else -> "$count pages"
    }

    private fun String.capitalizeName(): String = trim()
        .split(Regex("\\s+"))
        .filter(String::isNotBlank)
        .joinToString(" ") { word ->
            word.replaceFirstChar { char ->
                if (char.isLowerCase()) {
                    char.titlecase()
                } else {
                    char.toString()
                }
            }
        }

    private fun Element.imageUrl(): String? = listOf(
        "data-src",
        "data-lazy-src",
        "src",
    ).firstNotNullOfOrNull { attribute ->
        val raw = attr(attribute)
            .trim()
            .takeIf(String::isNotBlank)
            ?: return@firstNotNullOfOrNull null

        when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            else -> absUrl(attribute).ifBlank { raw }
        }
    }
}

@Serializable
class SearchResponseDto(
    val pagination: SearchPaginationDto,
    val data: List<SearchObjectDto>,
)

@Serializable
class SearchPaginationDto(
    val current: Int,
    val pages: Int,
)

@Serializable
class SearchObjectDto(
    @SerialName("object")
    val objectData: SearchMangaDto,
)

@Serializable
class SearchMangaDto(
    val slug: String,
    val title: String,
    val preview: ImageDto,
    val series: SeriesDto,
)

@Serializable
class DetailNextDto(
    val props: DetailPropsDto,
)

@Serializable
class DetailPropsDto(
    val pageProps: DetailPagePropsDto,
)

@Serializable
class DetailPagePropsDto(
    val manga: MangaDetailDto,
)

@Serializable
class MangaDetailDto(
    val artists: List<NamedDto>,
    @SerialName("created_at")
    val createdAt: String,
    val description: String?,
    @SerialName("image_count")
    val imageCount: Int,
    val language: LanguageDto,
    val preview: ImageDto,
    val series: SeriesDto,
    val slug: String,
    val tags: List<NamedDto>,
    val title: String,
)

@Serializable
class NamedDto(
    val title: String,
)

@Serializable
class LanguageDto(
    val slug: String,
)

@Serializable
class SeriesDto(
    val slug: String,
)

@Serializable
class ImageDto(
    val sizes: ImageSizesDto,
)

@Serializable
class ImageSizesDto(
    val full: String,
    val thumb: String,
    @SerialName("giant_thumb")
    val giantThumb: String,
)

@Serializable
class AllPagesNextDto(
    val props: AllPagesPropsDto,
)

@Serializable
class AllPagesPropsDto(
    val pageProps: AllPagesPagePropsDto,
)

@Serializable
class AllPagesPagePropsDto(
    val data: AllPagesDataDto,
)

@Serializable
class AllPagesDataDto(
    val pages: List<ReaderPageDto>,
)

@Serializable
class ReaderPageDto(
    @SerialName("page_num")
    val pageNum: Int,
    val sizes: ImageSizesDto,
)
