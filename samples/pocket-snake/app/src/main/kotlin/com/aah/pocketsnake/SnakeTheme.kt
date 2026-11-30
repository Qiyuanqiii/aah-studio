package com.aah.pocketsnake

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Background = Color(0xFF09130D)
val Panel = Color(0xFF132219)
val GridLine = Color(0xFF20382A)
val BoardEdge = Color(0xFF31543E)
val SnakeGreen = Color(0xFF77E39A)
val SnakeHead = Color(0xFFB8F5C8)
val FoodRed = Color(0xFFFF5B62)
val LeafGreen = Color(0xFF9CEB7C)
val Accent = Color(0xFFFFD166)
val Muted = Color(0xFF9DB6A6)
val ButtonFace = Color(0xFF20372A)

fun monoStyle(
    color: Color,
    size: Int,
    weight: FontWeight = FontWeight.Bold,
    spacing: Int = 0,
) = TextStyle(
    color = color,
    fontSize = size.sp,
    fontWeight = weight,
    fontFamily = FontFamily.Monospace,
    letterSpacing = spacing.sp,
)
