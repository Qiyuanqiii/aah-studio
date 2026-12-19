package dev.aah.lab

import kotlinx.serialization.json.JsonObject

/** The measured Kotlin request and its count travel together, only until provider filtering. */
internal class ModelRequest(val body: JsonObject, val wireBytes: Int)

internal fun JsonObject.wireBytes() = toString().toByteArray(Charsets.UTF_8).size
