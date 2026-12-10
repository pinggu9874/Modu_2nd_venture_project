package safety.capture

import java.io.File
import java.util.UUID
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.camera.types.StreamState

/** Runs identically on JVM and Android; no SDK session or media is started. */
object CallbackJournalChecks {
    @JvmStatic fun main(args:Array<String>) { run(File(args[0])) }
    fun run(output:File) {
        output.mkdirs(); val names=mutableListOf<String>()
        fun verify(name:String,ok:Boolean) { check(ok) {name}; names.add(name) }
        fun rejects(name:String,action:()->Unit) { var failed=false; try {action()} catch(_:Exception) {failed=true}; verify(name,failed) }
        val directory=File(output,"journal-${UUID.randomUUID()}")
        val first=UUID.randomUUID(); var journal=CallbackJournal(directory)
        journal.begin(first); val initial=journal.records()
        journal.begin(first); verify("duplicate begin retains ID",initial==journal.records())
        rejects("second writer rejected") { CallbackJournal(directory).close() }
        journal.stream(first,StreamState.STOPPED)
        verify("initial stopped is not disconnect",journal.records().last().contains("no_sample"))
        journal.permission(first,PermissionStatus.Denied)
        verify("denial recorded",journal.records().last().contains("permission_denied"))
        val count=journal.records().size; journal.permission(first,PermissionStatus.Denied)
        verify("duplicate permission ignored",journal.records().size==count)
        journal.permission(first,PermissionStatus.Granted); journal.stream(first,StreamState.STREAMING)
        verify("stream without artifact stays missing",journal.records().last().contains("no_sample"))
        journal.cancel(first); val cancelled=journal.records()
        journal.stream(first,StreamState.STREAMING); journal.permission(first,PermissionStatus.Granted)
        journal.cancel(first); verify("late callbacks after cancel ignored",cancelled==journal.records())
        journal.close(); journal=CallbackJournal(directory)
        verify("clean restart preserves exact IDs and bodies",cancelled==journal.records())
        val second=UUID.randomUUID(); journal.begin(second)
        val beforeOld=journal.records(); journal.stream(first,StreamState.CLOSED)
        verify("old generation cannot end new capture",beforeOld==journal.records())
        journal.permission(second,PermissionStatus.Granted); journal.stream(second,StreamState.STARTING)
        val beforeCrash=journal.records(); journal.close(); journal=CallbackJournal(directory)
        verify("restart preserves committed prefix",journal.records().take(beforeCrash.size)==beforeCrash)
        verify("interrupted run adds one failure",journal.records().size==beforeCrash.size+1 && journal.records().last().contains("capture_failed"))
        val recovered=journal.records(); journal.close(); journal=CallbackJournal(directory)
        verify("second restart does not duplicate recovery",journal.records()==recovered)
        journal.stream(second,StreamState.STREAMING); verify("precrash callback rejected",journal.records()==recovered)
        val third=UUID.randomUUID(); journal.begin(third); journal.stream(third,StreamState.STARTING)
        journal.stream(third,StreamState.STOPPED)
        verify("terminal after active disconnects",journal.records().last().contains("disconnected"))
        val terminal=journal.records(); journal.stream(third,StreamState.STARTED)
        verify("terminal invalidates ticket",journal.records()==terminal)
        verify("all records explicit fixtures without payload",terminal.all { it.contains("\"fixture_only\":true")&&it.contains("\"data\":null")&&it.contains("\"kind\":\"unknown\"") })
        output.resolve("callback-records.jsonl").writeText(terminal.joinToString("\n",postfix="\n"))
        journal.close()
        val bounded=File(output,"bounded-${UUID.randomUUID()}"); val b=CallbackJournal(bounded,2); val id=UUID.randomUUID()
        b.begin(id); b.cancel(id); val bytes=File(bounded,"callbacks.bin").readBytes()
        rejects("full journal refuses new record") { b.begin(UUID.randomUUID()) }
        verify("full journal preserves committed bytes",bytes.contentEquals(File(bounded,"callbacks.bin").readBytes())); b.close()
        File(bounded,"callbacks.pending").writeText("incomplete write")
        CallbackJournal(bounded,2).use { verify("uncommitted temporary file ignored",it.records().size==2) }
        val corrupt=File(output,"corrupt-${UUID.randomUUID()}");corrupt.mkdirs();File(corrupt,"callbacks.bin").writeText("broken")
        rejects("corrupt journal refuses silent reset") { CallbackJournal(corrupt).close() }
        verify("corrupt bytes retained",File(corrupt,"callbacks.bin").readText()=="broken")
        output.resolve("callback-checks.json").writeText("{\"success\":true,\"checks\":["+names.joinToString(",") {"{\"name\":\"$it\",\"pass\":true}"}+"],\"records\":${terminal.size}}\n")
        println("Callback journal checks: ${names.size}; records: ${terminal.size}")
    }
}
