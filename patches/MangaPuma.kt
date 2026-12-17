package org.koitharu.kotatsu.parsers.site.madtheme.en

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import okio.Buffer
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("MANGAPUMA", "MangaK", "en")
internal class MangaPuma(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MANGAPUMA, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain(
		"mangak.io",
		"mangapuma.com",
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$siteDomain/")
		.build()

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_TODAY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.POPULARITY_MONTH,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.RATING,
		SortOrder.RELEVANCE,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isAuthorSearchSupported = true,
		)

	private val availableTags = suspendLazy(initializer = ::fetchAvailableTags)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
		),
		availableContentRating = EnumSet.of(
			ContentRating.SAFE,
			ContentRating.SUGGESTIVE,
			ContentRating.ADULT,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
		availableDemographics = EnumSet.of(
			Demographic.SHOUNEN,
			Demographic.SHOUJO,
			Demographic.SEINEN,
			Demographic.JOSEI,
		),
	)

	init {
		setFirstPage(1)
	}

	// qvzr image retries in the site reader's order (ported from keiyoushi multisrc/mangak)
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		if (!request.url.host.matches(IMAGE_RETRY_HOST_REGEX)) {
			return chain.proceed(request)
		}

		val urls = listOf(
			request.url,
			request.url.newBuilder().setQueryParameter("v", "1").build(),
			request.url.newBuilder().host(FALLBACK_IMAGE_HOST).build(),
		)
		for (url in urls.dropLast(1)) {
			val response = try {
				chain.proceed(request.newBuilder().url(url).build())
			} catch (e: IOException) {
				if (chain.call().isCanceled()) throw e
				continue
			}
			if (response.isSuccessful) return response
			response.close()
		}
		return chain.proceed(request.newBuilder().url(urls.last()).build())
	}

	override suspend fun getPageUrl(page: MangaPage): String = page.url.toAbsoluteUrl(siteDomain)

	override suspend fun getFavicons(): Favicons = FaviconParser(webClient, siteDomain).parseFavicons()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim()?.takeIf { it.isNotEmpty() }
		val urlBuilder = "$apiUrl/titles/search".toHttpUrl().newBuilder().apply {
			addQueryParameter("page", page.toString())
			addQueryParameter("limit", PAGE_SIZE.toString())

			val sortParam = when (order) {
				SortOrder.POPULARITY -> SORT_POPULAR
				SortOrder.POPULARITY_TODAY -> SORT_VIEWS_TODAY
				SortOrder.POPULARITY_WEEK -> SORT_VIEWS_7DAYS
				SortOrder.POPULARITY_MONTH -> SORT_VIEWS_30DAYS
				SortOrder.UPDATED -> SORT_LATEST
				SortOrder.NEWEST -> SORT_NEWEST
				SortOrder.RATING -> SORT_RATING
				SortOrder.RELEVANCE -> if (query != null) null else SORT_VIEWS_TODAY
				else -> SORT_LATEST
			}
			if (sortParam != null) {
				addQueryParameter("sort", sortParam)
			}

			if (query != null) {
				addQueryParameter("q", query.take(QUERY_LENGTH_LIMIT))
			}

			filter.author?.toSlug()?.takeIf { it.isNotEmpty() }?.let {
				addQueryParameter("author", it)
			}

			val includedGenres = filter.tags.mapTo(LinkedHashSet()) { it.key }
			val excludedGenres = filter.tagsExclude.mapTo(LinkedHashSet()) { it.key }
			excludedGenres.removeAll(includedGenres)

			if (includedGenres.isNotEmpty()) {
				addQueryParameter("genres", includedGenres.joinToString(","))
			}
			if (excludedGenres.isNotEmpty()) {
				addQueryParameter("exclude", excludedGenres.joinToString(","))
			}

			if (filter.states.isNotEmpty()) {
				val states = filter.states.mapNotNull { state ->
					when (state) {
						MangaState.ONGOING -> "ongoing"
						MangaState.FINISHED -> "completed"
						else -> null
					}
				}
				if (states.isEmpty()) {
					return emptyList()
				}
				if (states.size == 1) {
					addQueryParameter("status", states.first())
				}
			}

			if (filter.contentRating.isNotEmpty() && filter.contentRating.size < ContentRating.entries.size) {
				val ratings = filter.contentRating.flatMap { rating ->
					when (rating) {
						ContentRating.SAFE -> listOf("safe")
						ContentRating.SUGGESTIVE -> listOf("suggestive")
						ContentRating.ADULT -> listOf("erotica", "pornographic")
					}
				}
				if (ratings.isNotEmpty()) {
					addQueryParameter("content_rating", ratings.joinToString(","))
				}
			}

			if (filter.types.isNotEmpty()) {
				val types = filter.types.mapNotNull { type ->
					when (type) {
						ContentType.MANGA -> "manga"
						ContentType.MANHWA -> "manhwa"
						ContentType.MANHUA -> "manhua"
						else -> null
					}
				}
				if (types.isEmpty()) {
					return emptyList()
				}
				addQueryParameter("type", types.joinToString(","))
			}

			if (filter.demographics.isNotEmpty()) {
				val demographics = filter.demographics.mapNotNull { demo ->
					when (demo) {
						Demographic.SHOUNEN -> "shounen"
						Demographic.SHOUJO -> "shoujo"
						Demographic.SEINEN -> "seinen"
						Demographic.JOSEI -> "josei"
						else -> null
					}
				}
				if (demographics.isEmpty()) {
					return emptyList()
				}
				addQueryParameter("demographic", demographics.joinToString(","))
			}
		}

		val root = webClient.httpGet(urlBuilder.build().toString()).parseJson()
		val items = root.optJSONObject("data")?.optJSONArray("items") ?: return emptyList()

		return items.mapJSON { it.toManga() }
	}

	override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
		val path = normalizeMangaPath(canonicalPath(manga.url))
		val knownId = extractMangaId(manga.url, path)
		val knownSlug = extractTitleSlug(path)

		val preloadedChapters = if (knownId != null) {
			async { getChapters(knownId, knownSlug) }
		} else {
			null
		}

		val initialManga = fetchInitialManga(path)
		val mangaId = initialManga.getStringOrNull("id")
			?: knownId
			?: throw ParseException("Manga ID not found", path)
		val mangaSlug = initialManga.getStringOrNull("slug") ?: knownSlug

		val chapters = if (preloadedChapters != null && mangaId == knownId) {
			preloadedChapters.await()
		} else {
			preloadedChapters?.cancel()
			getChapters(mangaId, mangaSlug)
		}

		initialManga.applyToManga(manga, chapters)
	}

	private suspend fun getChapters(mangaId: String, mangaSlug: String?): List<MangaChapter> {
		val url = "$apiUrl/titles/$mangaId/chapters".toHttpUrl().newBuilder()
			// The chapter list is cached at the edge for a day
			.addQueryParameter("cv", System.currentTimeMillis().toString())
			.build()

		val root = webClient.httpGet(url.toString()).parseJson()
		val chapters = root.optJSONObject("data")?.optJSONArray("chapters") ?: return emptyList()

		// API returns newest -> oldest; reverse first so ties preserve chronological order
		val ordered = chapters.asTypedList<JSONObject>()
			.asReversed()
			.sortedBy { it.getFloatOrDefault("number", 0f) }

		val seenNumbers = HashSet<Float>(ordered.size)
		val hasUniquePositiveNumbers = ordered.all { jo ->
			val num = jo.getFloatOrDefault("number", 0f)
			num > 0f && seenNumbers.add(num)
		}

		return ordered.mapChapters { index, jo ->
			val rawUrl = jo.getStringOrNull("url")
				?: jo.getStringOrNull("slug")?.let { slug ->
					if (!mangaSlug.isNullOrBlank()) "/$mangaSlug/$slug" else null
				}
				?: return@mapChapters null
			val path = canonicalPath(rawUrl)

			MangaChapter(
				id = generateUid(path),
				title = jo.getStringOrNull("name"),
				number = if (hasUniquePositiveNumbers) {
					jo.getFloatOrDefault("number", index + 1f)
				} else {
					index + 1f
				},
				volume = 0,
				url = path,
				uploadDate = parseIsoDate(jo.getStringOrNull("updated_at")),
				source = source,
				scanlator = null,
				branch = null,
			)
		}
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val path = normalizeMangaPath(canonicalPath(chapter.url))
		val fullUrl = path.toAbsoluteUrl(siteDomain)
		val doc = webClient.httpGet(fullUrl).parseHtml()
		val pageProps = doc.extractPageProps()
		val initialChapter = pageProps.optJSONObject("initialChapter")
			?: pageProps.takeIf { it.has("pages") || it.has("images") }
			?: throw ParseException("initialChapter not found", fullUrl)

		val imageUrls = initialChapter.optJSONArray("images")?.extractImageUrls()?.takeIf { it.isNotEmpty() }
			?: initialChapter.optJSONArray("pages")?.extractImageUrls()?.takeIf { it.isNotEmpty() }
			?: throw ParseException("Chapter pages not found", fullUrl)

		return imageUrls.mapIndexed { index, rawUrl ->
			val imageUrl = rawUrl.toAbsoluteUrl(siteDomain)
			MangaPage(
				id = generateUid("$imageUrl#$index"),
				url = imageUrl,
				preview = null,
				source = source,
			)
		}
	}

	override suspend fun getRelatedManga(seed: Manga): List<Manga> {
		val path = normalizeMangaPath(canonicalPath(seed.url))
		val mangaId = extractMangaId(seed.url, path)
			?: fetchInitialMangaOrNull(path)?.getStringOrNull("id")
			?: return emptyList()

		val root = webClient.httpGet("$apiUrl/recommendations/$mangaId").parseJson()
		val items = root.optJSONArray("data") ?: return emptyList()
		return items.mapJSON { it.toManga() }
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val slug = link.titleSlug() ?: return null
		val knownId = link.titleApiId()
		val fetchPath = if (knownId != null) "/titles/$knownId-$slug" else "/$slug"
		val initialManga = fetchInitialMangaOrNull(fetchPath) ?: return null
		val mangaId = initialManga.getStringOrNull("id") ?: knownId ?: return null
		val canonicalSlug = initialManga.getStringOrNull("slug") ?: slug
		val rawPath = initialManga.getStringOrNull("url") ?: "/titles/$mangaId-$canonicalSlug"
		val path = canonicalPath(rawPath)

		val seed = Manga(
			id = generateUid(path),
			title = initialManga.getStringOrNull("name") ?: slug,
			altTitles = emptySet(),
			url = "$path#$mangaId",
			publicUrl = path.toAbsoluteUrl(siteDomain),
			rating = RATING_UNKNOWN,
			contentRating = sourceContentRating ?: ContentRating.SAFE,
			coverUrl = initialManga.getStringOrNull("cover")?.toAbsoluteUrl(siteDomain),
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
		val chapters = getChapters(mangaId, canonicalSlug)
		return initialManga.applyToManga(seed, chapters)
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val root = webClient.httpGet("$apiUrl/genres").parseJson()
		val items = root.optJSONObject("data")?.optJSONArray("items") ?: return emptySet()
		return items.mapJSONNotNullToSet { it.toMangaTag() }
	}

	private suspend fun fetchInitialManga(path: String): JSONObject {
		return fetchInitialMangaOrNull(path)
			?: throw ParseException("initialManga not found", path)
	}

	private suspend fun fetchInitialMangaOrNull(path: String): JSONObject? = runCatchingCancellable {
		val doc = webClient.httpGet(path.toAbsoluteUrl(siteDomain)).parseHtml()
		val pageProps = doc.extractPageProps()
		pageProps.optJSONObject("initialManga")
			?: pageProps.takeIf { it.has("id") && it.has("slug") && it.has("name") }
	}.getOrNull()

	private fun JSONObject.applyToManga(base: Manga, chapters: List<MangaChapter>): Manga {
		val title = getStringOrNull("name") ?: base.title

		val altTitles = (optJSONArray("altNames") ?: optJSONArray("alt_names"))
			?.mapJSONNotNullToSet { jo ->
				jo.getStringOrNull("name")?.takeIf { it != title }
			}
			?.takeIf { it.isNotEmpty() }
			?: base.altTitles

		val creators = LinkedHashSet<String>()
		optJSONArray("authors")?.mapJSONNotNullTo(creators) { it.getStringOrNull("name") }
		optJSONArray("artists")?.mapJSONNotNullTo(creators) { it.getStringOrNull("name") }

		val tagsMap = LinkedHashMap<String, MangaTag>()
		fun addTag(tag: MangaTag?) {
			if (tag != null) {
				tagsMap.putIfAbsent(tag.key.lowercase(Locale.ROOT), tag)
			}
		}
		optJSONObject("type")?.takeUnless {
			it.getStringOrNull("name").equals("other", ignoreCase = true)
		}?.toMangaTag()?.let(::addTag)
		optJSONArray("demographics")?.forEachObject { addTag(it.toMangaTag()) }
		optJSONArray("formats")?.forEachObject { addTag(it.toMangaTag()) }
		optJSONArray("genres")?.forEachObject { addTag(it.toMangaTag()) }

		val ratingsCount = getIntOrDefault(
			"ratingsCount",
			optJSONObject("stats")?.getIntOrDefault("ratingsCount", 0) ?: 0,
		)
		val rawRating = getFloatOrDefault("rating", 0f)
		val normalizedRating = if (ratingsCount > 0 && rawRating > 0f) {
			(rawRating / 5f).coerceIn(0f, 1f)
		} else {
			base.rating
		}

		val resolvedContentRating = getStringOrNull("contentRating").toContentRating()
			?: getStringOrNull("content_rating").toContentRating()
			?: ContentRating.ADULT.takeIf {
				getBooleanOrDefault("isAdult", false) || getBooleanOrDefault("is_adult", false)
			}
			?: base.contentRating
			?: sourceContentRating
			?: ContentRating.SAFE

		return base.copy(
			title = title,
			altTitles = altTitles,
			rating = normalizedRating,
			coverUrl = getStringOrNull("cover")?.toAbsoluteUrl(siteDomain) ?: base.coverUrl,
			description = buildHtmlDescription(this) ?: base.description.orEmpty(),
			authors = creators.ifEmpty { base.authors },
			tags = if (tagsMap.isNotEmpty()) LinkedHashSet(tagsMap.values) else base.tags,
			state = getStringOrNull("status").toMangaState() ?: base.state,
			contentRating = resolvedContentRating,
			chapters = chapters,
		)
	}

	private fun buildHtmlDescription(initialManga: JSONObject): String? {
		val parts = ArrayList<String>(3)

		initialManga.getStringOrNull("summary")?.trim()?.let { rawSummary ->
			val cleaned = rawSummary
				.replace("\r\n", "\n")
				.replace(TRAILING_HR_REGEX, "")
				.trim()
			if (cleaned.isNotEmpty()) {
				val htmlSummary = cleaned
					.replace(MARKDOWN_LINK_REGEX) { match ->
						val label = match.groupValues[1]
						val href = match.groupValues[2]
						"""<a href="$href">$label</a>"""
					}
					.nl2br()
				parts.add(htmlSummary)
			}
		}

		initialManga.getStringOrNull("releaseDate")?.takeIf { it.isNotBlank() }?.let { releaseDate ->
			parts.add("Release Date: $releaseDate")
		}

		initialManga.optJSONArray("trackers")?.let { trackers ->
			val links = ArrayList<String>(trackers.length())
			trackers.forEachObject { tracker ->
				val url = tracker.getStringOrNull("url") ?: return@forEachObject
				val slug = tracker.getStringOrNull("slug").orEmpty()
				val label = TRACKER_NAMES[slug.lowercase(Locale.ROOT)]
					?: slug.ifEmpty { "Link" }
				links.add("""<a href="$url">$label</a>""")
			}
			if (links.isNotEmpty()) {
				parts.add("Links: " + links.joinToString(" • "))
			}
		}

		return if (parts.isEmpty()) null else parts.joinToString("<br><br>")
	}

	private fun JSONObject.toManga(): Manga {
		val slug = getStringOrNull("slug")
		val apiId = getStringOrNull("id")
			?: getStringOrNull("_id")
			?: slug.orEmpty()

		val rawPath = getStringOrNull("url")
			?: slug?.let { "/$it" }
			?: "/$apiId"

		val path = normalizeMangaPath(canonicalPath(rawPath))
		val title = getStringOrNull("name") ?: getStringOrNull("title") ?: "No title"

		val altTitles = optJSONArray("alt_names")?.mapJSONNotNullToSet { jo ->
			jo.getStringOrNull("name")?.takeIf { it != title }
		}.orEmpty()

		val tags = optJSONArray("genres")?.mapJSONNotNullToSet { it.toMangaTag() }.orEmpty()

		val ratingsCount = getIntOrDefault(
			"rating_count",
			optJSONObject("stats")?.getIntOrDefault("ratings_count", 0) ?: 0,
		)
		val rawRating = getFloatOrDefault("rating", 0f)
		val normalizedRating = if (ratingsCount > 0 && rawRating > 0f) {
			(rawRating / 5f).coerceIn(0f, 1f)
		} else {
			RATING_UNKNOWN
		}

		val resolvedContentRating = getStringOrNull("content_rating").toContentRating()
			?: getStringOrNull("contentRating").toContentRating()
			?: ContentRating.ADULT.takeIf {
				getBooleanOrDefault("is_adult", false) || getBooleanOrDefault("isAdult", false)
			}
			?: sourceContentRating
			?: ContentRating.SAFE

		return Manga(
			id = generateUid(path),
			title = title,
			altTitles = altTitles,
			url = if (apiId.isNotEmpty()) "$path#$apiId" else path,
			publicUrl = path.toAbsoluteUrl(siteDomain),
			rating = normalizedRating,
			coverUrl = getStringOrNull("cover")?.toAbsoluteUrl(siteDomain),
			tags = tags,
			state = getStringOrNull("status").toMangaState(),
			authors = emptySet(),
			description = getStringOrNull("summary")?.replace("\r\n", "\n")?.nl2br(),
			source = source,
			contentRating = resolvedContentRating,
		)
	}

	private fun JSONObject.toMangaTag(): MangaTag? {
		val name = getStringOrNull("name") ?: return null
		val key = getStringOrNull("slug") ?: name.toSlug()
		if (key.isEmpty()) return null

		return MangaTag(
			key = key,
			title = name.toTitleCase(sourceLocale),
			source = source,
		)
	}

	private fun JSONArray.extractImageUrls(): List<String> {
		val result = ArrayList<String>(length())
		for (i in 0 until length()) {
			val url = when (val item = opt(i)) {
				is String -> item.nullIfEmpty()
				is JSONObject -> item.getStringOrNull("url")
				else -> null
			}
			if (url != null) {
				result.add(url)
			}
		}
		return result
	}

	private inline fun JSONArray.forEachObject(block: (JSONObject) -> Unit) {
		for (i in 0 until length()) {
			optJSONObject(i)?.let(block)
		}
	}

	/**
	 * Extracts Next.js pageProps supporting both Pages Router (`<script id="__NEXT_DATA__">`)
	 * and App Router RSC flight streams (`self.__next_f.push(...)`, ported from keiyoushi NextJs.kt).
	 */
	private fun Document.extractPageProps(): JSONObject {
		val nextData = selectFirst("script#__NEXT_DATA__")?.data()?.takeIf { it.isNotBlank() }
			?: selectFirst("script#__NEXT_DATA__")?.html()?.takeIf { it.isNotBlank() }

		if (nextData != null) {
			val root = JSONObject(nextData)
			return root.optJSONObject("props")?.optJSONObject("pageProps")
				?: root.optJSONObject("pageProps")
				?: throw ParseException("pageProps not found", location())
		}

		return extractRscPageProps()
			?: throw ParseException("Next.js page data not found", location())
	}

	private fun Document.extractRscPageProps(): JSONObject? {
		val stream = Buffer()
		for (script in select("script:not([src])")) {
			val data = script.data().takeIf { "self.__next_f.push" in it } ?: continue
			val raw = NEXT_F_REGEX.find(data)?.groupValues?.getOrNull(1) ?: continue
			val push = raw.toJSONArrayOrNull() ?: continue
			val content = push.optString(1).takeIf { it.isNotEmpty() } ?: continue
			when (push.optInt(0, -1)) {
				1 -> stream.writeUtf8(content)
				3 -> content.decodeBase64()?.let(stream::write)
			}
		}
		val body = stream.readUtf8()
		if (body.isEmpty()) return null

		val chunkCache = HashMap<String, String>()
		val modelCache = HashMap<String, Any>()
		val payloads = parseRscStream(body, chunkCache, modelCache)

		for (payload in payloads) {
			val resolved = resolveRscRefs(payload, chunkCache, modelCache, emptySet())
			val matched = findPagePropsNode(resolved)
			if (matched != null) return matched
		}
		return null
	}

	private fun parseRscStream(
		body: String,
		chunkCache: MutableMap<String, String>,
		modelCache: MutableMap<String, Any>,
	): List<Any> {
		val results = ArrayList<Any>()
		var pos = 0
		while (pos < body.length) {
			val colonIdx = body.indexOf(':', pos)
			if (colonIdx == -1) break
			val id = body.substring(pos, colonIdx)
			if (id.isEmpty() || !id.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
				pos++
				continue
			}
			pos = colonIdx + 1
			if (pos >= body.length) break

			if (body[pos] == 'T') {
				pos++
				val commaIdx = body.indexOf(',', pos)
				if (commaIdx == -1) break
				val byteLen = body.substring(pos, commaIdx).toIntOrNull(16) ?: break
				pos = commaIdx + 1
				var bytes = 0
				val start = pos
				while (pos < body.length && bytes < byteLen) {
					val ch = body[pos]
					when {
						ch.code < 0x80 -> bytes += 1
						ch.code < 0x800 -> bytes += 2
						Character.isHighSurrogate(ch) -> {
							bytes += 4
							pos++
						}
						else -> bytes += 3
					}
					pos++
				}
				val chunkContent = body.substring(start, pos)
				chunkCache[id] = chunkContent
				parseJsonValue(chunkContent)?.let(results::add)
			} else {
				val (element, end) = parseJsonValueAt(body, pos)
				if (element != null) {
					results.add(element)
					modelCache[id] = element
				}
				pos = end
			}
		}
		return results
	}

	private fun parseJsonValue(raw: String): Any? {
		val trimmed = raw.trim()
		return when {
			trimmed.startsWith("{") -> trimmed.toJSONObjectOrNull()
			trimmed.startsWith("[") -> trimmed.toJSONArrayOrNull()
			else -> null
		}
	}

	private fun parseJsonValueAt(body: String, start: Int): Pair<Any?, Int> {
		if (start >= body.length) return null to start
		var depth = 0
		var inString = false
		var escape = false
		var i = start
		while (i < body.length) {
			val c = body[i++]
			if (escape) {
				escape = false
				continue
			}
			if (c == '\\' && inString) {
				escape = true
				continue
			}
			if (c == '"') {
				inString = !inString
				continue
			}
			if (inString) continue
			when (c) {
				'{', '[' -> depth++
				'}', ']' -> if (--depth == 0) {
					return parseJsonValue(body.substring(start, i)) to i
				}
			}
			if (depth == 0 && c.isWhitespace()) {
				return parseJsonValue(body.substring(start, i - 1)) to i
			}
		}
		return null to i
	}

	private fun resolveRscRefs(
		element: Any?,
		chunkCache: Map<String, String>,
		modelCache: Map<String, Any>,
		resolving: Set<String>,
	): Any? = when (element) {
		is JSONObject -> {
			val copy = JSONObject()
			for (key in element.keys()) {
				copy.put(key, resolveRscRefs(element.opt(key), chunkCache, modelCache, resolving) ?: JSONObject.NULL)
			}
			copy
		}
		is JSONArray -> {
			val copy = JSONArray()
			for (i in 0 until element.length()) {
				copy.put(resolveRscRefs(element.opt(i), chunkCache, modelCache, resolving) ?: JSONObject.NULL)
			}
			copy
		}
		is String -> {
			if (element.startsWith("$") && element.length >= 2) {
				when {
					element == "\$undefined" -> JSONObject.NULL
					element == "\$Infinity" || element == "\$-Infinity" || element == "\$NaN" || element == "\$-0" ->
						element.substring(1)
					element[1] == '$' -> element.substring(1)
					element[1] == 'D' || element[1] == 'n' -> element.substring(2)
					element[1] == 'Q' -> resolveRscMapRef(element.substring(2), chunkCache, modelCache, resolving) ?: element
					element[1] == 'W' -> resolveRscSetRef(element.substring(2), chunkCache, modelCache, resolving) ?: element
					element[1] == 'L' || element[1] == '@' ->
						resolveRscModelRef(element.substring(2), chunkCache, modelCache, resolving) ?: element
					else -> resolveRscModelRef(element.substring(1), chunkCache, modelCache, resolving) ?: element
				}
			} else {
				element
			}
		}
		else -> element
	}

	private fun resolveRscMapRef(
		id: String,
		chunkCache: Map<String, String>,
		modelCache: Map<String, Any>,
		resolving: Set<String>,
	): JSONObject? {
		if (id in resolving) return null
		val entries = modelCache[id] as? JSONArray ?: return null
		val resolved = resolveRscRefs(entries, chunkCache, modelCache, resolving + id) as? JSONArray ?: return null
		val obj = JSONObject()
		for (i in 0 until resolved.length()) {
			val pair = resolved.optJSONArray(i) ?: continue
			if (pair.length() == 2) {
				val key = pair.opt(0)?.toString() ?: continue
				obj.put(key, pair.opt(1) ?: JSONObject.NULL)
			}
		}
		return obj
	}

	private fun resolveRscSetRef(
		id: String,
		chunkCache: Map<String, String>,
		modelCache: Map<String, Any>,
		resolving: Set<String>,
	): JSONArray? {
		if (id in resolving) return null
		val values = modelCache[id] as? JSONArray ?: return null
		return resolveRscRefs(values, chunkCache, modelCache, resolving + id) as? JSONArray
	}

	private fun resolveRscModelRef(
		reference: String,
		chunkCache: Map<String, String>,
		modelCache: Map<String, Any>,
		resolving: Set<String>,
	): Any? {
		val segments = reference.split(':')
		val id = segments[0]
		if (segments.size == 1) {
			chunkCache[id]?.let { return it }
		}
		if (id in resolving) return null
		val guard = resolving + id
		var value: Any? = modelCache[id] ?: return null
		for (idx in 1 until segments.size) {
			if (value is String && value.startsWith("$")) {
				value = resolveRscRefs(value, chunkCache, modelCache, guard)
			}
			val seg = segments[idx]
			value = when (value) {
				is JSONObject -> value.opt(seg)
				is JSONArray -> {
					if (value.length() >= 4 && value.opt(0) == "$") {
						when (seg) {
							"type" -> value.opt(1)
							"key" -> value.opt(2)
							"props" -> value.opt(3)
							else -> seg.toIntOrNull()?.let(value::opt)
						}
					} else {
						seg.toIntOrNull()?.let(value::opt)
					}
				}
				else -> null
			} ?: return null
		}
		return resolveRscRefs(value, chunkCache, modelCache, guard)
	}

	private fun findPagePropsNode(node: Any?): JSONObject? {
		when (node) {
			is JSONObject -> {
				node.optJSONObject("pageProps")?.let { return it }
				if (node.has("initialManga") || node.has("initialChapter")) {
					return node
				}
				for (key in node.keys()) {
					val found = findPagePropsNode(node.opt(key))
					if (found != null) return found
				}
			}
			is JSONArray -> {
				for (i in 0 until node.length()) {
					val found = findPagePropsNode(node.opt(i))
					if (found != null) return found
				}
			}
		}
		return null
	}

	// The site's author and tag params are lowercase slugs: uppercase or spaces make the
	// backend ignore the filter and return the whole catalogue.
	private fun String.toSlug(): String = lowercase(Locale.ROOT)
		.replace(SLUG_DROP_REGEX, "")
		.trim()
		.replace(WHITESPACE_REGEX, "-")

	// Series paths: "/<slug>" or "/titles/<id>-<slug>"; ids hold no "-"
	private fun HttpUrl.titleSlug(): String? {
		val first = pathSegments.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return null
		return when {
			first == "titles" -> pathSegments.getOrNull(1)?.substringAfter('-', "")?.nullIfEmpty()
			first == "manga" -> pathSegments.getOrNull(1)?.nullIfEmpty()
			first.lowercase(Locale.ROOT) in NON_MANGA_ROUTES -> null
			else -> first
		}
	}

	private fun HttpUrl.titleApiId(): String? {
		if (pathSegments.firstOrNull() != "titles") return null
		val second = pathSegments.getOrNull(1) ?: return null
		return second.substringBefore('-', "").takeIf { it.isNotEmpty() && '-' in second }
	}

	private fun extractMangaId(rawUrl: String, normalizedPath: String): String? {
		rawUrl.substringAfter('#', "").takeIf { it.isNotBlank() }?.let { return it }
		if (normalizedPath.startsWith("/titles/")) {
			val seg = normalizedPath.removePrefix("/titles/").substringBefore('/')
			val id = seg.substringBefore('-', "")
			if (id.isNotEmpty() && '-' in seg) {
				return id
			}
		}
		return null
	}

	private fun extractTitleSlug(normalizedPath: String): String? {
		val segments = normalizedPath.trim('/').split('/').filter { it.isNotEmpty() }
		val first = segments.firstOrNull() ?: return null
		return when (first) {
			"titles" -> segments.getOrNull(1)?.substringAfter('-', "")?.nullIfEmpty()
			"manga" -> segments.getOrNull(1)?.nullIfEmpty()
			else -> first
		}
	}

	private fun normalizeMangaPath(path: String): String {
		// Legacy "/manga/<slug>" paths 404 on MangaK; "/<slug>" redirects cleanly to "/titles/<id>-<slug>"
		return if (path.startsWith("/manga/")) {
			"/" + path.removePrefix("/manga/")
		} else {
			path
		}
	}

	private fun canonicalPath(raw: String): String {
		val withoutFragment = raw.substringBefore('#').trim()
		val stripped = if (withoutFragment.startsWith("http://", ignoreCase = true) ||
			withoutFragment.startsWith("https://", ignoreCase = true)
		) {
			withoutFragment.substringAfter("://").substringAfter('/', "")
		} else {
			withoutFragment
		}
		return stripped
			.let { if (it.startsWith("/")) it else "/$it" }
			.removeSuffix("/")
			.ifEmpty { "/" }
	}

	private fun parseIsoDate(raw: String?): Long {
		if (raw.isNullOrBlank()) return 0L
		val normalized = raw.trim()
			.replace(FRACTIONAL_SECONDS_REGEX) { match ->
				val digits = match.groupValues[1].padEnd(3, '0').take(3)
				".$digits"
			}
		for (pattern in ISO_DATE_PATTERNS) {
			val sdf = SimpleDateFormat(pattern, Locale.ROOT).apply {
				timeZone = TimeZone.getTimeZone("UTC")
			}
			val parsed = sdf.parseSafe(normalized)
			if (parsed != 0L) return parsed
		}
		return 0L
	}

	private fun String?.toMangaState(): MangaState? = when (this?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		"hiatus" -> MangaState.PAUSED
		"cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private fun String?.toContentRating(): ContentRating? = when (this?.lowercase(Locale.ROOT)) {
		"safe" -> ContentRating.SAFE
		"suggestive" -> ContentRating.SUGGESTIVE
		"erotica", "pornographic", "adult", "mature", "nsfw" -> ContentRating.ADULT
		else -> null
	}

	private val siteDomain: String
		get() {
			val cleanDomain = domain.removePrefix("www.")
			return if (cleanDomain.contains("mangapuma", ignoreCase = true)) {
				"mangak.io"
			} else {
				cleanDomain
			}
		}

	private val apiUrl: String
		get() = "https://api.$siteDomain"

	private companion object {
		const val PAGE_SIZE = 24
		const val QUERY_LENGTH_LIMIT = 50
		const val FALLBACK_IMAGE_HOST = "rx.rzyn.net"

		const val SORT_POPULAR = "popular"
		const val SORT_VIEWS_TODAY = "views_today"
		const val SORT_VIEWS_7DAYS = "views_7days"
		const val SORT_VIEWS_30DAYS = "views_30days"
		const val SORT_LATEST = "latest"
		const val SORT_NEWEST = "newest"
		const val SORT_RATING = "rating"

		val IMAGE_RETRY_HOST_REGEX = Regex("""^rx\.qvzr[a-z]\.org$""")
		val SLUG_DROP_REGEX = Regex("""[^a-z0-9\s-]""")
		val WHITESPACE_REGEX = Regex("""\s+""")
		val NEXT_F_REGEX = Regex("""self\.__next_f\.push\(\s*(\[.*])\s*\)\s*;?\s*$""", RegexOption.DOT_MATCHES_ALL)
		val MARKDOWN_LINK_REGEX = Regex("""\[([^\]]+)]\((https?://[^)\s]+)\)""")
		val TRAILING_HR_REGEX = Regex("""(?:\n\s*-{3,}\s*)+$""")
		val FRACTIONAL_SECONDS_REGEX = Regex("""\.(\d+)(?=Z|[+-]\d{2}:?\d{2}$)""")

		val ISO_DATE_PATTERNS = arrayOf(
			"yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
			"yyyy-MM-dd'T'HH:mm:ss'Z'",
			"yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
			"yyyy-MM-dd'T'HH:mm:ssXXX",
		)

		val NON_MANGA_ROUTES = setOf(
			"genres",
			"tags",
			"authors",
			"search",
			"users",
			"lists",
			"login",
			"register",
			"bookmarks",
			"history",
			"settings",
			"dmca",
			"privacy",
			"terms",
		)

		val TRACKER_NAMES = mapOf(
			"anilist" to "AniList",
			"mal" to "MyAnimeList",
			"mangadex" to "MangaDex",
			"mangaupdates" to "MangaUpdates",
			"mangabaka" to "MangaBaka",
		)
	}
}
