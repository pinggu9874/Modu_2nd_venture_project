package safety.delivery

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Bounded, read-only byte inventory. Never repairs links, SQLite, AtomicFile backups or source files. */
internal object PreservedInventory {
    fun read(root:File, sources:List<File>):JSONArray {
        val canonicalRoot=root.canonicalFile;val rows=mutableListOf<JSONObject>();var total=0L
        fun visit(f:File,depth:Int){
            RecoveryPaths.safe(canonicalRoot,f);check(depth<=32 && rows.size<20000){"recovery_inventory_limit"}
            if(f.isDirectory){
                rows.add(JSONObject().put("path",f.relativeTo(canonicalRoot).invariantSeparatorsPath).put("directory",true))
                (f.listFiles() ?: error("recovery_unreadable")).sortedBy{it.name}.forEach{visit(it,depth+1)}
            }else{
                check(f.isFile && f.length()<=64L*1024*1024){"recovery_inventory_limit"}
                val length=f.length();total=Math.addExact(total,length);check(total<=256L*1024*1024){"recovery_inventory_limit"}
                val digest=MessageDigest.getInstance("SHA-256");var read=0L
                f.inputStream().use{input->val b=ByteArray(8192);while(true){val n=input.read(b);if(n<0)break;read+=n;check(read<=64L*1024*1024);digest.update(b,0,n)}}
                check(read==length && f.length()==length){"recovery_source_changed"}
                rows.add(JSONObject().put("path",f.relativeTo(canonicalRoot).invariantSeparatorsPath).put("bytes",length)
                    .put("sha256",digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}))
            }
        }
        sources.sortedBy{it.path}.forEach{f->if(java.nio.file.Files.exists(f.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))visit(f,0)}
        return JSONArray(rows)
    }
}
