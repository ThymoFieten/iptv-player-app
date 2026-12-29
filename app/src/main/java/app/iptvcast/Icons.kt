package app.iptvcast

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

object Icons {
    val cast = icon("M3 8V6a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-5M3 12a8 8 0 0 1 8 8M3 16a4 4 0 0 1 4 4M3 20h.01")
    val home = icon("M4 11l8-7 8 7v9h-5v-6H9v6H4z")
    val live = icon("M5 7h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2zM8 3l4 4 4-4")
    val movies = icon("M5 4h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2zM8 4v16M16 4v16M3 12h18")
    val series = icon("M5 9h14a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2zM5 6h14M7 3h10")
    val search = icon("M4 11a7 7 0 1 0 14 0a7 7 0 1 0-14 0M20 20l-4-4")
    val back = icon("M15 5l-7 7 7 7")
    val forward = icon("M9 5l7 7-7 7")
    val up = icon("M6 15l6-6 6 6")
    val down = icon("M6 9l6 6 6-6")
    private const val STAR = "M12 3.5l2.6 5.4 5.9 .8-4.3 4.1 1 5.9-5.2-2.8-5.2 2.8 1-5.9L3.5 9.7l5.9-.8z"
    val star = icon(STAR)
    val starred = icon(STAR, filled = true)
    val play = icon("M7 4.5v15l12-7.5z", filled = true)
    val pause = icon("M8 5v14M16 5v14", stroke = 4f)
    val stop = icon("M7 7h10v10H7z", filled = true)
    val phone = icon("M9 2.5h6a2 2 0 0 1 2 2v15a2 2 0 0 1-2 2H9a2 2 0 0 1-2-2v-15a2 2 0 0 1 2-2zM11 18.5h2")
    val fullScreen = icon("M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5")
    val more = icon("M12 5h.01M12 12h.01M12 19h.01", stroke = 3f)
    val list = icon("M4 6h16M4 12h16M4 18h16")
    val download = icon("M12 4v11M7 10.500l5 5 5-5M5 20h14")
    val done = icon("M5 12.500l4.500 4.500L19 7.500")
    val close = icon("M6 6l12 12M18 6L6 18")
    val eye = icon("M2 12s4-7 10-7 10 7 10 7-4 7-10 7S2 12 2 12zM9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0")
    val subtitles = icon("M5 5h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2zM7 12h4M14 12h3M7 15.500h7M17 15.500h.01")

    private fun icon(path: String, filled: Boolean = false, stroke: Float = 2f): ImageVector {
        val color = SolidColor(Color.Black)
        return ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(
                addPathNodes(path), fill = if (filled) color else null, stroke = color, strokeLineWidth = stroke,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            )
            .build()
    }
}
