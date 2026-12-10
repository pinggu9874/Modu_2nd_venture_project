package safety.delivery

import android.content.Context
import org.json.JSONObject
import java.io.File

/** The index only schedules work. Authenticated files on disk remain authoritative. */
object StudentQueue {
    private class Index {
        val pending = LinkedHashSet<File>()
        val audit = LinkedHashSet<File>()
        val suspect = LinkedHashMap<File, String>()
        val sender = Any()
        @Volatile var batchEnabled = false
        var loaded = false
    }
    private val scopes = mutableMapOf<String, Index>()
    private fun state(folder: File) = synchronized(scopes) {
        scopes.getOrPut(folder.absolutePath) { Index() }
    }

    fun allowBatch(folder: File, enabled: Boolean) {
        state(folder).batchEnabled = enabled
    }

    private data class Ready(val file:File, val body:FieldStore.StudentOriginal, val target:File)

    fun appended(folder: File, file: File) {
        val index = state(folder)
        synchronized(index) { index.pending.add(file) }
    }

    fun suspects(folder: File): Int {
        val index = state(folder)
        return synchronized(index) { index.suspect.size }
    }

    fun retrySuspects(folder: File) {
        val index = state(folder)
        synchronized(index) {
            index.pending.addAll(index.suspect.keys.filter { it.parentFile?.name == "packets" })
            index.suspect.clear()
        }
    }

    private fun load(folder: File, index: Index) = synchronized(index) {
        if (!index.loaded) {
            val dir = File(folder, "packets")
            val files = if (dir.exists()) dir.listFiles() ?: error("student_packets_unreadable") else emptyArray()
            val receipts = File(folder,"receipts")
            val known = if (receipts.exists()) receipts.list()?.toHashSet() ?: error("student_receipts_unreadable") else emptySet()
            val names = files.map { it.name.removeSuffix(".new").removeSuffix(".bak") }.filter { it.endsWith(".enc") }.toSet()
            for (name in names) if (name !in known) index.pending.add(File(dir,name))
            for (name in known) if (name in names) index.audit.add(File(dir,name))
            for (name in known) if (name.endsWith(".enc") && name !in names)
                index.suspect[File(dir,name)] = "missing_original"
            index.loaded = true
        }
    }

    private fun valid(proof: JSONObject, body: FieldStore.StudentOriginal, share: String): Boolean =
        proof.optString("request_id") == body.id &&
        proof.optString("share_id") == share && proof.optString("digest").matches(Regex("[0-9a-f]{64}")) &&
        proof.optString("wire_sha256") == body.wireSha &&
        proof.optString("disposition") in setOf("accepted","quarantined")

