package com.dormpanel.app.navigation

enum class SwipeDirection {
    UP,
    DOWN,
    LEFT,
    RIGHT,
    ;

    fun opposite() = when (this) {
        UP -> DOWN
        DOWN -> UP
        LEFT -> RIGHT
        RIGHT -> LEFT
    }
}
