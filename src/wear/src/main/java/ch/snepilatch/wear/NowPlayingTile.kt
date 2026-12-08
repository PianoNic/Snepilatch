package ch.snepilatch.wear

import android.content.ComponentName
import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** Asks the system to redraw the tile, only when what it shows changed. */
object NowPlayingTile {
    @Volatile private var shown: Pair<String?, Boolean>? = null

    fun update(context: Context?) {
        context ?: return
        val np = WatchPlayback.nowPlaying.value
        val now = np.title to np.isPlaying
        if (now == shown) return
        shown = now
        TileService.getUpdater(context).requestUpdate(NowPlayingTileService::class.java)
    }
}

/** A tile with what plays now, opening the app, and a quick start of Liked Songs. */
class NowPlayingTileService : TileService() {

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val np = WatchPlayback.nowPlaying.value
        val open = clickable("open", emptyMap())
        val liked = clickable("liked", mapOf(MainActivity.EXTRA_PLAY_LIKED to ActionBuilders.booleanExtra(true)))
        val column = LayoutElementBuilders.Column.Builder()
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(open).build())
            .addContent(text(np.title ?: getString(R.string.nothing_playing), WHITE, TITLE_SP, bold = true))
            .addContent(text(np.artist.orEmpty(), GREY, BODY_SP, bold = false))
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(GAP_DP)).build())
            .addContent(
                LayoutElementBuilders.Box.Builder()
                    .setModifiers(
                        ModifiersBuilders.Modifiers.Builder()
                            .setClickable(liked)
                            .setBackground(
                                ModifiersBuilders.Background.Builder()
                                    .setColor(argb(PILL))
                                    .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(PILL_RADIUS_DP)).build())
                                    .build()
                            )
                            .setPadding(ModifiersBuilders.Padding.Builder().setAll(dp(PILL_PADDING_DP)).build())
                            .build()
                    )
                    .addContent(text(getString(R.string.liked_songs), WHITE, BODY_SP, bold = false))
                    .build()
            )
            .build()
        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES)
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(column))
            .build()
        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        Futures.immediateFuture(ResourceBuilders.Resources.Builder().setVersion(RESOURCES).build())

    private fun clickable(id: String, extras: Map<String, ActionBuilders.AndroidExtra>): ModifiersBuilders.Clickable =
        ModifiersBuilders.Clickable.Builder()
            .setId(id)
            .setOnClick(ActionBuilders.launchAction(ComponentName(this, MainActivity::class.java), extras))
            .build()

    private fun text(value: String, color: Int, size: Float, bold: Boolean): LayoutElementBuilders.Text =
        LayoutElementBuilders.Text.Builder()
            .setText(value)
            .setMaxLines(1)
            .setFontStyle(
                LayoutElementBuilders.FontStyle.Builder()
                    .setColor(argb(color))
                    .setSize(sp(size))
                    .setWeight(if (bold) LayoutElementBuilders.FONT_WEIGHT_BOLD else LayoutElementBuilders.FONT_WEIGHT_NORMAL)
                    .build()
            )
            .build()

    private companion object {
        const val RESOURCES = "1"
        const val WHITE = 0xFFFFFFFF.toInt()
        const val GREY = 0xFFB3B3B3.toInt()
        const val PILL = 0xFF2A2A2A.toInt()
        const val TITLE_SP = 16f
        const val BODY_SP = 13f
        const val GAP_DP = 8f
        const val PILL_RADIUS_DP = 16f
        const val PILL_PADDING_DP = 8f
    }
}
