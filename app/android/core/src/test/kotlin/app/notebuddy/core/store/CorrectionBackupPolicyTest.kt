package app.notebuddy.core.store

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test

class CorrectionBackupPolicyTest {
    @Test fun privateFileRootIncludingQuarantinedVoiceprintsIsExcluded() {
        val root = sequenceOf(File("."), File(".."), File("../.."))
            .map { File(it, "app/src/main/res/xml") }.first { it.isDirectory }
        for ((file, transports) in listOf(
            "backup_rules.xml" to listOf("full-backup-content"),
            "data_extraction_rules.xml" to listOf("cloud-backup", "device-transfer"),
        )) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(root, file))
            for (transport in transports) {
                val node = doc.getElementsByTagName(transport).item(0) as org.w3c.dom.Element
                val exclusions = node.getElementsByTagName("exclude")
                assertTrue("$file/$transport must cover existing and future voiceprint quarantine filenames",
                    (0 until exclusions.length).any { i ->
                        val element = exclusions.item(i) as org.w3c.dom.Element
                        element.getAttribute("domain") == "file" && element.getAttribute("path") == "."
                    })
            }
        }
    }

    @Test fun realCorrectionStoreIsExcludedFromEveryBackupTransport() {
        val root = sequenceOf(File("."), File(".."), File("../.."))
            .map { File(it, "app/src/main/res/xml") }.first { it.isDirectory }
        for ((file, transports) in listOf(
            "backup_rules.xml" to listOf("full-backup-content"),
            "data_extraction_rules.xml" to listOf("cloud-backup", "device-transfer"),
        )) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(root, file))
            for (transport in transports) {
                val node = doc.getElementsByTagName(transport).item(0) as org.w3c.dom.Element
                val exclusions = node.getElementsByTagName("exclude")
                assertTrue("$file/$transport must exclude the real correction directory",
                    (0 until exclusions.length).any { i ->
                        val element = exclusions.item(i) as org.w3c.dom.Element
                        element.getAttribute("domain") == "file" && element.getAttribute("path") == "learned-corrections"
                    })
            }
        }
    }
}
