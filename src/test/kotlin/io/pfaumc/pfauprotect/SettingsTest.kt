package io.pfaumc.pfauprotect

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.InputStreamReader
import java.util.logging.Logger

class SettingsTest {
    private val ores = Settings.xrayOres

    @AfterEach
    fun restore() {
        Settings.xrayOres = ores
    }

    // The jar's config.yml stands behind the server's own as its defaults, as Bukkit loads it.
    private fun config(own: String) = YamlConfiguration.loadConfiguration(own.reader()).apply {
        setDefaults(YamlConfiguration.loadConfiguration(InputStreamReader(javaClass.getResourceAsStream("/config.yml")!!)))
    }

    // A config.yml written before /pp xray has no `xray:`; Bukkit hands back an empty section for one only the defaults
    // hold, which once left xray with no ore to rank by.
    @Test
    fun `an old config yml keeps the xray ores`() {
        Settings.load(config("language: en\n"), Logger.getAnonymousLogger())
        assertEquals("diamond", Settings.xrayOres.keys.first())
    }

    @Test
    fun `the server's own ores replace the defaults`() {
        Settings.load(config("xray:\n  ores:\n    iron: [iron_ore]\n"), Logger.getAnonymousLogger())
        assertEquals(mapOf("iron" to listOf("iron_ore")), Settings.xrayOres)
    }
}
