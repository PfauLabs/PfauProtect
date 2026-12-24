package io.pfaumc.pfauprotect

import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.TranslatableComponent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(Vanilla::class)
class TextsTest {
    @AfterEach
    fun english() {
        Settings.language = "en"
    }

    @Test
    fun `a phrase reads the language at the moment it is asked`() {
        assertEquals("Only a player can use the inspector.", Texts.onlyPlayerInspects)
        Settings.language = "ru"
        assertEquals("Инспектором может пользоваться только игрок.", Texts.onlyPlayerInspects)
    }

    @Test
    fun `an item id in a line is the game's name of the item`() {
        val parts = Ui.named("  изъято 32 minecraft:diamond у Test2.").children()
        assertEquals("  изъято 32 ", (parts[0] as TextComponent).content())
        assertEquals("item.minecraft.diamond", (parts[1] as TranslatableComponent).key())
        assertEquals(" у Test2.", (parts[2] as TextComponent).content())
        // The dot after an id ends the sentence, it is no part of the id.
        val last = Ui.named("  would take back from Test2: 16 minecraft:diamond.").children()
        assertEquals("item.minecraft.diamond", (last[1] as TranslatableComponent).key())
        assertEquals(".", (last[2] as TextComponent).content())
    }
}
