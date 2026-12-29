package dev.aah.lab

import kotlinx.serialization.json.JsonObject

/** The measured Kotlin request and its count travel together, only until provider filtering. */
internal class ModelRequest(val body: JsonObject, val wireBytes: Int)

internal fun JsonObject.wireBytes() = toString().toByteArray(Charsets.UTF_8).size

/** After fixed envelope changes, a candidate costs its flat bytes plus the deltas of
 * its *retained* inputs. The filtered/flat cap is checked independently. */
internal class ProjectedInputBudget(val limit: Int, val itemDelta: (JsonObject) -> Int)
