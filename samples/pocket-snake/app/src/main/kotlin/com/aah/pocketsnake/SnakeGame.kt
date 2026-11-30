package com.aah.pocketsnake

import kotlin.random.Random

data class Cell(val x: Int, val y: Int)

enum class Direction(val dx: Int, val dy: Int) {
    UP(0, -1),
    DOWN(0, 1),
    LEFT(-1, 0),
    RIGHT(1, 0);

    fun isOpposite(other: Direction): Boolean =
        dx + other.dx == 0 && dy + other.dy == 0
}

enum class GameStatus { READY, PLAYING, PAUSED, GAME_OVER }

data class SnakeState(
    val snake: List<Cell>,
    val food: Cell,
    val direction: Direction,
    val status: GameStatus,
    val score: Int,
    val turnAcceptedThisTick: Boolean = false,
)

object SnakeRules {
    fun canTurn(state: SnakeState, next: Direction): Boolean =
        state.status != GameStatus.GAME_OVER &&
            !state.turnAcceptedThisTick &&
            next != state.direction &&
            !next.isOpposite(state.direction)

    fun turn(state: SnakeState, next: Direction): SnakeState {
        if (!canTurn(state, next)) return state
        return state.copy(
            direction = next,
            turnAcceptedThisTick = true,
        )
    }

    fun step(
        state: SnakeState,
        columns: Int,
        rows: Int,
        nextFood: (List<Cell>) -> Cell?,
    ): SnakeState {
        if (state.status != GameStatus.PLAYING) return state

        val head = state.snake.first()
        val newHead = Cell(head.x + state.direction.dx, head.y + state.direction.dy)
        val hitWall = newHead.x !in 0 until columns || newHead.y !in 0 until rows
        val eatsFood = newHead == state.food
        val bodyToCheck = if (eatsFood) state.snake else state.snake.dropLast(1)

        if (hitWall || newHead in bodyToCheck) {
            return state.copy(
                status = GameStatus.GAME_OVER,
                turnAcceptedThisTick = false,
            )
        }

        val newSnake = if (eatsFood) {
            listOf(newHead) + state.snake
        } else {
            listOf(newHead) + state.snake.dropLast(1)
        }
        val newFood = if (eatsFood) nextFood(newSnake) else state.food
        return state.copy(
            snake = newSnake,
            food = newFood ?: state.food,
            status = if (newFood == null && eatsFood) GameStatus.GAME_OVER else GameStatus.PLAYING,
            score = if (eatsFood) state.score + 10 else state.score,
            turnAcceptedThisTick = false,
        )
    }
}

class SnakeGame(
    val columns: Int = 16,
    val rows: Int = 20,
    private val random: Random = Random.Default,
) {
    var state: SnakeState = newGame()
        private set

    fun newGame(): SnakeState {
        val center = Cell(columns / 2, rows / 2)
        val snake = listOf(
            center,
            Cell(center.x - 1, center.y),
            Cell(center.x - 2, center.y),
        )
        state = SnakeState(
            snake = snake,
            food = randomFreeCell(snake) ?: center,
            direction = Direction.RIGHT,
            status = GameStatus.READY,
            score = 0,
        )
        return state
    }

    fun start() {
        state = when (state.status) {
            GameStatus.READY, GameStatus.PAUSED ->
                state.copy(status = GameStatus.PLAYING)
            GameStatus.GAME_OVER -> newGame().copy(status = GameStatus.PLAYING)
            GameStatus.PLAYING -> state
        }
    }

    fun togglePause() {
        state = when (state.status) {
            GameStatus.PLAYING -> state.copy(status = GameStatus.PAUSED)
            GameStatus.PAUSED, GameStatus.READY ->
                state.copy(status = GameStatus.PLAYING)
            GameStatus.GAME_OVER -> state
        }
    }

    fun restart() {
        state = newGame()
    }

    fun turn(next: Direction): Boolean {
        val accepted = SnakeRules.canTurn(state, next)
        state = SnakeRules.turn(state, next)
        return accepted
    }

    fun step(): SnakeState {
        state = SnakeRules.step(state, columns, rows, ::randomFreeCell)
        return state
    }

    private fun randomFreeCell(occupied: List<Cell>): Cell? {
        val free = buildList {
            for (y in 0 until rows) {
                for (x in 0 until columns) {
                    val cell = Cell(x, y)
                    if (cell !in occupied) add(cell)
                }
            }
        }
        return if (free.isEmpty()) null else free[random.nextInt(free.size)]
    }
}