    fun drain(context: Context, config: JSONObject, inventory: Boolean = false, keepGoing: () -> Boolean): Int {
        val store = FieldStore(context)
        val actor = config.getLong("actor_id")
        val share = config.getString("share_id")
        val origin = config.getString("origin")
        val base = "/api/work/events/" + config.getString("event_id")
        val folder = File(store.root, "student/$actor/$share")
        val index = state(folder)
        synchronized(index.sender) {
            load(folder,index)
            val session by lazy { StudentTransport.session(origin,actor) }
            val stops = File(folder,"stops")
            for (file in stops.listFiles { f -> f.name.endsWith(".enc") } ?: emptyArray()) {
                if (!keepGoing()) return -1
                val local = File(folder,"stop-receipts/${file.name}")
                try {
                    val cmd = store.read(file)
                    val result = if (local.exists()) store.read(local) else StudentTransport.request(origin,base+"/share-commands/",actor,session.csrf,cmd)
                    check(result.getLong("actor_id")==actor && result.getString("event_id")==config.getString("event_id"))
                    check(result.getString("request_id")==cmd.getString("request_id") && result.getString("command_digest")==FieldStore.digest(cmd))
                    check(result.getString("wire_sha256")==StudentTransport.wire(cmd))
                    if (!local.exists()) StorageCapacity.get(context).retainedWrite(4096) { store.write(local,result) }
                    synchronized(index) { index.suspect.remove(file) }
                } catch (transport: java.io.IOException) {
                    if (!local.exists()) throw transport
                    synchronized(index) { index.suspect[file] = "local_stop_receipt_unverified" }
                } catch (_: Exception) {
                    synchronized(index) { index.suspect[file] = "stop_command_unverified" }
                }
            }
            val selected = synchronized(index) {
                val live=index.pending.take(32)
                // New and unconfirmed data never queue behind a cold receipt audit.
                live + index.audit.take(if(inventory)32-live.size else if(live.isEmpty())1 else 0)
            }
            fun finish(file: File, error: String? = null) = synchronized(index) {
                index.pending.remove(file)
                index.audit.remove(file)
                if (error == null) index.suspect.remove(file) else index.suspect[file] = error
            }
            val ready = mutableListOf<Ready>()
            for (file in selected) {
                if (!keepGoing()) break
                val body = try {
                    store.studentOriginal(file).also { check(it.id+".enc"==file.name && it.share==share) }
                } catch (_: Exception) { finish(file,"local_original_unverified"); continue }
                val proof = File(folder,"receipts/${file.name}")
                val repairs = File(folder,"receipt-repairs/"+file.nameWithoutExtension)
                val previous = listOf(proof) + (repairs.listFiles()?.toList() ?: emptyList())
                if (previous.any { it.isFile && runCatching { valid(store.read(it),body,share) }.getOrDefault(false) }) {
                    finish(file)
                    continue
                }
                val target = if (previous.any { it.exists() } || File(proof.path+".new").exists() || File(proof.path+".bak").exists())
                    File(repairs,java.util.UUID.randomUUID().toString()+".enc") else proof
                ready.add(Ready(file,body,target))
            }
            fun confirm(item:Ready, result:JSONObject) {
                if (!runCatching { valid(result,item.body,share) }.getOrDefault(false)) {
                    finish(item.file,"server_receipt_mismatch")
                    return
                }
                StorageCapacity.get(context).retainedWrite(4096) { store.write(item.target,result) }
                finish(item.file)
            }
            val conflicts=setOf("request_reused","sequence_reused","original_wire_mismatch","stored_body_unverified")
            var cursor=0
            while(cursor<ready.size && keepGoing()){
                val first=ready[cursor]
                val group=mutableListOf(first)
                // 12,000-byte PCM cap plus JSON overhead permits at most 12 worst-case
                // originals under the 256KiB envelope even after JSON string escaping.
                if(index.batchEnabled && first.body.kind=="audio"){
                    for(item in ready.drop(cursor+1)){
                        if(group.size>=12 || item.body.kind!="audio")break
                        group.add(item)
                    }
                }
                if(group.size>1){
                    val wires=org.json.JSONArray()
                    group.forEach { wires.put(it.body.text) }
                    val envelope=JSONObject().put("packets",wires)
                    val response=try{
                        if(envelope.toString().toByteArray().size>262144){index.batchEnabled=false;continue}
                        StudentTransport.request(origin,base+"/shares/$share/samples-batch/",actor,session.csrf,envelope)
                    }catch(e:StudentTransport.HttpError){
                        if(e.status in setOf(404,405,415)){index.batchEnabled=false;continue}
                        throw e
                    }
                    check(response.getInt("version")==2 && response.getString("wire_sha256")==StudentTransport.wire(envelope))
                    val receipts=response.getJSONArray("receipts")
                    val byId=(0 until receipts.length()).map { receipts.getJSONObject(it) }.associateBy { it.getString("request_id") }
                    check(receipts.length()==group.size && byId.size==group.size && group.all { byId.containsKey(it.body.id) })
                    for(item in group){
                        val proof=byId.getValue(item.body.id)
                        if(proof.optString("status")=="received")confirm(item,proof)
                        else if(proof.optString("code") in conflicts)finish(item.file,"server_conflict")
                    }
                }else{
                    val result=try{
                        StudentTransport.request(origin,base+"/shares/$share/samples/",actor,session.csrf,JSONObject(first.body.text))
                    }catch(e:StudentTransport.HttpError){
                        if(e.status !in setOf(400,422) && (e.status!=409 || e.code !in conflicts))throw e
                        finish(first.file,"server_conflict_"+e.status)
                        null
                    }
                    if(result!=null)confirm(first,result)
                }
                cursor+=group.size
            }
            return synchronized(index) { index.pending.size + index.audit.size + index.suspect.size }
        }
    }
}

