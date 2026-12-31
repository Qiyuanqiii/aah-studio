package dev.aah.lab

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class StudioPhotoWallpaper(private val scope: CoroutineScope, private val context: Context) {
    private val preferences = context.getSharedPreferences("studio-theme", Context.MODE_PRIVATE)
    var effects by mutableStateOf(StudioPhotoEffects.fromPreferences(preferences.all))
        private set
    var crops by mutableStateOf(StudioPhotoCrops.fromPreferences(preferences.all))
        private set
    private var landscapeAspect by mutableFloatStateOf(0f)
    private var portraitAspect by mutableFloatStateOf(0f)

    fun measure(landscape: Boolean, size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        val aspect = size.width.toFloat() / size.height
        if (landscape) landscapeAspect = aspect else portraitAspect = aspect
    }

    fun measuredAspect(landscape: Boolean) = if (landscape) landscapeAspect else portraitAspect

    fun frame(landscape: Boolean) = image?.let { StudioPhotoFrame(it, effects, crops.get(landscape)) }

    fun saveCrops(value: StudioPhotoCrops) {
        if (crops == value) return
        value.save(context)
        crops = value
    }

    fun saveEffects(value: StudioPhotoEffects) {
        if (value == effects) return
        value.save(context)
        effects = value
    }

    var image by mutableStateOf<ImageBitmap?>(null)
        private set
    var busy by mutableStateOf(true)
        private set
    var error by mutableIntStateOf(0)
    private val changes = Mutex()

    // Use the activity composition lifetime so closing settings cannot discard a completed import.
    fun update(failure: Int, resetCrop: Boolean = false, operation: () -> Bitmap?) {
        scope.launch {
            changes.withLock { applyPhoto(failure, resetCrop, operation) }
        }
    }

    private suspend fun applyPhoto(failure: Int, resetCrop: Boolean, operation: () -> Bitmap?) {
        busy = true
        error = 0
        try {
            image = withContext(Dispatchers.IO) { operation()?.asImageBitmap() }
            if (resetCrop) saveCrops(StudioPhotoCrops())
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = failure
        } finally {
            busy = false
        }
    }
}

@Composable
internal fun rememberStudioPhotoWallpaper(): StudioPhotoWallpaper {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val photo = remember(context, scope) { StudioPhotoWallpaper(scope, context) }
    LaunchedEffect(photo) {
        photo.update(R.string.photo_load_failed) { StudioPhotoStore(context.noBackupFilesDir).load() }
    }
    return photo
}

internal fun studioPhotoVisible(
    wide: Boolean, tab: DeskTab, panelOpen: Boolean, privateSurface: Boolean, highContrast: Boolean,
): Boolean = !panelOpen && !privateSurface && !highContrast &&
    (!wide || tab == DeskTab.SESSION || tab == DeskTab.BUILD)

@Composable
internal fun StudioPhotoSettings(photo: StudioPhotoWallpaper) {
    val visual = LocalStudioVisuals.current
    val system = LocalStudioSystemWallpaper.current
    val usingSystem = !visual.highContrast && system.selected(Build.VERSION.SDK_INT)
    val image = photo.image?.takeUnless { usingSystem || visual.highContrast }
    val mist = visual.mode == StudioThemeMode.MIST
    // This is presentation state, never a theme preference. Re-entering the page starts compact.
    var expanded by rememberSaveable { mutableStateOf(false) }

    StudioPhotoSource(photo, usingSystem, visual.highContrast, if (expanded) null else image)
    if (visual.useGlass && !usingSystem && image == null) {
        val context = LocalContext.current
        val landscape = LocalStudioLandscape.current
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(landscape, role = Role.Switch) {
                saveStudioLandscape(context, it)
            },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.wallpaper_landscape), Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge)
            Switch(checked = landscape, onCheckedChange = null)
        }
    }
    if (mist && visual.highContrast) {
        Text(stringResource(R.string.wallpaper_glass_paused), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (!usingSystem && image == null && !mist) return
    WallpaperDisclosure(expanded) { expanded = !expanded }
    if (!expanded) return

    if (usingSystem) StudioWallpaperBrightness(visual.mode, system)
    if (mist) StudioMistControls(LocalStudioMistAppearance.current, visual.highContrast)
    if (image != null) {
        var editing by remember(image) { mutableStateOf(false) }
        StudioPhotoControls(image, photo) { editing = true }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = !photo.busy, onClick = { editing = true }) {
                Text(stringResource(R.string.photo_crop))
            }
            TextButton(enabled = !photo.busy && photo.effects != StudioPhotoEffects(),
                onClick = { photo.saveEffects(StudioPhotoEffects()) }) {
                Text(stringResource(R.string.photo_reset_effects))
            }
        }
        if (editing) StudioPhotoCropDialog(image, photo, dismiss = { editing = false })
    }
}

