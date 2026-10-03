package app.notebuddy.core.llm

import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File

/** Throwaway probe: dumps the MiniCPM5 tool-call emission instructions verbatim. */
class TemplateDumpProbeTest {

    @Test
    fun probe() {
        val configured = System.getenv("NOTEBUDDY_LLM_PROBE_DIR")
        assumeTrue("Optional real-model probe: set NOTEBUDDY_LLM_PROBE_DIR inside the project", configured != null)
        val root = File(requireNotNull(configured))
        val raw = requireNotNull(LlmModelFile.rawPromptTemplate(File(root, "models/MiniCPM5-2B_int4.litertlm")))
        val output = File(root, "minicpm_template.jinja")
        output.writeText(raw)
        println("PROBE wrote $output ${raw.length} chars")
        // The lines that tell the model what to emit.
        raw.lines().forEachIndexed { i, l -> if (i < 60) println("PROBE L${i + 1}: $l") }
    }
}
