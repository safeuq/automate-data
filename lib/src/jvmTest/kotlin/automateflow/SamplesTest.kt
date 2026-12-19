package automateflow

import automateflow.model.Block
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Round-trips every .flo under ../samples (private flows; the test is skipped if absent). */
class SamplesTest {
    private val samples: List<File> =
        System.getProperty("flo.samples")?.let { File(it) }?.takeIf { it.isDirectory }
            ?.walkTopDown()?.filter { it.isFile && it.extension == "flo" }?.sortedBy { it.path }?.toList()
            .orEmpty()

    @Test
    fun everySampleRoundTripsByteExact() {
        if (samples.isEmpty()) {
            println("No samples found; skipping"); return
        }
        for (f in samples) {
            val bytes = f.readBytes()
            val flow = Flo.read(bytes)
            assertContentEquals(bytes, Flo.write(flow), "round trip of ${f.name}")
            assertEquals(emptyList(), flow.validate(), "validate ${f.name}")
        }
        println("Round-tripped ${samples.size} samples")
    }

    @Test
    fun v25ToV115UpgradeMatchesLayoutOfAppExport() {
        val old = samples.firstOrNull { it.name == "Daily Automate backup.flo" } ?: return
        val app = samples.firstOrNull { it.name == "Daily Automate backup (1).flo" } ?: return
        val upgraded = Flo.read(Flo.write(Flo.read(old.readBytes()), 115))
        val reference = Flo.read(app.readBytes())
        assertEquals(reference.statements.map { it.type.name }, upgraded.statements.map { it.type.name })
        // Same fields present after the layout upgrade (values may differ where the app migrates semantics).
        for ((a, b) in upgraded.statements.zip(reference.statements)) {
            assertEquals(b.fields.keys, a.fields.keys, "fields of ${b.type.name}")
        }
        assertTrue(upgraded.statements.all { it is Block })
    }
}
