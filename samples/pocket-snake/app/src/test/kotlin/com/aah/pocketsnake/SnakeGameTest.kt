package com.aah.pocketsnake

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnakeGameTest {
    private fun playingState(
        snake: List<Cell>,
        food: Cell,
        direction: Direction,
        score: Int = 0,
    ) = SnakeState(snake, food, direction, GameStatus.PLAYING, score)

    @Test
    fun newGameStartsReadyWithThreeSegmentsAndZeroScore() {
        val game = SnakeGame(random = Random(4))

        assertEquals(GameStatus.READY, game.state.status)
        assertEquals(3, game.state.snake.size)
        assertEquals(0, game.state.score)
        assertEquals(Direction.RIGHT, game.state.direction)
        assertFalse(game.state.food in game.state.snake)
    }

    @Test
    fun stepMovesHeadAndKeepsLengthAfterStart() {
        val game = SnakeGame(random = Random(1))
        val oldHead = game.state.snake.first()
        game.start()

        val moved = game.step()

        assertEquals(Cell(oldHead.x + 1, oldHead.y), moved.snake.first())
        assertEquals(3, moved.snake.size)
        assertEquals(0, moved.score)
        assertEquals(GameStatus.PLAYING, moved.status)
    }

    @Test
    fun eatingFoodGrowsSnakeAndAddsTenPoints() {
        val state = playingState(
            snake = listOf(Cell(2, 2), Cell(1, 2), Cell(0, 2)),
            food = Cell(3, 2),
            direction = Direction.RIGHT,
        )

        val result = SnakeRules.step(state, 8, 8) { Cell(7, 7) }

        assertEquals(4, result.snake.size)
        assertEquals(Cell(3, 2), result.snake.first())
        assertEquals(10, result.score)
        assertEquals(Cell(7, 7), result.food)
        assertEquals(GameStatus.PLAYING, result.status)
    }

    @Test
    fun hittingWallEndsGame() {
        val state = playingState(
            snake = listOf(Cell(0, 0), Cell(1, 0), Cell(2, 0)),
            food = Cell(4, 4),
            direction = Direction.LEFT,
        )

        val result = SnakeRules.step(state, 8, 8) { Cell(7, 7) }

        assertEquals(GameStatus.GAME_OVER, result.status)
    }

    @Test
    fun hittingOwnBodyEndsGame() {
        val state = playingState(
            snake = listOf(Cell(2, 2), Cell(2, 3), Cell(1, 3), Cell(1, 2)),
            food = Cell(7, 7),
            direction = Direction.DOWN,
        )

        val result = SnakeRules.step(state, 8, 8) { Cell(7, 7) }

        assertEquals(GameStatus.GAME_OVER, result.status)
    }

    @Test
    fun reverseTurnIsRejected() {
        val game = SnakeGame(random = Random(2))
        game.start()

        assertFalse(game.turn(Direction.LEFT))
        assertEquals(Direction.RIGHT, game.state.direction)

        assertTrue(game.turn(Direction.UP))
        assertEquals(Direction.UP, game.state.direction)
    }

    @Test
    fun rapidUpThenLeftBeforeMovementTickCannotReverseIntoNeck() {
        val game = SnakeGame(random = Random(6))
        game.start()
        val headBeforeTurn = game.state.snake.first()
        val neck = game.state.snake[1]

        assertTrue(game.turn(Direction.UP))
        assertFalse(game.turn(Direction.LEFT))
        assertEquals(Direction.UP, game.state.direction)

        val moved = game.step()

        assertEquals(Cell(headBeforeTurn.x, headBeforeTurn.y - 1), moved.snake.first())
        assertNotEquals(neck, moved.snake.first())
        assertEquals(GameStatus.PLAYING, moved.status)
    }

    @Test
    fun pausingStopsMovementAndResumingAllowsIt() {
        val game = SnakeGame(random = Random(3))
        game.start()
        val headBeforePause = game.state.snake.first()

        game.togglePause()
        assertEquals(GameStatus.PAUSED, game.state.status)
        val pausedState = game.step()
        assertEquals(GameStatus.PAUSED, pausedState.status)
        assertEquals(headBeforePause, pausedState.snake.first())

        game.togglePause()
        assertEquals(GameStatus.PLAYING, game.state.status)
        assertNotEquals(headBeforePause, game.step().snake.first())
    }

    @Test
    fun restartClearsScoreAndReturnsToReady() {
        val game = SnakeGame(random = Random(5))
        game.start()
        game.step()

        game.restart()

        assertEquals(GameStatus.READY, game.state.status)
        assertEquals(0, game.state.score)
        assertEquals(3, game.state.snake.size)
        assertEquals(Direction.RIGHT, game.state.direction)
    }

    @Test
    fun foodCanBePlacedOnEveryNonSnakeCell() {
        val game = SnakeGame(columns = 6, rows = 5, random = Random(8))

        repeat(20) {
            game.restart()
            assertTrue(game.state.food.x in 0 until game.columns)
            assertTrue(game.state.food.y in 0 until game.rows)
            assertFalse(game.state.food in game.state.snake)
        }
    }
}
