package ch.snepilatch.wear

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import androidx.compose.ui.graphics.Color
import androidx.palette.graphics.Palette
import ch.snepilatch.app.logic.shared.accentOf
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Snepilatch's accent, as on the phone: taken from the playing cover by the shared [accentOf] rule,
 * the phone's light grey when the cover gives none.
 */
object WatchAccent {
    private val DEFAULT = Color(0xFFB3B3B3)
    private const val PALETTE_SIZE = 112

    private val accentFlow = MutableStateFlow(DEFAULT)
    val accent: StateFlow<Color> = accentFlow

    private var forUrl: String? = null

    suspend fun update(context: Context, imageUrl: String?) {
        if (imageUrl == forUrl) return
        forUrl = imageUrl
        if (imageUrl == null) {
            accentFlow.value = DEFAULT
            return
        }
        val request = ImageRequest.Builder(context).data(imageUrl).size(PALETTE_SIZE).allowHardware(false).build()
        val bitmap = (Coil.imageLoader(context).execute(request) as? SuccessResult)
            ?.let { (it.drawable as? BitmapDrawable)?.bitmap }
        val color = bitmap?.let { withContext(Dispatchers.Default) { accentOf(Palette.from(it).generate()) } }
        if (imageUrl == forUrl) accentFlow.value = color?.let { Color(it) } ?: DEFAULT
    }
}
