package me.rerere.rikkahub.skills.js

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 04-F11 - pins the secrets-editor wiring: run_js READS secrets via the store, the
 * skill detail screen WRITES them through the same store API, and the VM gets the store
 * constructor-injected so the two ends cannot drift to different instances. Encryption
 * needs the Android keystore (instrumented only), so the contract is pinned at source
 * level alongside the naming tests.
 */
class SkillSecretsEditorWiringTest {

    private fun file(rel: String) = java.io.File(rel).readText().replace("\r\n", "\n")

    @Test
    fun `skill detail VM exposes load set remove over the shared store`() {
        val vm = file("src/main/java/me/rerere/rikkahub/ui/pages/extensions/skills/SkillDetailVM.kt")
        assertTrue(vm.contains("private val secretsStore: SkillSecretsStore"))
        assertTrue(vm.contains("secretsStore.set(skillName, trimmed, value)"))
        assertTrue(vm.contains("secretsStore.remove(skillName, name)"))
        assertTrue(vm.contains("secretsStore.list()"))
        assertTrue(vm.contains("val secretNames = _secretNames.asStateFlow()"))
    }

    @Test
    fun `skill detail page renders the editor and writes through the VM`() {
        val page = file("src/main/java/me/rerere/rikkahub/ui/pages/extensions/skills/SkillDetailPage.kt")
        assertTrue(page.contains("vm.setSecret(name, value)"))
        assertTrue(page.contains("vm.removeSecret(name)"))
        assertTrue(page.contains("SecretsSection("))
        assertTrue(page.contains("AddSecretDialog("))
    }

    @Test
    fun `run_js still reads the same store keyed by skill name`() {
        val tool = file("src/main/java/me/rerere/rikkahub/skills/js/RunJsTool.kt")
        assertTrue(tool.contains("secretsStore.get(skillName, it)"))
    }

    @Test
    fun `VM is constructor-injected so the editor cannot drift to another store`() {
        val module = file("src/main/java/me/rerere/rikkahub/di/ViewModelModule.kt")
        assertTrue(module.contains("viewModelOf(::SkillDetailVM)"))
        val app = file("src/main/java/me/rerere/rikkahub/di/AppModule.kt")
        assertTrue(app.contains("SkillSecretsStore(get())"))
    }
}
