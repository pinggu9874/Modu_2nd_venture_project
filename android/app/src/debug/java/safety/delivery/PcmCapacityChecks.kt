package safety.delivery

import android.content.Context
import android.system.Os
import java.io.File
import java.util.UUID

object PcmCapacityChecks {
    fun run(context:Context,verify:(String,Boolean)->Unit) {
        check(!FieldRuntime.running)
        val root=File(context.cacheDir,"pcm-capacity-"+UUID.randomUUID())
        check(root.mkdir())
        try {
            fun put(path:String,bytes:Int) {
                val f=File(root,path)
                f.parentFile!!.mkdirs()
                f.writeBytes(ByteArray(bytes))
            }
            put("no_backup/delivery/queues/a/b/c/queue.sqlite3",17)
            put("no_backup/delivery/queues/a/b/c/queue.sqlite3-wal",11)
            put("cache/queues/delivery/queues/x/y/z/a.new",5)
            put("delivery/queues/d/e/f/journal/callbacks.bin",7)
            put("files/test.enc",23)
            val storage=StorageCapacity(root,File(root,"audit"),{1024*StorageCapacity.MIB})
            val s=storage.refresh()
            verify("bytes and files",s.complete && s.bytes==63L && s.files==5)
            verify("scope totals",s.scopes==mapOf("a/b/c" to 28L,"d/e/f" to 7L))
            verify("category totals",s.categories==mapOf("queue_database" to 17L,"db_auxiliary" to 11L,
                "temporary_or_backup" to 5L,"callback_journal" to 7L,"other_managed_files" to 23L))
            val link=File(root,"link")
            Os.symlink(File(root,"files/test.enc").path,link.path)
            try {
                val failed=storage.refresh()
                verify("symlink blocks",!failed.complete && !failed.collectionAllowed)
            } finally { check(link.delete()) }
            val after=storage.refresh()
            verify("failed scan remains paused",after.complete && !after.collectionAllowed)
        } finally {
            // Unique synthetic fixture. Remove exactly its own contents.
            check(root.parentFile==context.cacheDir && root.name.startsWith("pcm-capacity-"))
            check(root.deleteRecursively())
        }
    }
}
