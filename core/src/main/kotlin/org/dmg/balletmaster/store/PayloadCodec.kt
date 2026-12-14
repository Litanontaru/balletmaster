package org.dmg.balletmaster.store

import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.type.TypeFactory
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlin.reflect.KClass
import kotlin.reflect.KType

/**
 * Serializes step inputs and outputs for portable persistence across [Store] implementations.
 */
interface PayloadCodec {
    fun encode(value: Any): String
    fun <T : Any> decode(payload: String, type: KType): T
}

class JacksonPayloadCodec(
    private val mapper: ObjectMapper = jacksonObjectMapper()
) : PayloadCodec {

    override fun encode(value: Any): String =
        if (value === Unit) UNIT_JSON else mapper.writeValueAsString(value)

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> decode(payload: String, type: KType): T {
        if (type.classifier == Unit::class) return Unit as T
        val javaType = toJavaType(type, mapper.typeFactory)
        return mapper.readValue(payload, javaType)
    }

    private fun toJavaType(type: KType, tf: TypeFactory): JavaType {
        val kClass = type.classifier as? KClass<*>
            ?: throw IllegalArgumentException("Unsupported KType classifier: ${type.classifier}")
        val rawClass = kClass.javaObjectType
        val args = type.arguments
        if (args.isEmpty()) {
            return tf.constructType(rawClass)
        }
        val argTypes = Array(args.size) { index ->
            val argType = args[index].type
            if (argType != null) toJavaType(argType, tf) else TypeFactory.unknownType()
        }
        return tf.constructParametricType(rawClass, *argTypes)
    }

    private companion object {
        const val UNIT_JSON = "{}"
    }
}

/**
 * Percent-encodes reserved Store key characters (`%`, `:`, `{`, `}`) so dynamic key segments
 * cannot collide with key delimiters or interfere with Redis Cluster `{...}` hash tags.
 */
internal fun escapeKeySegment(raw: Any?): String {
    val text = raw?.toString() ?: "null"
    if (text.none { it == '%' || it == ':' || it == '{' || it == '}' }) return text
    return buildString(text.length + 6) {
        for (ch in text) {
            when (ch) {
                '%' -> append("%25")
                ':' -> append("%3A")
                '{' -> append("%7B")
                '}' -> append("%7D")
                else -> append(ch)
            }
        }
    }
}
