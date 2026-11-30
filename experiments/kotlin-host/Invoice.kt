package probe

fun invoiceTotal(cents: List<Int>, discount: Int): Int = cents.sum() - discount

fun main() {
    val total = invoiceTotal(listOf(120, 155, 50), 50)
    check(total == 275) { "expected 275, got $total" }
    println("KOTLIN_ON_ANDROID_OK total=$total")
}
