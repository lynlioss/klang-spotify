/*
 * YumaPlayer (2026) | Modified work by MuwMix
 * ArchiveTune (2026) | Original work by © Rukamori
 * GPL-3.0 License | Contributors: see git history
 */

package moe.rukamori.archivetune.spotify.parser

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import moe.rukamori.archivetune.spotify.arr
import moe.rukamori.archivetune.spotify.bool
import moe.rukamori.archivetune.spotify.int
import moe.rukamori.archivetune.spotify.obj
import moe.rukamori.archivetune.spotify.str
import moe.rukamori.archivetune.spotify.mapping.SpotifyEntityMapper
import moe.rukamori.archivetune.spotify.models.SpotifyAlbum
import moe.rukamori.archivetune.spotify.models.SpotifyArtist
import moe.rukamori.archivetune.spotify.models.SpotifyHomeFeedItem
import moe.rukamori.archivetune.spotify.models.SpotifyHomeFeedSection

internal object SpotifyHomeParser {
    fun parseHomeSection(sectionObj: JsonObject): SpotifyHomeFeedSection? {
        val sectionData = sectionObj.obj("data") ?: return null
        val typename = sectionData.str("__typename") ?: return null
        val titleObj = sectionData.obj("title")
        val title =
            titleObj?.str("transformedLabel")
                ?: titleObj?.str("translatedBaseText")
                ?: titleObj?.str("text")

        val sectionItems = sectionObj.obj("sectionItems")
        val totalCount = sectionItems?.int("totalCount") ?: 0
        val itemElements = sectionItems?.arr("items") ?: return null

        val items =
            itemElements.mapNotNull { itemElem ->
                parseHomeItem(itemElem.jsonObject)
            }

        if (items.isEmpty()) return null

        return SpotifyHomeFeedSection(
            sectionUri = sectionObj.str("uri") ?: "",
            title = title,
            typename = typename,
            totalCount = totalCount,
            items = items,
        )
    }

    fun parseHomeItem(itemObj: JsonObject): SpotifyHomeFeedItem? {
        val content = itemObj.obj("content") ?: return null
        val wrapper = content.str("__typename") ?: return null
        val data = content.obj("data") ?: return null

        return when (wrapper) {
            "PlaylistResponseWrapper" -> parseHomePlaylist(data)
            "AlbumResponseWrapper" -> parseHomeAlbum(data)
            "ArtistResponseWrapper" -> parseHomeArtist(data)
            "PodcastResponseWrapper" -> parseHomePodcast(data)
            "EpisodeResponseWrapper", "PodcastEpisodeResponseWrapper" -> parseHomeEpisode(data)
            else -> when (data.str("__typename")) {
                "Podcast" -> parseHomePodcast(data)
                "Episode" -> parseHomeEpisode(data)
                else -> null
            }
        }
    }

    private fun parseMediaType(data: JsonObject?): String? {
        if (data == null) return null
        data.str("mediaType")?.takeIf { it.isNotBlank() }?.let { return it.uppercase() }
        val types = data.arr("mediaTypes")?.mapNotNull { elem ->
            runCatching { elem.toString().trim('"').uppercase() }.getOrNull()?.takeIf { it.isNotBlank() }
        }.orEmpty().toSet()
        return when {
            types.isEmpty() -> null
            "AUDIO" in types && "VIDEO" in types -> "MIXED"
            "VIDEO" in types -> "VIDEO"
            "AUDIO" in types -> "AUDIO"
            else -> types.first()
        }
    }

    fun parseHomePodcast(data: JsonObject): SpotifyHomeFeedItem.Podcast? {
        val uri = data.str("uri") ?: return null
        if (!uri.startsWith("spotify:show:")) return null
        val id = uri.substringAfterLast(":")
        if (id.isBlank()) return null
        val images = SpotifyTrackParser.parseGqlImages(data.obj("coverArt")?.arr("sources"))
        val imageUrl = SpotifyEntityMapper.getBestImage(images)?.url ?: images.firstOrNull()?.url
        val publisher = data.obj("publisher")?.str("name") ?: data.str("publisher")
        val totalEpisodes = data.obj("episodesV2")?.int("totalCount") ?: data.int("totalEpisodes") ?: 0
        return SpotifyHomeFeedItem.Podcast(
            uri = uri,
            id = id,
            name = data.str("name") ?: return null,
            publisher = publisher,
            description = data.str("description"),
            totalEpisodes = totalEpisodes,
            mediaType = parseMediaType(data),
            podcastType = data.str("podcastType") ?: data.str("type"),
            imageUrl = imageUrl,
            images = images,
        )
    }

