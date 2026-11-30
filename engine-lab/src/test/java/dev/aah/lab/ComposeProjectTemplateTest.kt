package dev.aah.lab

import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposeProjectTemplateTest {
    @Test fun createsAnEditableProjectAcceptedByTheBundledBuilder() {
        val template = ComposeProjectTemplate("dev.example.newapp", "@你好 & <42> \"Test\" \\ 100%")
        val root = Files.createTempDirectory("aah-compose-template-").toFile()
        try {
            for ((path, text) in template.files) {
                val file = root.resolve(path)
                file.parentFile?.mkdirs()
                file.writeText(text)
            }
            val profile = OfflineComposeProject.read(root)
            assertEquals("dev.example.newapp", profile.applicationId)
            assertEquals(profile.applicationId, profile.namespace)
            assertEquals("app/src/main/kotlin/dev/example/newapp/MainActivity.kt", template.activityPath)
            assertTrue(template.files.getValue(template.activityPath).contains("BasicText(stringResource(R.string.app_name))"))
            assertTrue(template.summary.contains(template.activityPath))
            assertTrue(template.summary.contains("Compose Foundation"))
            val xml = root.resolve("app/src/main/res/values/strings.xml")
            val name = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml)
                .getElementsByTagName("string").item(0).textContent
            assertEquals("\"@你好 & <42> \\\"Test\\\" \\\\ 100%\"", name)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun validatesNamesBeforeBuildingSourceFiles() {
        assertThrows(IllegalArgumentException::class.java) { ComposeProjectTemplate("com.example;evil", "Display name") }
        assertThrows(IllegalArgumentException::class.java) { ComposeProjectTemplate("com.example.class", "Display name") }
        assertThrows(IllegalArgumentException::class.java) { ComposeProjectTemplate("com.example.app", " ") }
        assertThrows(IllegalArgumentException::class.java) { ComposeProjectTemplate("com.example.app", "A\nB") }
    }
}
