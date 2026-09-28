package app.notebuddy.core.llm

import org.junit.Test
import java.io.File

/** Throwaway probe: dumps the MiniCPM5 tool-call emission instructions verbatim. */
class TemplateDumpProbeTest {

    @Test
    fun probe() {
        val raw = LlmModelFile.rawPromptTemplate(File("/tmp/llmspike/models/MiniCPM5-2B_int4.litertlm"))!!
        File("/tmp/llmspike/minicpm_template.jinja").writeText(raw)
        println("PROBE wrote /tmp/llmspike/minicpm_template.jinja ${raw.length} chars")
        // The lines that tell the model what to emit.
        raw.lines().forEachIndexed { i, l -> if (i < 60) println("PROBE L${i + 1}: $l") }
    }
}
