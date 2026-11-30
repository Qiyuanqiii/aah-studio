package com.aah.pocketsnake

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import kotlin.math.min

@Composable
fun BoardArea(
    state: SnakeState,
    columns: Int,
    rows: Int,
    modifier: Modifier,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val aspect = columns.toFloat() / rows.toFloat()
        val boardWidth: Dp = min(maxWidth, maxHeight * aspect)
        val boardHeight: Dp = boardWidth / aspect

        Box(
            modifier = Modifier
                .width(boardWidth)
                .height(boardHeight)
                .clip(RoundedCornerShape(20.dp))
                .background(Panel),
        ) {
            GameBoard(
                state = state,
                columns = columns,
                rows = rows,
                modifier = Modifier.fillMaxSize(),
            )
            if (state.status != GameStatus.PLAYING) {
                BoardOverlay(state)
            }
        }
    }
}

@Composable
private fun BoardOverlay(state: SnakeState) {
    val title = when (state.status) {
        GameStatus.READY -> "READY?"
        GameStatus.PAUSED -> "PAUSED"
        GameStatus.GAME_OVER -> "GAME OVER"
        GameStatus.PLAYING -> ""
    }
    val subtitle = when (state.status) {
        GameStatus.READY -> "Press START to play"
        GameStatus.PAUSED -> "Press RESUME to continue"
        GameStatus.GAME_OVER -> "Press START or RESTART"
        GameStatus.PLAYING -> ""
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xBB09130D)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            BasicText(
                text = title,
                style = monoStyle(
                    color = if (state.status == GameStatus.GAME_OVER) FoodRed else Accent,
                    size = 30,
                    weight = FontWeight.Black,
                    spacing = 2,
                ),
            )
            Spacer(Modifier.height(8.dp))
            BasicText(text = subtitle, style = monoStyle(Muted, 13))
        }
    }
}

@Composable
private fun GameBoard(
    state: SnakeState,
    columns: Int,
    rows: Int,
    modifier: Modifier,
) {
    Canvas(modifier) {
        val cellWidth = size.width / columns
        val cellHeight = size.height / rows
        val cellSize = min(cellWidth, cellHeight)

        drawRect(Panel)
        for (x in 1 until columns) {
            drawLine(
                color = GridLine,
                start = Offset(x * cellWidth, 0f),
                end = Offset(x * cellWidth, size.height),
                strokeWidth = 1f,
            )
        }
        for (y in 1 until rows) {
            drawLine(
                color = GridLine,
                start = Offset(0f, y * cellHeight),
                end = Offset(size.width, y * cellHeight),
                strokeWidth = 1f,
            )
        }

        state.snake.forEachIndexed { index, cell ->
            val inset = cellSize * 0.11f
            drawRoundRect(
                color = if (index == 0) SnakeHead else SnakeGreen,
                topLeft = Offset(
                    cell.x * cellWidth + inset,
                    cell.y * cellHeight + inset,
                ),
                size = Size(cellWidth - inset * 2, cellHeight - inset * 2),
                cornerRadius = CornerRadius(cellSize * 0.22f),
            )
            if (index == 0) {
                val eyeRadius = cellSize * 0.07f
                val eyeY = cell.y * cellHeight + cellHeight * 0.38f
                drawCircle(
                    color = Panel,
                    radius = eyeRadius,
                    center = Offset(cell.x * cellWidth + cellWidth * 0.36f, eyeY),
                )
                drawCircle(
                    color = Panel,
                    radius = eyeRadius,
                    center = Offset(cell.x * cellWidth + cellWidth * 0.64f, eyeY),
                )
            }
        }

        val foodCenter = Offset(
            (state.food.x + 0.5f) * cellWidth,
            (state.food.y + 0.54f) * cellHeight,
        )
        drawCircle(FoodRed, cellSize * 0.3f, foodCenter)
        drawRoundRect(
            color = LeafGreen,
            topLeft = Offset(
                foodCenter.x + cellSize * 0.06f,
                foodCenter.y - cellSize * 0.45f,
            ),
            size = Size(cellSize * 0.28f, cellSize * 0.13f),
            cornerRadius = CornerRadius(cellSize * 0.06f),
        )
        drawRoundRect(
            color = BoardEdge,
            cornerRadius = CornerRadius(20.dp.toPx()),
            style = Stroke(width = 2.dp.toPx()),
        )
    }
}
