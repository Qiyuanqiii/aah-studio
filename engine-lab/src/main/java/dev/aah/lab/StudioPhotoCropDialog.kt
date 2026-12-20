package dev.aah.lab

import android.content.res.Configuration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlin.math.roundToInt

@Composable
internal fun photoPreviewAspect(photo: StudioPhotoWallpaper, landscape: Boolean): Float {
    val measured = photo.measuredAspect(landscape)
    if (measured > 0f) return measured
    // Before the other orientation has been laid out, use the window's proportions as a guide.
    val config = LocalConfiguration.current
    val w = config.screenWidthDp.coerceAtLeast(1)
    val h = config.screenHeightDp.coerceAtLeast(1)
    val ratio = maxOf(w, h).toFloat() / minOf(w, h)
    return if (landscape) ratio else 1f / ratio
}

@Composable
internal fun StudioPhotoCropDialog(image: ImageBitmap, photo: StudioPhotoWallpaper, dismiss: () -> Unit) {
    val current = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var landscape by remember(current) { mutableStateOf(current) }
    var draft by remember(image) { mutableStateOf(photo.crops) }
    val crop = draft.get(landscape)
    val aspect = photoPreviewAspect(photo, landscape)
    val cancel = stringResource(R.string.photo_crop_cancel)
    val update: (StudioPhotoCrop) -> Unit = { draft = draft.change(landscape, it) }
    val adjust: ((StudioPhotoCrop) -> StudioPhotoCrop) -> Unit = { update(it(draft.get(landscape))) }
    ToolDialogFrame(stringResource(R.string.photo_crop), StudioSymbol.Device, dismiss, dismissLabel = cancel) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(vertical = 12.dp)) {
            val split = maxWidth >= 620.dp || (maxWidth >= 420.dp && maxHeight < 420.dp)
            val controls: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    StudioChoices(listOf(stringResource(R.string.photo_crop_landscape),
                        stringResource(R.string.photo_crop_portrait)), if (landscape) 0 else 1,
                        modifier = Modifier.fillMaxWidth()) { landscape = it == 0 }
                    Text(stringResource(R.string.photo_crop_hint), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (photo.measuredAspect(landscape) == 0f) {
                        Text(stringResource(R.string.photo_crop_estimate), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val zoom = stringResource(R.string.photo_crop_zoom)
                    val percent = "${(crop.zoom * 100).roundToInt()}%"
                    Column {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("$zoom · $percent", Modifier.weight(1f).clearAndSetSemantics {},
                                style = MaterialTheme.typography.labelLarge)
                            TextButton(enabled = crop != StudioPhotoCrop(), onClick = { update(StudioPhotoCrop()) }) {
                                Text(stringResource(R.string.photo_crop_reset))
                            }
                        }
                        Slider(value = crop.zoom, onValueChange = {
                            val frame = Rect(0f, 0f, aspect, 1f)
                            update(crop.transform(image.width.toFloat() / image.height, frame, frame.center,
                                Offset.Zero, it / crop.zoom))
                        }, valueRange = 1f..MaxPhotoZoom, modifier = Modifier.fillMaxWidth().semantics {
                            text = AnnotatedString(zoom)
                            stateDescription = percent
                        })
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = dismiss) { Text(cancel) }
                        Spacer(Modifier.width(8.dp))
                        StudioButton(onClick = { photo.saveCrops(draft); dismiss() }) {
                            Text(stringResource(R.string.photo_crop_apply))
                        }
                    }
                }
            }
            if (split) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    CropCanvas(image, crop, aspect, Modifier.weight(1f).fillMaxHeight(), adjust)
                    controls(Modifier.width(minOf(284.dp, this@BoxWithConstraints.maxWidth * .44f)))
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CropCanvas(image, crop, aspect, Modifier.weight(1f).fillMaxWidth(), adjust)
                    controls(Modifier.fillMaxWidth().heightIn(max = this@BoxWithConstraints.maxHeight * .55f))
                }
            }
        }
    }
}

private fun cropFrame(size: Size, aspect: Float): Rect {
    val width = minOf(size.width, size.height * aspect) * .90f
    return Rect(offset = Offset((size.width - width) / 2, (size.height - width / aspect) / 2),
        size = Size(width, width / aspect))
}

@Composable
private fun CropCanvas(
    image: ImageBitmap, crop: StudioPhotoCrop, aspect: Float, modifier: Modifier,
    adjust: ((StudioPhotoCrop) -> StudioPhotoCrop) -> Unit,
) {
    val imageAspect = image.width.toFloat() / image.height
    val description = stringResource(R.string.photo_crop)
    val left = stringResource(R.string.photo_crop_left)
    val right = stringResource(R.string.photo_crop_right)
    val up = stringResource(R.string.photo_crop_up)
    val down = stringResource(R.string.photo_crop_down)
    fun move(x: Float, y: Float): Boolean {
        val frame = Rect(0f, 0f, aspect, 1f)
        adjust { it.transform(imageAspect, frame, frame.center, Offset(x * aspect, y), 1f) }
        return true
    }
    val change by rememberUpdatedState(adjust)
    Canvas(modifier.clip(MaterialTheme.shapes.medium).background(Color(0xFF191A1E))
        .semantics {
            contentDescription = description
            customActions = listOf(
                CustomAccessibilityAction(left) { move(-.05f, 0f) },
                CustomAccessibilityAction(right) { move(.05f, 0f) },
                CustomAccessibilityAction(up) { move(0f, -.05f) },
                CustomAccessibilityAction(down) { move(0f, .05f) },
            )
        }.pointerInput(image, aspect) {
            detectTransformGestures { centroid, pan, zoom, _ ->
                val frame = cropFrame(size.toSize(), aspect)
                change { it.transform(imageAspect, frame, centroid, pan, zoom) }
            }
        }) {
        val box = cropFrame(size, aspect)
        drawStudioPhoto(image, crop, box)
        clipRect(box.left, box.top, box.right, box.bottom, ClipOp.Difference) {
            drawRect(Color.Black.copy(alpha = .58f))
        }
        val line = 1.dp.toPx()
        drawRect(Color.Black.copy(alpha = .35f), box.topLeft, box.size, style = Stroke(line * 2))
        drawRect(Color.White, box.topLeft, box.size, style = Stroke(line))
        for (i in 1..2) {
            val x = box.left + i * box.width / 3
            val y = box.top + i * box.height / 3
            val grid = Color.White.copy(alpha = .48f)
            drawLine(grid, Offset(x, box.top), Offset(x, box.bottom), line * .65f)
            drawLine(grid, Offset(box.left, y), Offset(box.right, y), line * .65f)
        }
        val length = minOf(18.dp.toPx(), box.size.minDimension / 6)
        for (corner in listOf(box.topLeft, box.topRight, box.bottomLeft, box.bottomRight)) {
            val dx = if (corner.x < box.center.x) length else -length
            val dy = if (corner.y < box.center.y) length else -length
            drawLine(Color.White, corner, corner + Offset(dx, 0f), line * 3)
            drawLine(Color.White, corner, corner + Offset(0f, dy), line * 3)
        }
    }
}
