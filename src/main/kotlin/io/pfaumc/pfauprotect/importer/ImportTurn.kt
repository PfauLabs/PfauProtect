package io.pfaumc.pfauprotect.importer

/** An import as it was asked for, by the words of the command. */
internal class AskedImport(val until: String, val from: String, val path: String)

/** The CoreProtect import of this run of the server: one at a time, and one asked for is stopped also before it begins. */
internal class ImportTurn {
    private val waiting = HashSet<AskedImport>()

    /** The last one that began, with the thread that runs it. */
    @Volatile
    var last: Pair<CoreProtectImport, Thread>? = null
        private set

    val alive: Boolean get() = last?.second?.isAlive == true

    /** One is to begin once what it needs is read: then [begin], and [forget] whatever came of it. */
    @Synchronized
    fun ask(one: AskedImport) {
        waiting += one
    }

    @Synchronized
    fun forget(asked: AskedImport) {
        waiting -= asked
    }

    /** False, with nothing begun, where it was stopped since it was [asked] for. */
    @Synchronized
    fun begin(asked: AskedImport, job: CoreProtectImport): Boolean {
        if (!waiting.remove(asked)) return false
        last = job to Thread(job::run, "pfauprotect-import").apply {
            isDaemon = true
            start()
        }
        return true
    }

    /** False where there was none to stop. */
    @Synchronized
    fun stop(): Boolean {
        val asked = waiting.isNotEmpty()
        waiting.clear()
        val running = last?.takeIf { it.second.isAlive }
        running?.first?.stop()
        return asked || running != null
    }
}
