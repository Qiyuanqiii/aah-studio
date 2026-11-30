package com.aah.pocketsnake

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { PocketSnakeApp() }
    }
}

@Composable
fun PocketSnakeApp() {
    val game = remember { SnakeGame() }
    var state by remember { mutableStateOf(game.state) }

    LaunchedEffect(state.status) {
        while (state.status == GameStatus.PLAYING) {
            delay(165)
            if (state.status == GameStatus.PLAYING) {
                game.step()
                state = game.state
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            .systemBarsPadding()
            .padding(horizontal = 22.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Header(status = state.status, score = state.score)
        Spacer(Modifier.height(12.dp))
        BoardArea(
            state = state,
            columns = game.columns,
            rows = game.rows,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        DirectionPad(
            onDirection = {
                game.turn(it)
                state = game.state
            },
        )
        Spacer(Modifier.height(12.dp))
        ActionButtons(
            status = state.status,
            onStart = {
                game.start()
                state = game.state
            },
            onPause = {
                game.togglePause()
                state = game.state
            },
            onRestart = {
                game.restart()
                state = game.state
            },
        )
    }
}

@Composable
private fun Header(status: GameStatus, score: Int) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            BasicText(
                text = "POCKET SNAKE",
                style = monoStyle(
                    color = SnakeGreen,
                    size = 25,
                    weight = FontWeight.Black,
                    spacing = 1,
                ),
            )
            BasicText(
                text = when (status) {
                    GameStatus.READY -> "READY TO HUNT"
                    GameStatus.PLAYING -> "HUNTING"
                    GameStatus.PAUSED -> "PAUSED"
                    GameStatus.GAME_OVER -> "GAME OVER"
                },
                style = monoStyle(
                    color = if (status == GameStatus.GAME_OVER) FoodRed else Muted,
                    size = 12,
                    spacing = 1,
                ),
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            BasicText(text = "SCORE", style = monoStyle(Muted, 11))
            BasicText(
                text = "%04d".format(score),
                style = monoStyle(
                    color = Accent,
                    size = 28,
                    weight = FontWeight.Black,
                ),
            )
        }
    }
}
