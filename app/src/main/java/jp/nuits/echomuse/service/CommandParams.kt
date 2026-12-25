package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.Parameter

/**
 * Parameter schema for one device command.
 *
 * Every command must declare the params its implementation reads: the SDK
 * only forwards params that are declared here, so a command registered
 * with a description alone receives an empty JSONObject (this broke
 * app.launch and ui.global on a real device). CommandSchemaTest locks
 * these declarations against the keys each implementation reads.
 */
internal data class CommandParams(
    val required: Map<String, Parameter> = emptyMap(),
    val optional: Map<String, Parameter> = emptyMap(),
) {
    /** All declared param names, required and optional. */
    val names: Set<String> get() = required.keys + optional.keys
}
