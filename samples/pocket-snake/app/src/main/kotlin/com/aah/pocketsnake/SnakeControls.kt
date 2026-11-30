package com.aah.pocketsnake

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DirectionPad(onDirection: (Direction) -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        DirectionButton("▲", "Move up", Direction.UP, onDirection)
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DirectionButton("◀", "Move left", Direction.LEFT, onDirection)
            DirectionButton("▼", "Move down", Direction.DOWN, onDirection)
            DirectionButton("▶", "Move right", Direction.RIGHT, onDirection)
        }
    }
}

@Composable
private fun DirectionButton(
    arrow: String,
    label: String,
    direction: Direction,
    onDirection: (Direction) -> Unit,
) {
    Box(
        modifier = Modifier
            .size(62.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(ButtonFace)
            .clickable { onDirection(direction) }
            .semantics {
                contentDescription = label
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = arrow,
            style = monoStyle(
                color = SnakeGreen,
                size = 25,
                weight = FontWeight.Black,
            ).copy(textAlign = TextAlign.Center),
        )
    }
}

@Composable
fun ActionButtons(
    status: GameStatus,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onRestart: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    ) {
        ActionButton(
            label = "START",
            accent = true,
            modifier = Modifier.widthIn(min = 96.dp),
            onClick = onStart,
        )
        ActionButton(
            label = if (status == GameStatus.PAUSED) "RESUME" else "PAUSE",
            accent = false,
            modifier = Modifier.widthIn(min = 96.dp),
            onClick = onPause,
        )
        ActionButton(
            label = "RESTART",
            accent = false,
            modifier = Modifier.widthIn(min = 104.dp),
            onClick = onRestart,
        )
    }
}

@Composable
private fun ActionButton(
    label: String,
    accent: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .height(54.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (accent) Accent else ButtonFace)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = label
                role = Role.Button
            }
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = monoStyle(
                color = if (accent) Background else SnakeGreen,
                size = 14,
                weight = FontWeight.Black,
                spacing = 1,
            ),
        )
    }
}
