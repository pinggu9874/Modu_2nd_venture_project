package safety.delivery

import safety.sender.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** JVM-only compatibility reference uses the prior formatter algorithm, including Unicode/newlines. */
object DigestChecks {
    @JvmStatic fun main(args:Array<String>) {
        repeat(100){i->
            val binding=SourceBinding(UUID(1,i.toLong()),UUID(2,i.toLong()),Modality.entries[i%3])
            val request=UUID(3,i.toLong());val body="한글 / body $i\n{}"
            val old=MessageDigest.getInstance("SHA-256").digest("${binding.eventId}\n${binding.sourceId}\n${binding.modality.wire}\n$request\n$body".toByteArray(Charsets.UTF_8))
                .joinToString(""){"%02x".format(it.toInt() and 255)}
            check(SenderCore.digest(binding,request,body)==old)
        }
        File(args[0],"digest-checks.json").writeText("{\"passed\":100,\"old_digest_compatibility\":true}")
        println("Digest compatibility: 100 passed")
    }
}