    fun parseHomeEpisode(data: JsonObject): SpotifyHomeFeedItem.Episode? {
        val uri = data.str("uri") ?: return null
        if (!uri.startsWith("spotify:episode:")) return null
        val id = uri.substringAfterLast(":")
        if (id.isBlank()) return null
        val images = SpotifyTrackParser.parseGqlImages(data.obj("coverArt")?.arr("sources"))
        val showData = data.obj("podcastV2")?.obj("data") ?: data.obj("podcast")?.obj("data")
        val showImages = SpotifyTrackParser.parseGqlImages(showData?.obj("coverArt")?.arr("sources"))
        val bestImages = images.ifEmpty { showImages }
        val imageUrl = SpotifyEntityMapper.getBestImage(bestImages)?.url ?: bestImages.firstOrNull()?.url
        val showUri = showData?.str("uri")
        val showId = showUri?.takeIf { it.startsWith("spotify:show:") }?.substringAfterLast(":")
        val durationMs = data.obj("duration")?.int("totalMilliseconds")?.toLong()
            ?: data.obj("duration")?.str("totalMilliseconds")?.toLongOrNull() ?: 0L
        val releaseDate = data.obj("releaseDate")?.let { date ->
            date.str("isoString")?.take(10) ?: run {
                val year = date.int("year") ?: 0
                if (year <= 0) null else buildString {
                    append(year.toString().padStart(4, '0'))
                    val month = date.int("month") ?: 0
                    val day = date.int("day") ?: 0
                    if (month > 0) append("-%02d".format(month))
                    if (day > 0) append("-%02d".format(day))
                }
            }
        }
        val explicit = data.obj("contentRating")?.str("label").equals("EXPLICIT", ignoreCase = true)
        val playable = data.obj("playability")?.bool("playable") ?: true
        val isShort = data.bool("isPodcastShort") == true || data.bool("isShort") == true
        return SpotifyHomeFeedItem.Episode(
            uri = uri,
            id = id,
            name = data.str("name") ?: return null,
            description = data.str("description"),
            durationMs = durationMs,
            releaseDate = releaseDate,
            showId = showId,
            showName = showData?.str("name"),
            publisher = showData?.obj("publisher")?.str("name") ?: showData?.str("publisher"),
            explicit = explicit,
            playable = playable,
            mediaType = parseMediaType(data),
            showMediaType = parseMediaType(showData),
            isShort = isShort,
            episodeType = data.str("type") ?: data.str("episodeType"),
            imageUrl = imageUrl,
            images = bestImages,
        )
    }

    fun parseHomePlaylist(data: JsonObject): SpotifyHomeFeedItem.Playlist? {
        val uri = data.str("uri") ?: return null
        val imageItem =
            data
                .obj("images")
                ?.arr("items")
                ?.firstOrNull()
                ?.jsonObject
        val images = SpotifyTrackParser.parseGqlImages(imageItem?.arr("sources"))
        val imageUrl = SpotifyEntityMapper.getBestImage(images)?.url ?: images.firstOrNull()?.url
        val colorHex = imageItem?.obj("extractedColors")?.obj("colorDark")?.str("hex")
        val madeFor =
            data
                .arr("attributes")
                ?.firstOrNull { it.jsonObject.str("key") == "madeFor.username" }
                ?.jsonObject
                ?.str("value")

        return SpotifyHomeFeedItem.Playlist(
            uri = uri,
            id = uri.substringAfterLast(":"),
            name = data.str("name") ?: "",
            description = data.str("description"),
            format = data.str("format"),
            totalCount = data.obj("content")?.int("totalCount") ?: 0,
            imageUrl = imageUrl,
            extractedColorHex = colorHex,
            ownerName = data.obj("ownerV2")?.obj("data")?.str("name"),
            madeForUsername = madeFor,
            images = images,
        )
    }

    fun parseHomeAlbum(data: JsonObject): SpotifyHomeFeedItem.Album? {
        val uri = data.str("uri") ?: return null
        val artists =
            data.obj("artists")?.arr("items")?.mapNotNull {
                SpotifyTrackParser.parseGqlSimpleArtist(it.jsonObject)
            } ?: emptyList()
        val images = SpotifyTrackParser.parseGqlImages(data.obj("coverArt")?.arr("sources"))
        val imageUrl = SpotifyEntityMapper.getBestImage(images)?.url ?: images.firstOrNull()?.url

        return SpotifyHomeFeedItem.Album(
            uri = uri,
            id = uri.substringAfterLast(":"),
            name = data.str("name") ?: "",
            albumType = data.str("type")?.lowercase(),
            artists = artists,
            imageUrl = imageUrl,
            images = images,
        )
    }

    fun parseHomeArtist(data: JsonObject): SpotifyHomeFeedItem.Artist? {
        val uri = data.str("uri") ?: return null
        val profile = data.obj("profile")
        val images = SpotifyTrackParser.parseGqlImages(data.obj("visuals")?.obj("avatarImage")?.arr("sources"))
        val imageUrl = SpotifyEntityMapper.getBestImage(images)?.url ?: images.firstOrNull()?.url
        return SpotifyHomeFeedItem.Artist(
            uri = uri,
            id = uri.substringAfterLast(":"),
            name = profile?.str("name") ?: "",
            imageUrl = imageUrl,
            images = images,
        )
    }

    fun parseGqlSearchAlbum(data: JsonObject): SpotifyAlbum {
        val uri = data.str("uri") ?: ""
        return SpotifyAlbum(
            id = uri.substringAfterLast(":"),
            name = data.str("name") ?: "",
            albumType = data.str("type")?.lowercase(),
            artists =
                data.obj("artists")?.arr("items")?.mapNotNull {
                    SpotifyTrackParser.parseGqlSimpleArtist(it.jsonObject)
                } ?: emptyList(),
            images = SpotifyTrackParser.parseGqlImages(data.obj("coverArt")?.arr("sources")),
            releaseDate = data.obj("date")?.int("year")?.toString(),
            uri = uri.ifEmpty { null },
        )
    }

    fun parseGqlSearchArtist(data: JsonObject): SpotifyArtist {
        val uri = data.str("uri") ?: ""
        return SpotifyArtist(
            id = uri.substringAfterLast(":"),
            name = data.obj("profile")?.str("name") ?: "",
            images = SpotifyTrackParser.parseGqlImages(data.obj("visuals")?.obj("avatarImage")?.arr("sources")),
            uri = uri.ifEmpty { null },
        )
    }
}
