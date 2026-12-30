package io.pfaumc.pfauprotect.capture

import org.bukkit.event.Cancellable
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class HandlersTest {
    // A click's cancelled flag speaks for its block half alone, and a right click in the air is raised
    // already denied. These ask the half they act on, or only read back what the click left. A pile refused to the world has
    // left the cart it fell out of all the same.
    private val allowed = setOf(
        "HolderListener.onBlockUse",
        "ItemUseListener.onUse",
        "BlockDestructionListener.onTouch",
        "SpillListener.onSpawn",
    )

    // The chat plugin rewrites a message before the capture can read it: this one only notes what it was. A broken cart
    // rolls its loot, and one gone unannounced is filled again, before the handlers that read what it held.
    private val early = setOf("ChatCapture.onChatPrefix", "LootListener.onVehicleBreaks", "SpillListener.onGone")

    // Attribution hears the same player actions the capture writes, and a refused one names nobody.
    private fun listeners(): List<Class<*>> = listOf("capture", "attribution").flatMap { listeners("io/pfaumc/pfauprotect/$it") }

    private fun listeners(path: String): List<Class<*>> {
        val loader = javaClass.classLoader
        return loader.getResources(path).toList()
            .filter { it.protocol == "file" }
            .flatMap { root -> File(root.toURI()).walk().filter { it.extension == "class" }.map { root to it }.toList() }
            .map { (root, file) ->
                val name = path.replace('/', '.') + "." +
                    file.relativeTo(File(root.toURI())).path.removeSuffix(".class").replace(File.separatorChar, '.')
                Class.forName(name, false, loader)
            }
            .filter { Listener::class.java.isAssignableFrom(it) && !it.name.endsWith("Test") }
    }

    // A capture writes what happened, so it runs last and never for a change another plugin refused.
    @Test
    fun `every capture handler runs last and behind the cancellation`() {
        val found = listeners().flatMap { type ->
            type.declaredMethods.mapNotNull { method -> method.getAnnotation(EventHandler::class.java)?.let { Triple(type, method, it) } }
        }
        assertTrue(found.size > 100, "${found.size}")

        val uncovered = ArrayList<String>()
        for ((type, method, handler) in found) {
            val name = "${type.simpleName}.${method.name}"
            if (name !in early) assertEquals(EventPriority.MONITOR, handler.priority, name)
            if (Cancellable::class.java.isAssignableFrom(method.parameterTypes.single()) && !handler.ignoreCancelled && name !in allowed) {
                uncovered += name
            }
        }
        assertEquals(emptyList<String>(), uncovered)
        assertEquals(allowed, found.map { (type, method) -> "${type.simpleName}.${method.name}" }.filter { it in allowed }.toSet())
    }
}
