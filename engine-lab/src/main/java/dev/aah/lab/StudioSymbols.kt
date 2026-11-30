package dev.aah.lab

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

// Phosphor Duotone 2.1.1. See assets/licenses/phosphor-icons-MIT.txt.
internal enum class StudioSymbol(val drawable: Int) {
    Home(R.drawable.studio_symbol_house),
    Chat(R.drawable.studio_symbol_chat_circle_dots),
    Folder(R.drawable.studio_symbol_folder),
    FolderOpen(R.drawable.studio_symbol_folder_open),
    Files(R.drawable.studio_symbol_files),
    Build(R.drawable.studio_symbol_hammer),
    Code(R.drawable.studio_symbol_code),
    Terminal(R.drawable.studio_symbol_terminal_window),
    Device(R.drawable.studio_symbol_device_tablet_camera),
    Database(R.drawable.studio_symbol_database),
    Eye(R.drawable.studio_symbol_eye),
    Shield(R.drawable.studio_symbol_shield_check),
    Settings(R.drawable.studio_symbol_gear_six),
    Send(R.drawable.studio_symbol_paper_plane_tilt),
    Plus(R.drawable.studio_symbol_plus),
    Back(R.drawable.studio_symbol_arrow_left),
    Chevron(R.drawable.studio_symbol_caret_right),
    Down(R.drawable.studio_symbol_caret_down),
    Menu(R.drawable.studio_symbol_list),
    Edit(R.drawable.studio_symbol_pencil_simple_line),
    Play(R.drawable.studio_symbol_play),
    Stop(R.drawable.studio_symbol_stop),
    Check(R.drawable.studio_symbol_check),
    History(R.drawable.studio_symbol_clock_counter_clockwise),
    Package(R.drawable.studio_symbol_package),
    Download(R.drawable.studio_symbol_download_simple),
    Git(R.drawable.studio_symbol_git_diff),
    Link(R.drawable.studio_symbol_link_simple),
    Close(R.drawable.studio_symbol_x),
    Refresh(R.drawable.studio_symbol_arrows_clockwise),
    Layers(R.drawable.studio_symbol_stack),
    Brackets(R.drawable.studio_symbol_brackets_curly),
    Workspace(R.drawable.studio_symbol_layout),
    File(R.drawable.studio_symbol_file_text),
    Key(R.drawable.studio_symbol_key),
    Palette(R.drawable.studio_symbol_palette),
    Warning(R.drawable.studio_symbol_warning),
    Unlink(R.drawable.studio_symbol_link_break),
}

internal val TaskMode.studioSymbol: StudioSymbol
    get() = when (this) {
        TaskMode.NEW_PROJECT -> StudioSymbol.Plus
        TaskMode.PROJECT -> StudioSymbol.FolderOpen
        TaskMode.CODE -> StudioSymbol.Brackets
        TaskMode.DOCUMENT -> StudioSymbol.File
        TaskMode.DATABASE -> StudioSymbol.Database
        TaskMode.GUI -> StudioSymbol.Eye
        TaskMode.DEVICE -> StudioSymbol.Device
    }

@Composable
internal fun StudioMark(
    symbol: StudioSymbol,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    description: String? = null,
) {
    Icon(painterResource(symbol.drawable), contentDescription = description,
        modifier = modifier.size(24.dp), tint = tint)
}