@Composable
private fun WallpaperDisclosure(expanded: Boolean, onToggle: () -> Unit) {
    val state = stringResource(if (expanded) R.string.wallpaper_advanced_open else R.string.wallpaper_advanced_closed)
    val action = stringResource(if (expanded) R.string.wallpaper_advanced_hide else R.string.wallpaper_advanced_show)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .studioControl(MaterialTheme.shapes.medium, onClickLabel = action, onClick = onToggle)
            .semantics { stateDescription = state }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.wallpaper_advanced), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        StudioMark(if (expanded) StudioSymbol.Down else StudioSymbol.Chevron, Modifier.size(16.dp),
            MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StudioPhotoSource(
    photo: StudioPhotoWallpaper, usingSystem: Boolean, highContrast: Boolean, thumbnail: ImageBitmap?,
) {
    val context = LocalContext.current.applicationContext
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) {
            photo.update(R.string.photo_import_failed, resetCrop = true) {
                StudioPhotoStore(context.noBackupFilesDir).importPhoto(context, uri)
            }
        }
    }
    val image = photo.image
    val colors = MaterialTheme.colorScheme
    HorizontalDivider(color = colors.outlineVariant)
    Text(stringResource(R.string.photo_title), Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium)
    if (usingSystem) {
        Text(stringResource(R.string.photo_system_active), style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant)
        return
    }
    Text(stringResource(R.string.photo_hint), style = MaterialTheme.typography.bodyMedium,
        color = colors.onSurfaceVariant)
    if (thumbnail != null) {
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val label = stringResource(R.string.photo_preview)
        // The collapsed thumbnail is a preview, not a second way into a hidden editor.
        Box(Modifier.height(72.dp).widthIn(max = 160.dp).aspectRatio(photoPreviewAspect(photo, landscape))
            .clip(MaterialTheme.shapes.medium).semantics { contentDescription = label }) {
            StudioPhotoBackground(StudioPhotoFrame(thumbnail, photo.effects, photo.crops.get(landscape)))
        }
    }
    if (highContrast) Text(stringResource(R.string.photo_paused), style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StudioButton(enabled = !photo.busy, onClick = {
            try {
                picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
            } catch (_: RuntimeException) {
                photo.error = R.string.photo_import_failed
            }
        }) {
            Text(stringResource(when {
                photo.busy -> R.string.photo_loading
                image == null -> R.string.photo_choose
                else -> R.string.photo_replace
            }))
        }
        if (image != null || photo.error != 0) {
            TextButton(enabled = !photo.busy, onClick = {
                photo.update(R.string.photo_clear_failed, resetCrop = true) {
                    StudioPhotoStore(context.noBackupFilesDir).clear()
                    null
                }
            }) { Text(stringResource(R.string.photo_clear)) }
        }
    }
    if (photo.error != 0) Text(stringResource(photo.error),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = colors.error,
        style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun StudioPhotoControls(image: ImageBitmap, photo: StudioPhotoWallpaper, edit: () -> Unit) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val aspect = photoPreviewAspect(photo, landscape)
    val dark = LocalStudioVisuals.current.isDark
    var draft by remember(photo.effects, image) { mutableStateOf(photo.effects) }
    val preview: @Composable (Modifier) -> Unit = { modifier ->
        val label = stringResource(R.string.photo_preview)
        val action = stringResource(R.string.photo_crop)
        Box(modifier, contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(aspect).clip(MaterialTheme.shapes.medium)
                .clickable(enabled = !photo.busy, onClickLabel = action, role = Role.Button, onClick = edit)
                .semantics { contentDescription = label }) {
                StudioPhotoBackground(StudioPhotoFrame(image, draft, photo.crops.get(landscape)))
            }
        }
    }
    val controls: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier) {
            StudioPercentSlider(stringResource(R.string.photo_transparency), draft.transparencyPercent(dark),
                enabled = !photo.busy, onChange = { draft = draft.copy(transparency = it) },
                onCommit = { photo.saveEffects(draft) })
            StudioPercentSlider(stringResource(R.string.photo_blur), draft.blur,
                enabled = !photo.busy, onChange = { draft = draft.copy(blur = it) },
                onCommit = { photo.saveEffects(draft) })
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 450.dp) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically) {
                preview(Modifier.weight(1f).height(144.dp))
                controls(Modifier.weight(1.25f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                preview(Modifier.fillMaxWidth().height(144.dp))
                controls(Modifier.fillMaxWidth())
            }
        }
    }
}
