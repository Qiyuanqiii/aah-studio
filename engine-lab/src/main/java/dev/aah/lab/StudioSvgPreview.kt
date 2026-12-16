package dev.aah.lab

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
internal fun StudioSvgPreview(svg: String, modifier: Modifier = Modifier) =
    StudioOfflinePreview("preview.svg", svg, modifier)
