package app.notebuddy.core.llm

import org.junit.Test
import java.io.File

/** Throwaway probe: distinguishes "no template in file" from "template needs no repair". */
class RawTemplateProbeTest {

    @Test
    fun probe() {
        val dir = File("/tmp/llmspike/models")
        for (name in listOf("MiniCPM5-2B_int4.litertlm", "gemma-4-E2B-it.litertlm")) {
            val f = File(dir, name)
            if (!f.isFile) { println("PROBE $name MISSING"); continue }
            val raw = LlmModelFile.rawPromptTemplate(f)
            println("PROBE $name raw=${if (raw == null) "NULL(no template in file)" else "${raw.length} chars"}")
            if (raw != null) {
                println("PROBE   needs_repair=${Regex("ensure_ascii").containsMatchIn(raw)}")
                println("PROBE   has_tools_branch=${raw.contains("if tools")}")
                println("PROBE   markers: " + listOf("tojson", "<function", "tool_call", "tool_calls", "<|tool", "start_function")
                    .filter { raw.contains(it) }.joinToString(","))
                println("PROBE   head240=${raw.take(240).replace("\n", "\\n")}")
            }
        }
    }
}
