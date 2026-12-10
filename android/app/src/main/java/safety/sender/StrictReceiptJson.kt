package safety.sender.http

import com.squareup.moshi.JsonReader
import okio.Buffer
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Bounded, strict receipt JSON. Duplicate keys at ANY depth invalidate the whole response. */
object StrictReceiptJson {
    fun decode(bytes: ByteArray): Map<*, *>? {
        if (bytes.size > 262144) return null
        return try {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            // No BOM, UTF-16, JSONP, comments or multiple top-level values.
            if (text.startsWith('\uFEFF')) return null
            // JsonReader's strict mode still tolerates some literal controls inside strings.
            // Validate the raw spelling, so escaped \\n is allowed but an actual newline is not.
            var quoted=false
            var escaped=false
            for(c in text) {
                if(quoted) {
                    if(c.code<0x20)return null
                    if(escaped)escaped=false
                    else if(c=='\\')escaped=true
                    else if(c=='"')quoted=false
                } else if(c=='"')quoted=true
            }
            JsonReader.of(Buffer().writeUtf8(text)).use { reader ->
                reader.isLenient = false
                val parser = Parser(reader)
                val result = parser.value(0)
                require(reader.peek() == JsonReader.Token.END_DOCUMENT)
                result as? Map<*, *>
            }
        } catch (e: java.io.IOException) { null }
          catch (e: com.squareup.moshi.JsonDataException) { null }
          catch (e: IllegalArgumentException) { null }
    }
    private class Parser(val reader: JsonReader) {
        var nodes = 0
        fun string(value: String): String {
            require(value.length <= 65536)
            var index = 0
            while (index < value.length) {
                val c=value[index++]
                if (Character.isHighSurrogate(c)) {
                    require(index < value.length && Character.isLowSurrogate(value[index++]));
                } else require(!Character.isLowSurrogate(c))
            }
            return value
        }
        fun value(depth: Int): Any? {
            require(depth <= 16 && ++nodes <= 4096)
            return when(reader.peek()) {
                JsonReader.Token.BEGIN_OBJECT -> {
                    val result=linkedMapOf<String,Any?>();reader.beginObject()
                    while(reader.hasNext()) {
                        val name=string(reader.nextName());require(!result.containsKey(name))
                        result[name]=value(depth+1)
                    }
                    reader.endObject();result
                }
                JsonReader.Token.BEGIN_ARRAY -> {
                    val result=mutableListOf<Any?>();reader.beginArray()
                    while(reader.hasNext())result.add(value(depth+1))
                    reader.endArray();result
                }
                JsonReader.Token.STRING -> string(reader.nextString())
                JsonReader.Token.NUMBER -> {
                    val number=reader.nextString();require(number.length<=128)
                    BigDecimal(number)
                }
                JsonReader.Token.BOOLEAN -> reader.nextBoolean()
                JsonReader.Token.NULL -> reader.nextNull<Any>()
                else -> throw IllegalArgumentException("Invalid JSON token")
            }
        }
    }
}
