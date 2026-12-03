package ch.snepilatch.app.logic.shared

/**
 * Home card colours by cover url, so a card that scrolls back into view does not read its cover
 * again (#1212). Bounded because only the covers near the screen are worth remembering.
 */
class CardColorCache(private val capacity: Int) {
    private val byUrl = object : LinkedHashMap<String, CardColors>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CardColors>) = size > capacity
    }

    operator fun get(url: String): CardColors? = synchronized(byUrl) { byUrl[url] }

    fun put(url: String, colors: CardColors) {
        synchronized(byUrl) { byUrl[url] = colors }
    }
}

/**
 * Colours together with the cover they were read from. A card's state outlives a change of its
 * cover, so a read still landing for the old cover must not tint the card showing the new one.
 */
data class CoverColors(val url: String, val colors: CardColors?) {
    fun forCover(cover: String?): CardColors? = colors.takeIf { url == cover }
}
