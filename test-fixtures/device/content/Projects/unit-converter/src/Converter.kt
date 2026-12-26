package sample.converter

/** A length unit and its size in metres. */
enum class LengthUnit(val symbol: String, val metres: Double) {
    METRE("m", 1.0),
    KILOMETRE("km", 1_000.0),
    MILE("mi", 1_609.344),
    FOOT("ft", 0.3048);

    companion object {
        fun parse(symbol: String): LengthUnit =
            entries.firstOrNull { it.symbol == symbol }
                ?: throw IllegalArgumentException("Unknown unit: $symbol")
    }
}

fun convert(value: Double, from: LengthUnit, to: LengthUnit): Double =
    value * from.metres / to.metres

fun main(args: Array<String>) {
    // Usage: <value> <from> <to>
    require(args.size == 3) { "Expected a value and two units" }
    val (value, from, to) = args
    val result = convert(value.toDouble(), LengthUnit.parse(from), LengthUnit.parse(to))
    println("$value $from = ${"%.3f".format(result)} $to")
}
