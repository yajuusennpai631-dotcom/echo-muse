package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.JsonType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Locks command param declarations against the implementations.
 *
 * Regression: MediaControls / ExtraCommands / AppControlCommands were
 * registered with a description only, so the SDK forwarded no params and
 * app.launch {app:"discord"} failed while ui.global {action:"home"} ran
 * with the "back" default on a real device.
 */
class CommandSchemaTest {

    private val groups: List<Pair<Map<String, String>, Map<String, CommandParams>>> = listOf(
        MediaControls.descriptions to MediaControls.parameters,
        ExtraCommands.descriptions to ExtraCommands.parameters,
        AppControlCommands.descriptions to AppControlCommands.parameters,
    )

    @Test
    fun everyCommandDeclaresASchema() {
        for ((descriptions, parameters) in groups) {
            assertEquals(
                "schema keys must match command names",
                descriptions.keys,
                parameters.keys,
            )
        }
    }

    @Test
    fun requiredAndOptionalDoNotOverlap() {
        for ((_, parameters) in groups) {
            for ((name, schema) in parameters) {
                assertTrue(
                    "$name declares a param as both required and optional",
                    schema.required.keys.intersect(schema.optional.keys).isEmpty(),
                )
            }
        }
    }

    @Test
    fun declaredParamsMatchImplementationReads() {
        // Scan the implementation sources for params keys they read and
        // require each one to be declared in that group's schemas, and
        // each declared key to actually be read somewhere in the group.
        val cases = listOf(
            "ExtraFeatures.kt" to ExtraCommands.parameters,
            "AppControl.kt" to AppControlCommands.parameters,
        )
        for ((fileName, parameters) in cases) {
            val source = readSource(fileName)
            val readKeys = Regex("""params\.(?:optString|optInt|optBoolean|optLong|optDouble|opt|has|getString|getInt|getBoolean)\("([a-z_]+)"""")
                .findAll(source)
                .map { it.groupValues[1] }
                .toSet()
            val declared = parameters.values.flatMap { it.names }.toSet()
            assertEquals(
                "$fileName: declared params must equal params read by the implementation",
                readKeys,
                declared,
            )
        }
    }

    @Test
    fun keyCommandSchemasAreExact() {
        fun types(schema: CommandParams): Pair<Map<String, JsonType>, Map<String, JsonType>> =
            schema.required.mapValues { it.value.type } to
                schema.optional.mapValues { it.value.type }

        assertEquals(
            emptyMap<String, JsonType>() to mapOf(
                "app" to JsonType.STRING,
                "package" to JsonType.STRING,
            ),
            types(ExtraCommands.parameters.getValue("app.launch")),
        )
        assertEquals(
            mapOf("action" to JsonType.STRING) to emptyMap<String, JsonType>(),
            types(AppControlCommands.parameters.getValue("ui.global")),
        )
        assertEquals(
            mapOf("on" to JsonType.BOOLEAN) to emptyMap<String, JsonType>(),
            types(ExtraCommands.parameters.getValue("torch.set")),
        )
        assertEquals(
            mapOf("mode" to JsonType.STRING) to emptyMap<String, JsonType>(),
            types(ExtraCommands.parameters.getValue("dnd.set")),
        )
        assertEquals(
            emptyMap<String, JsonType>() to mapOf(
                "text" to JsonType.STRING,
                "x" to JsonType.NUMBER,
                "y" to JsonType.NUMBER,
                "confirm" to JsonType.BOOLEAN,
            ),
            types(AppControlCommands.parameters.getValue("ui.tap")),
        )
        assertEquals(
            mapOf("direction" to JsonType.STRING) to
                mapOf("distance" to JsonType.INTEGER),
            types(AppControlCommands.parameters.getValue("ui.swipe")),
        )
    }

    @Test
    fun missingActionParamsFailClosed() {
        // No default gesture/action when the caller forgot the param.
        assertInvalidParams { AppControlCommands.parseGlobalAction(JSONObject()) }
        assertInvalidParams { AppControlCommands.parseGlobalAction(JSONObject().put("action", "")) }
        assertInvalidParams { AppControlCommands.parseSwipeDirection(JSONObject()) }
        assertInvalidParams { AppControlCommands.parseScrollForward(JSONObject()) }
        assertInvalidParams {
            AppControlCommands.parseScrollForward(JSONObject().put("direction", "sideways"))
        }
        assertInvalidParams { ExtraCommands.parseTorchOn(JSONObject()) }
        assertInvalidParams { ExtraCommands.parseDndMode(JSONObject()) }
        assertInvalidParams { ExtraCommands.parseClipboardText(JSONObject()) }

        assertEquals("home", AppControlCommands.parseGlobalAction(JSONObject().put("action", "home")))
        assertEquals("up", AppControlCommands.parseSwipeDirection(JSONObject().put("direction", "up")))
        assertEquals(true, AppControlCommands.parseScrollForward(JSONObject().put("direction", "forward")))
        assertEquals(false, AppControlCommands.parseScrollForward(JSONObject().put("direction", "backward")))
        assertEquals(true, ExtraCommands.parseTorchOn(JSONObject().put("on", true)))
        assertEquals(false, ExtraCommands.parseTorchOn(JSONObject().put("on", false)))
        assertEquals("all", ExtraCommands.parseDndMode(JSONObject().put("mode", "all")))
        assertEquals("", ExtraCommands.parseClipboardText(JSONObject().put("text", "")))
    }

    @Test
    fun manifestDeclaresKnownAppPackages() {
        val manifest = readSource("AndroidManifest.xml", manifest = true)
        for ((_, packageName) in ExtraCommands.knownApps) {
            assertTrue(
                "AndroidManifest <queries> must declare $packageName for app.launch visibility",
                manifest.contains("<package android:name=\"$packageName\" />"),
            )
        }
    }

    private fun assertInvalidParams(block: () -> Unit) {
        try {
            block()
            fail("expected CommandFailure invalid_params")
        } catch (e: CommandFailure) {
            assertEquals("invalid_params", e.code)
        }
    }

    private fun readSource(fileName: String, manifest: Boolean = false): String {
        val relative = if (manifest) {
            listOf("src/main/$fileName", "app/src/main/$fileName")
        } else {
            listOf(
                "src/main/java/jp/nuits/echomuse/service/$fileName",
                "app/src/main/java/jp/nuits/echomuse/service/$fileName",
            )
        }
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(5) {
            for (path in relative) {
                val candidate = File(dir, path)
                if (candidate.isFile) return candidate.readText()
            }
            dir = dir?.parentFile
        }
        fail("could not locate $fileName from ${System.getProperty("user.dir")}")
        error("unreachable")
    }
}
